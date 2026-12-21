// local_engine.cpp — Hy-MT1.5-1.8B 本地翻译引擎 JNI 层
//
// 链接 libllama.so / libggml.so / libggml-base.so（预编译，随 APK jniLibs 打包）。
// 后端调度：ggml_backend_load_all_from_path(nativeLibraryDir) —— 与腾讯官方 demo 同一
// 上游架构（GGML_BACKEND_DL + GGML_CPU_ALL_VARIANTS），dlopen 挑选本机指令集最优的
// libggml-cpu-android_armvX_Y.so 变体。
//
// 推理策略（M0 已验证）：temp=0 贪婪解码（argmax），提示词由 Kotlin 层用 Hy-MT 官方
// 模板拼好传入；add_special=false；遇 EOG 或预算上限停止。
//
// API 核实记录（hymt-unified tree, llama.h）：
//   - llama_batch_get_one() 的 pos/logits 为 nullptr（logits 缺省只在最后? 不——
//     get_one 全 0 = 只有隐式行为不可靠），故用 llama_batch_init 手工组装并显式
//     设 logits[最后]=1，保证 llama_get_logits_ith 可取。
//   - 装载用 llama_model_load_from_file / llama_init_from_model（旧名已 DEPRECATED）。
//   - 词表大小用 llama_vocab_n_tokens；ctx 大小用 llama_n_ctx(ctx)。

#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <mutex>
#include <random>
#include <string>
#include <vector>

#include "ggml.h"
#include "ggml-backend.h"
#include "llama.h"

#define TAG "LocalEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

JavaVM * g_jvm = nullptr;   // 流式回调取 JNIEnv 用（同线程 GetEnv 廉价）

constexpr int      BATCH_CAP  = 512;
constexpr size_t   MAX_BYTES  = 8192;

struct EngineState {
    std::mutex          mu;
    llama_model       * model = nullptr;
    llama_context     * ctx   = nullptr;
    const llama_vocab * vocab = nullptr;
    std::string         chatTmpl;
    bool                backendsLoaded = false;
    // v0.3.7 A1 速度支撑：prompt 前缀 KV 缓存。词典全量注入后 245 tok 前缀每轮重复，
    // 手机上全量 prefill 首条 ~40s（PC 实测），不缓存则**每条**都付这份钱。判据：
    // 本轮 tokens 与上轮 g.lastPrompt 的逐 token 最长公共前缀 c → seq_rm 只删
    // [c, inf) 尾巴，[0,c) 的 KV 原地复用（token 级比对，任何差异位都重灌，无脏 KV）。
    // 提取词典模式下 prompt 每轮不同 → 公共前缀小，行为≈旧版，零回归。
    std::vector<llama_token> lastPrompt;   // 上轮完整 prompt token
    bool                   kvValid = false; // 上轮成功跑完（false → 下次全清）
    // v0.5.5.20 前缀状态快照（apk-engine-host/snaptest 模拟器实证 SNAP_OK：
    // 5/5 段译文与全量 prefill 逐字节一致，prefill 26s→2s）。qwen35 混合架构
    // （19/25 recurrent 层）llama_memory_seq_rm 区间移除不支持 → v0.3.7 前缀
    // 复用恒 skip=0（真机 v0.5.5.18 skip=0/190 实证），每段重付 ~178 token
    // prefill（真机 pre=3392ms）。修法：稳定前缀 prefill 一次 →
    // llama_state_seq_get_data 快照（21MB）→ 每段 set_data 恢复 → 只喂尾部
    // ~15 token。快照只到「与上轮 prompt 的公共前缀」L：恢复后 KV 尾=L-1，
    // 续喂从 L 起位置连续（M-RoPE 要求 X<Y，快照到更长再裁尾不可行）。
    std::vector<llama_token> snapToks;     // 快照覆盖的 token 序列
    std::vector<uint8_t>     snapData;     // llama_state_seq_get_data 字节
    bool                     snapValid = false;
    // v0.5.5.17：load 幂等判据——同参数直接返回；线程数变化只重建 ctx。
    int                    ctxThreads = 0;
    int                    ctxSize0 = 0;
    // v0.5.5.18 插桩：上次 translate 的耗时拆分（真机 2.4s 固定开销定位——
    // MT 耗时与输入长度无关 → 嫌疑=prefill 重灌而非 decode。回传导出日志裁决）。
    long long              stPrefillMs = -1, stDecodeMs = -1, stGenTok = -1,
                           stSkip = -1, stPromptTok = -1;

    void unloadLocked() {
        if (ctx)   { llama_free(ctx);         ctx   = nullptr; }
        if (model) { llama_model_free(model); model = nullptr; }
        vocab = nullptr;
        lastPrompt.clear();
        kvValid = false;
        snapToks.clear();
        snapData.clear();
        snapValid = false;
    }
};

EngineState g;

// JNI GetStringChars（UTF-16）-> 标准 UTF-8；不经过 Modified UTF-8，代理对合成 4 字节
static std::string jstrToStdUtf8(JNIEnv * env, jstring s) {
    const jsize n = env->GetStringLength(s);
    const jchar * u = env->GetStringChars(s, nullptr);
    std::string out;
    auto emit = [&](unsigned cp) {
        if (cp < 0x80) out += (char) cp;
        else if (cp < 0x800) { out += (char) (0xC0 | (cp >> 6)); out += (char) (0x80 | (cp & 0x3F)); }
        else if (cp < 0x10000) { out += (char) (0xE0 | (cp >> 12)); out += (char) (0x80 | ((cp >> 6) & 0x3F)); out += (char) (0x80 | (cp & 0x3F)); }
        else { out += (char) (0xF0 | (cp >> 18)); out += (char) (0x80 | ((cp >> 12) & 0x3F)); out += (char) (0x80 | ((cp >> 6) & 0x3F)); out += (char) (0x80 | (cp & 0x3F)); }
    };
    for (jsize i = 0; i < n; i++) {
        unsigned c = u[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && u[i + 1] >= 0xDC00 && u[i + 1] <= 0xDFFF) {
            emit(0x10000 + ((c - 0xD800) << 10) + (u[++i] - 0xDC00));
        } else if (c >= 0xD800 && c <= 0xDFFF) {
            emit(0xFFFD);
        } else emit(c);
    }
    env->ReleaseStringChars(s, u);
    return out;
}

static bool encode_locked(const std::string & text, bool add_special,
                          std::vector<llama_token> & out) {
    // llama_tokenize 负返回值 = 需要的 token 数（非错误）。BPE 每 token ≥1 字节，
    // 故 cap = 字节数+8 必够，单次调用即可。
    const int32_t cap = (int32_t) text.size() + 8;
    std::vector<llama_token> toks(cap);
    const int32_t n = llama_tokenize(g.vocab, text.data(), (int32_t) text.size(),
                                     toks.data(), cap, add_special, /*parse_special=*/ true);
    if (n < 0) { LOGE("tokenize rc=%d cap=%d", n, cap); return false; }
    toks.resize(n);
    out.insert(out.end(), toks.begin(), toks.end());
    return true;
}

// ---- 同传译流式回调（piece 级 flush；UTF-8 可能断在多字节中间，Kotlin 侧 decoder 续接）----
// piece 数每段 ~15-30，一次 JNI static 调用 <10µs，直连成本可忽略，不攒批。
jclass    g_cbClass  = nullptr;   // GlobalRef（nativeSetStreamCallback 注册）
jmethodID g_cbMethod = nullptr;   // static void onStream(byte[] piece, boolean last)

static void fire_stream(JNIEnv * cbEnv, const char * data, size_t len, bool last) {
    if (!g_jvm || !g_cbClass || !g_cbMethod || (len == 0 && !last)) return;
    JNIEnv * env = cbEnv;
    bool attached = false;
    if (!env && g_jvm->GetEnv((void **) &env, JNI_VERSION_1_6) != JNI_OK) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    if (env) {
        jbyteArray arr = len > 0 ? env->NewByteArray((jsize) len) : env->NewByteArray(0);
        if (arr && len > 0)
            env->SetByteArrayRegion(arr, 0, (jsize) len, (const jbyte *) data);
        env->CallStaticVoidMethod(g_cbClass, g_cbMethod, arr, last ? JNI_TRUE : JNI_FALSE);
        if (arr) env->DeleteLocalRef(arr);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (attached) g_jvm->DetachCurrentThread();
}

// v0.5.2：Index-Translate-2B 每次生成恒以空思考块开头（AVD A/B 40/40 实证，
// 提示词侧压制无效）。字节 = "<think>\n\n</think>\n\n"（19B ASCII）。
// 流式与终稿两侧都要剥掉，否则草稿行/定稿都带脏前缀。
static const char kThinkWrap[] = "<think>\n\n</think>\n\n";
static const size_t kThinkWrapLen = sizeof(kThinkWrap) - 1;

// Single-sequence decode with explicit KV positions.
// Feed prompt in <=BATCH_CAP chunks (logits only for the chunk's last token),
// then one token per step. `pending` = last sampled token not yet fed.
// skip = 已在 KV 里的前缀长度（v0.3.7 prompt 前缀缓存），从 prompt[skip] 起喂。
// temp<=0 → greedy argmax; temp>0 → v0.3.7 A4 官方采样链：repetition-penalty →
//   temperature(0.7) → top-k(20) → top-p(0.6)（腾讯 Hy-MT README 推荐参数，
//   四轮电池 grammar_bat4 全通道以此跑通；此前为 temp+top_p(0.9)，无 top-k 无 rep）。
// 采样只作用于 decode 步（discardSample 的 prefill 采样本就丢弃，不影响 RNG 一致性）。
static bool generate_locked(const std::vector<llama_token> & prompt, size_t skip,
                            int n_predict,
                            float temp, int top_k, float top_p, float rep_pen,
                            uint64_t seed, std::string & result) {
    const bool sampling = temp > 0.0f;
    std::mt19937 rng(seed);
    std::uniform_real_distribution<float> uni(0.0f, 1.0f);
    llama_batch batch = llama_batch_init(BATCH_CAP, 0, 1);
    if (batch.token == nullptr) { LOGE("batch_init failed"); return false; }

    // v0.5.5.18 插桩：prefill（喂 prompt）与 decode（逐 token 生成）分桶计时。
    std::chrono::steady_clock::time_point tLast = std::chrono::steady_clock::now();
    long long tPre = 0, tDec = 0;

    std::vector<char> piece(64);
    const int32_t nv = llama_vocab_n_tokens(g.vocab);
    // 采样期复用的概率缓冲（128k 词表 ≈1MB，避免每步重分配）
    std::vector<std::pair<float, int32_t>> probs;
    if (sampling) probs.resize((size_t) nv);
    std::vector<llama_token> generated_toks;   // rep-penalty 历史（译文侧，通常 <300）
    size_t i        = skip;                   // prompt tokens consumed == next position
    bool   has_pend = false;
    llama_token pend = 0;
    int    generated = 0;
    bool   ok = true;
    // v0.5.2：流式 think 前缀屏蔽状态机——译文开头最多攒 kThinkWrapLen 字节，
    // 确认偏离前缀才放行；确认命中则剥掉再放行。Hy 等无前缀模型首字节即偏离，
    // 只延迟 1 个 piece，无行为变化。
    std::string hold;

    while (ok) {
        // --- build next batch ---
        bool discardSample = false;
        if (i < prompt.size()) {
            const int32_t take =
                (int32_t) std::min<size_t>(prompt.size() - i, (size_t) BATCH_CAP);
            for (int32_t j = 0; j < take; j++) {
                batch.token[j]     = prompt[i + j];
                batch.pos[j]       = (llama_pos) (i + j);
                batch.n_seq_id[j]  = 1;
                batch.seq_id[j][0] = 0;
                batch.logits[j]    = (j == take - 1) ? 1 : 0;
            }
            batch.n_tokens = take;
            i += take;
            // mid-prefill samples are garbage (next chunk is real input) — discard
            discardSample = (i < prompt.size());
        } else if (has_pend && generated < n_predict) {
            batch.token[0]    = pend;
            batch.pos[0]      = (llama_pos) i;
            batch.n_seq_id[0] = 1;
            batch.seq_id[0][0] = 0;
            batch.logits[0]   = 1;
            batch.n_tokens    = 1;
            i += 1;
            has_pend = false;
        } else {
            break; // budget exhausted or nothing pending -> done
        }

        // --- decode + greedy sample ---
        if (llama_decode(g.ctx, batch) != 0) { LOGE("decode failed"); ok = false; break; }
        {   // v0.5.5.18 插桩：按批次归属累加 prefill/decode 时间
            // prefill 块 n_tokens>1（decode/pending 块恒 1 token），采样与流式
            // 回调的间隙记入下一桶——粗分桶足够裁决 2.4s 是 prefill 还是 decode。
            const auto now = std::chrono::steady_clock::now();
            const long long dt = std::chrono::duration_cast<std::chrono::milliseconds>(now - tLast).count();
            tLast = now;
            if ((size_t)batch.n_tokens > 1u) tPre += dt; else tDec += dt;
        }
        const float * logits = llama_get_logits_ith(g.ctx, batch.n_tokens - 1);
        if (!logits) { LOGE("no logits"); ok = false; break; }

        llama_token best = 0; float bv = logits[0];
        if (sampling) {
            // v0.3.7 A4 官方链：repetition-penalty → temperature → top-k → top-p。
            // 词表 128k 每步 O(n log n) 排序，只在采样步付出（约 +30-60ms/步，
            // 短句 <20 token，可接受——电池 MT2 全程此配置，中位 3.6-3.7s/句）。
            // 1) rep penalty（llama.cpp 同款公式：logit>0 除、≤0 乘）
            const float * lg = logits;
            std::vector<float> adj;
            if (rep_pen > 1.0f && !generated_toks.empty()) {
                adj.assign(logits, logits + nv);
                for (llama_token tk : generated_toks)
                    if (tk >= 0 && tk < nv) {
                        float & x = adj[(size_t) tk];
                        x = x > 0.0f ? x / rep_pen : x * rep_pen;
                    }
                lg = adj.data();
            }
            // 2) temperature softmax
            float maxv = lg[0];
            for (int32_t t = 1; t < nv; t++) if (lg[t] > maxv) maxv = lg[t];
            float sum = 0.0f;
            for (int32_t t = 0; t < nv; t++) {
                const float p = std::exp((lg[t] - maxv) / temp);
                probs[(size_t) t] = { p, t }; sum += p;
            }
            std::sort(probs.begin(), probs.end(),
                      [](const std::pair<float, int32_t> & a, const std::pair<float, int32_t> & b) {
                          return a.first > b.first;
                      });
            // 3) top-k 截尾（k<=0 = 不限）
            const size_t kLim = (top_k > 0) ? std::min<size_t>((size_t) top_k, probs.size())
                                             : probs.size();
            // top-p 截尾阈值在 renorm 后的概率上算（与 llama-server 同语义）
            float kSum = 0.0f;
            for (size_t t = 0; t < kLim; t++) kSum += probs[t].first;
            const float cut = kSum * top_p;
            const float target = uni(rng) * kSum;
            float cum = 0.0f;
            int32_t pick = probs.front().second;
            for (size_t t = 0; t < kLim; t++) {
                cum += probs[t].first;
                pick = probs[t].second;
                if (cum >= target || cum >= cut) break;
            }
            best = pick;
        } else {
            for (int32_t t = 1; t < nv; t++) if (logits[t] > bv) { bv = logits[t]; best = t; }
        }

        if (discardSample || n_predict == 0) continue;   // n_predict=0=快照 prefill，不产出
        if (llama_vocab_is_eog(g.vocab, best)) break;

        const int nch = llama_token_to_piece(g.vocab, best, piece.data(),
                                             (int32_t) piece.size(), 0, /*special=*/ true);
        if (nch < 0) { LOGE("piece too big rc=%d", nch); ok = false; break; }
        result.append(piece.data(), nch);
        // v0.5.2：流式上屏前过 think 前缀屏蔽（见 hold 注释）。
        // v0.5.6：预填 think 块后模型常以 "\n\n" 续写译文——先剥开头空白再进
        // 前缀状态机（定稿侧 L482 同款 trim，草稿/定稿保持同形）。
        hold.append(piece.data(), nch);
        const size_t ws = hold.find_first_not_of(" \t\r\n");
        if (ws == std::string::npos) {
            // 全空白——意义未定，继续攒（收束帧兜底放行）。注意不能 continue：
            // 会跳过 pend 更新导致生成提前终止。
        } else {
            if (ws > 0) hold.erase(0, ws);
            if (hold.size() < kThinkWrapLen &&
                memcmp(hold.data(), kThinkWrap, hold.size()) == 0) {
                // 仍是前缀的一部分——意义未定，继续攒。
            } else {
                if (hold.size() >= kThinkWrapLen &&
                    memcmp(hold.data(), kThinkWrap, kThinkWrapLen) == 0)
                    hold.erase(0, kThinkWrapLen);      // 命中空 think 块，剥掉
                fire_stream(nullptr, hold.data(), hold.size(), false);   // 同传流式上屏
                hold.clear();
            }
        }
        if (result.size() > MAX_BYTES) { result.resize(MAX_BYTES); break; }

        pend     = best;
        has_pend = true;
        generated++;
        if (sampling) generated_toks.push_back(best);   // rep-penalty 历史
    }

    llama_batch_free(batch);
    // v0.5.5.18 插桩：把本轮拆分留给 nativeTranslate 出口回传 Kotlin。
    g.stPrefillMs = tPre; g.stDecodeMs = tDec; g.stGenTok = (long long) generated;
    return ok;
}

} // namespace

extern "C" {

static void llama_log_bridge(ggml_log_level level, const char * text, void *) {
    if (!text) return;
    const int prio = level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR
                   : level == GGML_LOG_LEVEL_WARN  ? ANDROID_LOG_WARN : ANDROID_LOG_INFO;
    __android_log_print(prio, TAG, "%s", text);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM * vm, void *) {
    g_jvm = vm;
    llama_log_set(llama_log_bridge, nullptr);
    llama_backend_init();
    return JNI_VERSION_1_6;
}

// 注册流式回调。Kotlin 侧显式传 Class<MtEngine> 对象（ jobject 入参）——
// 不能用 JNI 隐式 jclass：那是局部引用，跨 JNI 帧使用会被 CheckJNI abort
// （模拟器实证 Fatal: "JNI DETECTED ERROR IN APPLICATION: jclass has wrong type"）。
JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_MtEngine_nativeSetStreamCallback(JNIEnv * env, jclass, jobject clazz) {
    if (!clazz) { LOGE("setStreamCallback: null class"); return; }
    if (g_cbClass) env->DeleteGlobalRef(g_cbClass);
    g_cbClass  = (jclass) env->NewGlobalRef(clazz);
    g_cbMethod = env->GetStaticMethodID(g_cbClass, "onStreamNative",
                                        "([BZ)V");
    LOGI("stream callback registered=%d", g_cbMethod != nullptr);
}

// init(libDir): dlopen best CPU backend variant from the APK native lib dir
JNIEXPORT jboolean JNICALL
Java_id_co_tongchuanyi_MtEngine_nativeInit(JNIEnv * env, jclass, jstring libDir) {
    std::lock_guard<std::mutex> lk(g.mu);
    if (g.backendsLoaded) return JNI_TRUE;
    const char * dir = env->GetStringUTFChars(libDir, nullptr);
    ggml_backend_load_all_from_path(dir);
    env->ReleaseStringUTFChars(libDir, dir);
    g.backendsLoaded = ggml_backend_dev_count() > 0;
    for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        LOGI("backend[%zu]: name=%s type=%d", i, ggml_backend_dev_name(dev),
             (int) ggml_backend_dev_type(dev));
    }
    LOGI("backends: dev_count=%zu ok=%d", ggml_backend_dev_count(), (int) g.backendsLoaded);
    return g.backendsLoaded ? JNI_TRUE : JNI_FALSE;
}

// load(modelPath, ctxSize, nThreads)
JNIEXPORT jboolean JNICALL
Java_id_co_tongchuanyi_MtEngine_nativeLoad(JNIEnv * env, jclass, jstring modelPath,
                                              jint ctxSize, jint nThreads) {
    std::lock_guard<std::mutex> lk(g.mu);

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx           = (uint32_t) ctxSize;
    cp.n_batch         = BATCH_CAP;
    cp.n_ubatch        = BATCH_CAP;
    cp.n_threads       = nThreads > 0 ? nThreads : 4;
    cp.n_threads_batch = cp.n_threads;

    if (g.model && g.ctx) {
        // v0.5.5.17：旧语义是"已装载直接 TRUE"——但 MT 线程数改成 8 后跨会话保持
        // 装载会导致 ctx 永远是旧线程数。现在：同参数幂等返回；线程数/ctx 变化
        // 只重建 context（模型留驻，省 ~5.5s 整模重装载；llama_free 清 KV，
        // g.kvValid/lastPrompt 作废）。
        if (g.ctxThreads == cp.n_threads && g.ctxSize0 == (int) ctxSize)
            return JNI_TRUE;
        LOGI("ctx rebuild threads %d -> %d", g.ctxThreads, cp.n_threads);
        llama_free(g.ctx);
        g.ctx = nullptr;
        g.kvValid = false;
        g.lastPrompt.clear();
    }
    if (!g.model) {
        llama_model_params mp = llama_model_default_params();
        mp.n_gpu_layers = 0; // CPU only
        const char * path = env->GetStringUTFChars(modelPath, nullptr);
        g.model = llama_model_load_from_file(path, mp);
        env->ReleaseStringUTFChars(modelPath, path);
        if (!g.model) { LOGE("model load FAILED"); return JNI_FALSE; }
        const char * tmpl = llama_model_chat_template(g.model, nullptr);
        g.chatTmpl = tmpl ? tmpl : "";
    }
    g.vocab = llama_model_get_vocab(g.model);
    g.ctx = llama_init_from_model(g.model, cp);
    if (!g.ctx) { LOGE("ctx FAILED"); g.unloadLocked(); return JNI_FALSE; }
    g.ctxThreads = cp.n_threads;
    g.ctxSize0 = (int) ctxSize;

    LOGI("loaded: tmpl_len=%zu n_ctx=%u nvocab=%d threads=%d",
         g.chatTmpl.size(), llama_n_ctx(g.ctx), llama_vocab_n_tokens(g.vocab),
         cp.n_threads);
    return JNI_TRUE;
}

// translate(prompt, maxTokens, temp, topK, topP, repPen, seed) -> UTF-8 bytes; empty = failure
// temp<=0 = 贪婪（原语义）；temp>0 = v0.3.7 A4 官方采样链 temp→top-k→top-p + rep（Kotlin
// 默认传 0.7/20/0.6/1.05 = Hy-MT README 推荐）。seed 由 Kotlin 传入。
// （返回 byte[] 而非 String：模型输出可能含 emoji 等补充平面字符，NewStringUTF
//   要求 Modified UTF-8，标准 4 字节序列会被 CheckJNI abort——模拟器实测崩溃）
JNIEXPORT jbyteArray JNICALL
Java_id_co_tongchuanyi_MtEngine_nativeTranslate(JNIEnv * env, jclass, jstring prompt,
                                                   jint maxTokens, jfloat temp,
                                                   jint topK, jfloat topP, jfloat repPen,
                                                   jlong seed) {
    auto fail = [&]() -> jbyteArray {
        jbyteArray e = env->NewByteArray(0); return e;
    };
    std::lock_guard<std::mutex> lk(g.mu);
    if (!g.ctx) { LOGE("translate before load"); return fail(); }

    // v0.3.7 A1：旧版此处全清 KV；改到 tokens 出来后按公共前缀条件化清理（见下）。

    // seed=0 → 时间熵（Kotlin 调用方一般不传；重试链路每句随机化）
    uint64_t useSeed = (uint64_t) seed;
    if (useSeed == 0)
        useSeed = (uint64_t) std::chrono::steady_clock::now().time_since_epoch().count();

    std::string pstr = jstrToStdUtf8(env, prompt);

    // wrap into the model's chat template. NOTE: llama_chat_apply_template's
    // builtin detector matches HUNYUAN_VL before HUNYUAN_DENSE (both markers are
    // present in the dense jinja) and renders a WRONG structure -> deterministic
    // mojibake (emulator forensics 2026-09-22: tokens [BOS,content…,120006]).
    // Render the dense jinja structure manually: BOS + <｜hy_User｜>p<｜hy_Assistant｜>
    // — byte-identical to llama-server's 28-token chat path.
    std::string formatted;
    static const char kHyBegin[] = "<｜hy_begin▁of▁sentence｜>";
    static const char kHyUser[]  = "<｜hy_User｜>";
    static const char kHyAsst[]  = "<｜hy_Assistant｜>";
    if (g.chatTmpl.find("hy_User") != std::string::npos &&
        g.chatTmpl.find("hy_place") != std::string::npos) {
        formatted = std::string(kHyBegin) + kHyUser + pstr + kHyAsst;
        pstr = formatted;
    } else if (!g.chatTmpl.empty()) {
        std::vector<char> content(pstr.begin(), pstr.end());
        content.push_back('\0');
        llama_chat_message chat[1];
        chat[0].role    = "user";
        chat[0].content = content.data();
        std::vector<char> buf(2 * pstr.size() + 256);
        const int32_t need = llama_chat_apply_template(
            g.chatTmpl.c_str(), chat, 1, /*add_ass=*/ true, buf.data(), (int32_t) buf.size());
        if (need < 0) { LOGE("apply_template rc=%d", need); return fail(); }
        if ((size_t) need >= buf.size()) {
            buf.resize(need + 1);
            const int32_t need2 = llama_chat_apply_template(
                g.chatTmpl.c_str(), chat, 1, true, buf.data(), (int32_t) buf.size());
            if (need2 < 0 || need2 >= (int) buf.size()) {
                LOGE("apply_template retry rc=%d", need2); return fail();
            }
        }
        formatted.assign(buf.data());
        // v0.5.6: assistant 前缀预填（prefill）。Index-Translate-2B 实测
        // （apk-engine-host A/B，app 同款 0.19.0 引擎模拟器 + 桌面 0.25.x，
        // 2026-10-15）：在 chat 模板输出末尾预置空 think 块后，模型每段稳定
        // 少生成 3 token（译文逐字节一致，仅续写 "\n\n"），decode 省 9~19%。
        // 只作用于 Jinja 分支（Index 走这条）；hy 手动分支（Hy-MT2）不预填——
        // 其模板结构不同，预填会污染 <｜hy_Assistant｜> 后的续写分布。
        formatted += kThinkWrap;
        pstr = formatted;
    }

    std::vector<llama_token> tokens;
    // dense path already carries the BOS marker text; the vocab's add_bos is false
    // (verified via /tokenize probe), so add_special has no effect either way.
    if (!encode_locked(pstr, /*add_special=*/ false, tokens) || tokens.empty())
        return fail();
    LOGI("shim-v3 prefill n=%zu first_tok=%d last_tok=%d",
         tokens.size(), (int) tokens.front(), (int) tokens.back());
    if ((int32_t) tokens.size() + maxTokens + 8 > (int32_t) llama_n_ctx(g.ctx)) {
        LOGE("prompt too long: %zu tokens", tokens.size());
        return fail();
    }

    // v0.3.7 A1：prompt 前缀 KV 复用（因果注意力 → 公共 token 前缀的 KV 与全量
    // prefill 数学等价）。上一轮的 prompt token 序列留档 g.lastPrompt；本轮取
    // 逐 token 最长公共前缀 c（留 1 个未缓存 token 保底，防"同一条 prompt 重复翻译"
    // 时 0 输入），seq_rm [c, inf) 清掉上一轮尾巴（旧 prompt 剩余 + 生成段），
    // 从 c 起喂。KV 里 [0,c) 保持原位不动。词典全量注入时 c≈245 → 每条省 ~40s；
    // 提取词典模式 prompt 每轮不同 → c 小（≈11），行为≈旧版全量重算，零回归。
    // v0.5.5.20：Index-Translate-2B=qwen35 混合架构，seq_rm 区间移除不支持
    // （真机 v0.5.5.18 skip=0/190 恒全量重灌，pre=3392ms/段）。新增状态快照路径：
    // 第 2 段起把「与上轮 prompt 的公共前缀」prefill 后 llama_state_seq_get_data
    // 存快照；第 3 段起 set_data 恢复 + 只喂尾部。模拟器 snaptest 实证 5/5 段
    // 译文与全量 prefill 逐字节一致（贪心），prefill 26s→2s（x12）。
    size_t c = 0;
    {
        const size_t lim = std::min(tokens.size(), g.lastPrompt.size());
        while (c < lim && tokens[c] == g.lastPrompt[c]) c++;
    }
    auto * mem = llama_get_memory(g.ctx);
    size_t skip = 0;
    const char * reuse = "full";
    // ① 快照命中：当前 prompt 完整包含快照序列 → set_data 恢复，从快照尾续喂。
    if (g.snapValid && g.snapToks.size() >= 16 && g.snapToks.size() < tokens.size()) {
        size_t c2 = 0;
        while (c2 < g.snapToks.size() && tokens[c2] == g.snapToks[c2]) c2++;
        if (c2 == g.snapToks.size() &&
            llama_state_seq_set_data(g.ctx, g.snapData.data(), g.snapData.size(), 0) > 0) {
            skip = c2; reuse = "snap-hit";
        }
    }
    // ② 建快照：与上轮公共前缀够长 → 全清后 prefill [0,c)（n_predict=0 只喂不生成）
    //    → 存快照 → 本轮直接从 c 续喂（ctx 此刻即快照态，无需再 set_data）。
    // v0.5.5.21：门槛 64→24。真机 v0.5.5.20 zh2id 定稿 prompt 全长仅 35–68
    // token（id2zh 是 ~199），c≥64 导致 zh2id 快照从未建立（7/7 段 skip=0，
    // pre=601–1238ms）；id2zh 不受影响（c≈179 恒过旧门槛）。
    // v0.5.5.22：24→16。24 仍差 1 token：ctest（APK 同款 libllama，app 真实
    // jinja+think 渲染）实测 zh2id 相邻 prompt 公共前缀恒 c=23（BPE 把指令尾
    // \n\n 与原文首字边界合并吞 1 token），两轮真机 38 段 MT 全 skip=0。
    // 16 留 7 token 余量，且与 snap-hit 的 size>=16 守卫一致。
    if (skip == 0 && g.kvValid && c >= 16 && c + 1 < tokens.size()) {
        llama_memory_clear(mem, true);
        std::vector<llama_token> pre(g.lastPrompt.begin(), g.lastPrompt.begin() + c);
        std::string dummy;
        const bool preOk = generate_locked(pre, 0, 0, 0.0f, 0, 1.0f, 1.0f, 0, dummy);
        const size_t sz = preOk ? llama_state_seq_get_size(g.ctx, 0) : 0;
        if (sz > 0 && sz <= 64u * 1024u * 1024u) {
            g.snapData.resize(sz);
            if (llama_state_seq_get_data(g.ctx, g.snapData.data(), sz, 0) == sz) {
                g.snapToks = std::move(pre);
                g.snapValid = true;
                skip = c; reuse = "snap-build";
            }
        }
        if (skip == 0) llama_memory_clear(mem, true);   // 快照不可用（如 hybrid 不支持）
    }
    // ③ 旧 seq_rm 路径（Hy 等非 hybrid 模型仍受益）/ 全清重灌（旧语义）。
    if (skip == 0) {
        size_t skip0 = (c > 0 && c + 1 < tokens.size()) ? c : 0;
        bool reused = true;
        if (!g.kvValid) {
            llama_memory_clear(mem, true);            // 首轮/上轮失败/重载后：全清（旧语义）
            reused = false;
        } else {
            // v0.4.0 seq_rm 兜底（apk-engine-host 同款缺陷已实证修法：LFM 重跑 19/20 句
            // 触发）：seq_rm 返回 false=状态不支持该区间移除，此时 KV 里仍留着上轮尾巴，
            // 从 skip 起续喂 → llama_decode "inconsistent sequence positions" → 整句 0 输出。
            reused = llama_memory_seq_rm(mem, 0, (llama_pos) skip0, -1);
            if (!reused) { llama_memory_clear(mem, true); skip0 = 0; }  // 全清重灌（旧语义）
        }
        skip = skip0;
        if (skip > 0) reuse = "seq-rm";
    }
    LOGI("kv-reuse %s skip=%zu/%zu c=%zu valid=%d snap=%d",
         reuse, skip, tokens.size(), c, (int) g.kvValid, (int) g.snapValid);
    g.stSkip = (long long) skip; g.stPromptTok = (long long) tokens.size();  // v0.5.5.18 插桩

    std::string out;
    const bool genOk = generate_locked(tokens, skip, maxTokens,
                                       (float) temp, topK, topP, repPen, useSeed, out);
    // 留档本轮 prompt 全长供下轮前缀比对；成功才置 kvValid（失败下轮全清重灌）。
    g.lastPrompt = tokens;
    g.kvValid = genOk;
    // 流式收束标记（零长+last=true）：草稿上屏到此为止；**定稿权在 Kotlin**——
    // 返回 byte[] 经闸门通过后由 SimulService 用定稿文本覆盖草稿（重试链会推新草稿）。
    fire_stream(env, nullptr, 0, true);
    if (!genOk) return fail();

    // v0.5.2：终稿侧同剥 Index 的空 think 前缀（流式侧 hold 状态机已剥，
    // 定稿覆盖草稿走这条，两处必须一致，否则草稿/定稿不同形）。
    // v0.5.6：预填后模型可能先续写空白再（罕见地）重发 think 块——先 trim
    // 空白再剥前缀，再 trim 一次，两种顺序都覆盖。
    {
        const size_t a0 = out.find_first_not_of(" \t\r\n");
        if (a0 != std::string::npos) out.erase(0, a0);
        if (out.size() >= kThinkWrapLen &&
            memcmp(out.data(), kThinkWrap, kThinkWrapLen) == 0)
            out.erase(0, kThinkWrapLen);
    }

    const size_t a = out.find_first_not_of(" \t\r\n");
    if (a == std::string::npos) out.clear();
    else { const size_t b = out.find_last_not_of(" \t\r\n"); out = out.substr(a, b - a + 1); }

    jbyteArray arr = env->NewByteArray((jsize) out.size());
    if (arr) env->SetByteArrayRegion(arr, 0, (jsize) out.size(),
                                     (const jbyte *) out.data());
    return arr;
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_MtEngine_nativeUnload(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lk(g.mu);
    g.unloadLocked();
    LOGI("unloaded");
}

JNIEXPORT jboolean JNICALL
Java_id_co_tongchuanyi_MtEngine_nativeIsLoaded(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lk(g.mu);
    return g.ctx ? JNI_TRUE : JNI_FALSE;
}

// v0.5.5.18 插桩：上次 translate 的耗时拆分 [prefillMs, decodeMs, genTokens,
// kvSkip, promptTokens]（-1=无数据）。真机 2.4s 固定开销定位：MT 耗时与输入
// 长度无关 → 若是 prefill 大头=KV 前缀复用未命中，若是 decode=模型速度本身。
JNIEXPORT jlongArray JNICALL
Java_id_co_tongchuanyi_MtEngine_nativeLastStats(JNIEnv * env, jclass) {
    std::lock_guard<std::mutex> lk(g.mu);
    const jlong v[5] = { (jlong) g.stPrefillMs, (jlong) g.stDecodeMs,
                         (jlong) g.stGenTok, (jlong) g.stSkip, (jlong) g.stPromptTok };
    jlongArray arr = env->NewLongArray(5);
    if (arr) env->SetLongArrayRegion(arr, 0, 5, v);
    return arr;
}

} // extern C
