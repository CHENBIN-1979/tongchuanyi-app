// whisper_engine.cpp — 同传译 whisper.cpp JNI shim（vad + asr 两个句柄，纯 CPU）
//
// 设计（2026-10-12，仿 wa-translate local_engine.cpp 纪律）：
//   - VAD：whisper.cpp 内置 Silero v5（ggml 加载，whisper_vad_* API），
//     按 n_window（512 样本=32ms@16k）逐窗推理，输出概率给 Kotlin 状态机分段。
//     detect_speech_no_reset + 手动 reset：LSTM 状态跨调用连续 → 流式。
//   - ASR：whisper_full 整段批处理（定段后一次性提交 ≤15s 音频）。
//     **不用 whisper.cpp streaming 滑动窗口**——Android CPU 上被证实 5× 慢于实时、
//     延迟无界增长（whisper.cpp discussion #3567）；VAD 定段提交是正解
//     （RTranslator / OfflineRealtimeTranslator 同款工艺）。
//   - language="id"/"zh" 手动锁定（同传方向由 UI 固定），translate=false（只转写）。
//   - 返回 byte[] 而非 String（emoji/补充平面教训同 WA）。
//   - whisper/ggml 静态编入本 .so + hidden visibility + -Bsymbolic：
//     与 llama 预编译 libggml.so 同进程共存时零符号串扰（CMakeLists 注释）。

#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <mutex>
#include <string>
#include <vector>
#include <sched.h>

#include "whisper.h"

#define TAG "WhisperEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// v0.5.5.11 B：whisper.cpp 补丁里的 early-stop 计数（C++ mangled 符号，声明必须
// 在 extern "C" 块外）。whisper 静态库以 hidden visibility 链入本 .so，
// 同 .so 内解析（--exclude-libs,ALL 不影响静态成员解析）。
extern std::atomic<uint64_t> g_simul_early_stops;
// 本段统计暂存 [enc_ms, dec_ms, samp_ms, early_stops]（-1=未取到）。
static jlong g_last_stats[4] = {-1, -1, -1, 0};

extern "C" {

// ---------------- VAD ----------------
// vadInit(modelPath, threads) -> vctx ptr (0 = fail)
JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeVadInit(JNIEnv * env, jclass, jstring modelPath,
                                                   jint threads) {
    const char * path = env->GetStringUTFChars(modelPath, nullptr);
    whisper_vad_context_params vp = whisper_vad_default_context_params();
    vp.n_threads = threads > 0 ? threads : 1;   // 单线程：与 MT/ASR 抢核时保底
    vp.use_gpu = false;
    whisper_vad_context * vctx = whisper_vad_init_from_file_with_params(path, vp);
    env->ReleaseStringUTFChars(modelPath, path);
    if (!vctx) { LOGE("vad init FAILED"); return 0; }
    LOGI("vad init ok threads=%d", vp.n_threads);
    return (jlong) (intptr_t) vctx;
}

// vadWindowSize(vctx) -> n_window samples per prob
JNIEXPORT jint JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeVadWindowSize(JNIEnv *, jclass, jlong vctx) {
    // n_probs 接口不暴露窗口大小；512 是 silero v5@16k 的固定值（whisper.cpp 实现），
    // 用一次 1024 样本探测：返回概率数 = ceil(1024/n_window)。
    auto * v = (whisper_vad_context *) (intptr_t) vctx;
    if (!v) return 0;
    std::vector<float> probe(1024, 0.0f);
    if (!whisper_vad_detect_speech_no_reset(v, probe.data(), (int) probe.size())) return 0;
    const int n = whisper_vad_n_probs(v);
    whisper_vad_reset_state(v);
    return n > 0 ? (jint) (1024 / n) : 0;   // 512（1024/2）
}

// vadFeed(vctx, float[] pcm) -> float[] probs（无状态复位，LSTM 连续）
JNIEXPORT jfloatArray JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeVadFeed(JNIEnv * env, jclass, jlong vctx,
                                                  jfloatArray pcm) {
    auto * v = (whisper_vad_context *) (intptr_t) vctx;
    if (!v) return env->NewFloatArray(0);
    const jsize n = env->GetArrayLength(pcm);
    jfloat * samples = env->GetFloatArrayElements(pcm, nullptr);
    const bool ok = whisper_vad_detect_speech_no_reset(v, samples, (int) n);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    if (!ok) { LOGE("vad detect failed"); return env->NewFloatArray(0); }
    const int np = whisper_vad_n_probs(v);
    float * probs = whisper_vad_probs(v);
    jfloatArray arr = env->NewFloatArray(np);
    if (arr && np > 0 && probs)
        env->SetFloatArrayRegion(arr, 0, np, probs);
    return arr;
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeVadReset(JNIEnv *, jclass, jlong vctx) {
    auto * v = (whisper_vad_context *) (intptr_t) vctx;
    if (v) whisper_vad_reset_state(v);
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeVadFree(JNIEnv *, jclass, jlong vctx) {
    auto * v = (whisper_vad_context *) (intptr_t) vctx;
    if (v) { whisper_vad_free(v); LOGI("vad freed"); }
}

// ---------------- ASR ----------------
// asrInit(modelPath, threads) -> wctx ptr (0 = fail)
JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeAsrInit(JNIEnv * env, jclass, jstring modelPath,
                                                   jint threads) {
    const char * path = env->GetStringUTFChars(modelPath, nullptr);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    cp.flash_attn = false;
    whisper_context * ctx = whisper_init_from_file_with_params(path, cp);
    env->ReleaseStringUTFChars(modelPath, path);
    if (!ctx) { LOGE("asr init FAILED"); return 0; }
    LOGI("asr init ok (threads set per-run: %d)", threads);
    return (jlong) (intptr_t) ctx;
}

// asrRun(wctx, float[] pcm16k, lang("id"/"zh"/"auto"), threads, audioCtx, tokenCap, initialPrompt) -> UTF-8 bytes
// 串行锁由 Kotlin Semaphore 保证（同 WA LocalEngine 双保险纪律）。
// audioCtx：v0.2.7 分桶窗（Kotlin AsrBucket 决策），0=整窗。
// tokenCap：v0.2.9 复读环硬截断（Kotlin AsrRepeat.tokenCap 决策），0=不限制。
// initialPrompt：v0.3.0 段间上下文（Kotlin SimulPrompt 拼装），null/空=无（whisper.cpp 内部走 prompt_init 默认）。
JNIEXPORT jbyteArray JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeAsrRun(JNIEnv * env, jclass, jlong wctx,
                                                  jfloatArray pcm, jstring lang,
                                                  jint threads, jint audioCtx, jint tokenCap,
                                                  jstring initialPrompt) {
    auto fail = [&]() -> jbyteArray { return env->NewByteArray(0); };
    auto * ctx = (whisper_context *) (intptr_t) wctx;
    if (!ctx) return fail();

    const jsize n = env->GetArrayLength(pcm);
    if (n < 160) return fail();                     // <0.01s 不跑
    jfloat * samples = env->GetFloatArrayElements(pcm, nullptr);

    char langBuf[16] = {0};
    const char * langStr = env->GetStringUTFChars(lang, nullptr);
    snprintf(langBuf, sizeof(langBuf), "%s", langStr);
    env->ReleaseStringUTFChars(lang, langStr);

    // v0.3.0：段间上下文。读 jstring 为 UTF-8 C 串，nullptr 视作空。whisper.cpp 7108
    // 内部对非空 initial_prompt 自动 tokenize（容量自适应重试），无需手动管 prompt_tokens。
    const char * promptStr = nullptr;
    if (initialPrompt != nullptr) {
        promptStr = env->GetStringUTFChars(initialPrompt, nullptr);
    }

    whisper_full_params * fp = whisper_full_default_params_by_ref(WHISPER_SAMPLING_GREEDY);
    fp->n_threads        = threads > 0 ? threads : 4;
    // v0.2.7 分桶窗：桶表决策在 Kotlin AsrBucket（A 系列断言覆盖），这里只做 clamp
    // 防呆。v0.2.5 连续变长窗真机翻车根因=每段一个新图形状 + 小窗切字触发
    // temperature 重试风暴（2354→8908ms）；护栏：桶最多 4 档、桶容量恒 ≥ 实际帧数+10
    // （绝不截断音频）。0 = 整窗兜底（AsrBucket 异常路径 / 旧行为）。
    // ⚠ clamp 必须用 model hparams（whisper_model_n_audio_ctx）——whisper_n_len 解引用
    //   ctx->state，首次 whisper_full 前 state 尚未创建，用它=首段 SIGSEGV（模拟器冒烟
    //   抓到的 windowFrames=0 同源 bug，两处一起修）。
    fp->audio_ctx    = audioCtx > 0 ? std::min(audioCtx, whisper_model_n_audio_ctx(ctx)) : 0;
    fp->translate        = false;
    fp->no_timestamps    = true;
    fp->single_segment   = true;
    fp->print_realtime   = false;
    fp->print_progress   = false;
    fp->print_special    = false;
    fp->suppress_blank   = true;
    fp->suppress_nst     = true;    // 压非语音幻觉段（"谢谢观看"类）——同传噪音高发
    // v0.5.5.2 真机取证（v0.5.5.1 日志 4 段全空转写）：detect_language=true 的语义是
    // "只检测语言然后 return 0"（whisper.cpp L7012），decoder 根本不跑——auto 挡
    // 每段恒定 11~12s（只跑 encoder 检测）+ 输出空。正确用法=language=nullptr 即可：
    // L6993 条件本身触发自动检测，检测完继续转写（官方 CLI -l auto 同款路径）。
    fp->language         = (std::string(langBuf) == "auto") ? nullptr : langBuf;
    fp->detect_language  = false;
    // v0.2.8：关闭 temperature 重试链。真机取证（v0.2.7 日志 4 段）：偏吵音频触发
    // decoder 复读（"你吃了吗×3"），质量闸门失败→默认 0.2 步进重试 6 轮全量解码，
    // 8.6~18.4s 后输出仍是复读文本——重试零收益纯烧时间（也是 v0.2.5 归因"图形状
    // 重建"时被误判的同源真凶：8908ms vs 本版 8652ms 同数量级）。同传取舍：立刻出
    // 不完美的字 > 10 秒后同样不完美的字。whisper.cpp L7042：inc<=0 → temperatures
    // 只含 [0.0] 单档贪婪，结构性关闭。复读残留由文案层处理，不在引擎层等。
    fp->temperature_inc  = 0.0f;
    // v0.2.9 复读环硬截断：whisper 对小模型+短音频+底噪会陷入 decoder 复读环
    // （真机取证 v0.2.8："晚上好"×55=165 token/3793ms，330 字喂 MT 陪翻 19.8s）。
    // 上游原生支持：whisper.cpp L7563 `i >= max_tokens` → completed，已生成文本保留。
    // tokenCap 由 Kotlin AsrRepeat.tokenCap(max(96, frames/4)) 决策（B 系列断言覆盖）：
    // 固定 64 会误伤 22s 长句（100 汉字≈60+token），自适应上限让正常语音永远撞不到，
    // 只有环会撞。<=0 = 不限制（整窗兜底/旧行为）。出文侧另有 AsrRepeat.collapse。
    fp->max_tokens       = tokenCap > 0 ? tokenCap : 0;

    // v0.3.0 段间上下文：whisper.cpp L7119 把 prompt_tokens 拼到 prompt_init 后面
    // （默认 SOT/lang/transcribe/not + prompt_tokens + 上文 audio），未指定 prompt_n_tokens
    // 时携带窗口外 KV；非空即生效。空串视作 nullptr。
    if (promptStr != nullptr && promptStr[0] != '\0') {
        fp->initial_prompt      = promptStr;
        fp->carry_initial_prompt = false;   // 不重带 prompt 进每窗口（vad 切段短、每段独立）
    }

    const auto st = std::chrono::steady_clock::now();
    // v0.5.5.11 B：early-stop 计数（定义在此，whisper.cpp 补丁处 extern 引用并
    // fetch_add）——前后差=本段触发次数，拼进 Kotlin 导出日志（WHISPER_LOG 只进
    // logcat，导出文件拿不到）。
    const uint64_t es0 = g_simul_early_stops.load(std::memory_order_relaxed);
    // v0.5.5.10 B 埋点：reset 后 timings 计数器只累计本次 whisper_full → get_timings
    // 得到本段 enc/dec/sample 拆分（真机取证 RTF 2.12 归因：encoder 还是 decoder）。
    whisper_reset_timings(ctx);
    const int rc = whisper_full(ctx, *fp, samples, (int) n);
    const uint64_t earlyStops = g_simul_early_stops.load(std::memory_order_relaxed) - es0;
    const auto msAsr = std::chrono::duration_cast<std::chrono::milliseconds>(
                           std::chrono::steady_clock::now() - st).count();
    float encMs = -1, decMs = -1, sampMs = -1;
    if (rc == 0) {
        if (whisper_timings * tm = whisper_get_timings(ctx)) {
            encMs = tm->encode_ms; decMs = tm->decode_ms; sampMs = tm->sample_ms;
            delete tm;   // get_timings 返回 new 出的 POD；上游无 free API（CLI 泄漏同款）
        }
    }
    // v0.5.5.11 B：存本段统计供 nativeAsrLastStats 取回拼进导出日志。
    // asrLock 串行化所有 run+取回（Kotlin transcribe 内紧邻调用），单写者安全。
    g_last_stats[0] = (jlong) encMs; g_last_stats[1] = (jlong) decMs;
    g_last_stats[2] = (jlong) sampMs; g_last_stats[3] = (jlong) earlyStops;
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    if (promptStr != nullptr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
    whisper_free_params(fp);

    if (rc != 0) { LOGE("asr run rc=%d n=%d", rc, (int) n); return fail(); }

    std::string text;
    const int nseg = whisper_full_n_segments(ctx);
    for (int i = 0; i < nseg; i++) {
        const char * s = whisper_full_get_segment_text(ctx, i);
        if (s) text += s;
    }
    // 结构化速度日志（真机取证用；同 WA measure: 前缀风格）
    // v0.5.5.10：enc/dec/sample 拆分（per-run 均值，reset 后单段=本段）。
    LOGI("measure: asr audio_ms=%d asr_ms=%lld rtf=%.3f segs=%d chars=%zu actx=%d enc_ms=%.0f dec_ms=%.0f samp_ms=%.0f",
         (int) (n / 16), (long long) msAsr, (double) msAsr / (n / 16.0),
         nseg, text.size(), (int) fp->audio_ctx, encMs, decMs, sampMs);

    jbyteArray arr = env->NewByteArray((jsize) text.size());
    if (arr && !text.empty())
        env->SetByteArrayRegion(arr, 0, (jsize) text.size(), (const jbyte *) text.data());
    return arr;
}

// v0.5.5.11 B：取回上一次 nativeAsrRun 的统计 [enc_ms, dec_ms, samp_ms,
// early_stops]（-1=未取到）。Kotlin 在 transcribe 的 asrLock 内紧邻调用。
JNIEXPORT jlongArray JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeAsrLastStats(JNIEnv * env, jclass) {
    jlongArray a = env->NewLongArray(4);
    if (a) env->SetLongArrayRegion(a, 0, 4, g_last_stats);
    return a;
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeAsrFree(JNIEnv *, jclass, jlong wctx) {
    auto * ctx = (whisper_context *) (intptr_t) wctx;
    if (ctx) { whisper_free(ctx); LOGI("asr freed"); }
}

// v0.2.7：模型窗帧数（small/base hparams n_audio_ctx=1500）——Kotlin initAsr 读一次供
// AsrBucket 决策。⚠ 必须 whisper_model_n_audio_ctx（模型参数）；whisper_n_len 走
// ctx->state->mel，init 时 state 未建返回 0/崩溃（模拟器实测 windowFrames=0 的根因）。
JNIEXPORT jint JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeAsrWindowFrames(JNIEnv *, jclass, jlong wctx) {
    auto * ctx = (whisper_context *) (intptr_t) wctx;
    return ctx ? (jint) whisper_model_n_audio_ctx(ctx) : 0;
}

// v0.5.5 核簇绑定：把**调用线程**绑到 mask 指定的核。llama/ggml/whisper 的推理
// 工作线程都在调用线程内派生（whisper.cpp v1.9.5 无独立线程池，probe 实证），
// pthread 创建时继承创建者亲和性 → 绑 worker 即绑全部派生线程。
JNIEXPORT jboolean JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativePinCallingThread(JNIEnv *, jclass, jlong mask) {
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int c = 0; c < 64; c++) if (mask & (1L << c)) CPU_SET(c, &set);
    const int rc = sched_setaffinity(0, sizeof(set), &set);
    if (rc != 0) LOGE("pin failed mask=%llx", (unsigned long long) mask);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

// ggml 日志重定向到 logcat（whisper 内部 WHISPER_LOG 走 ggml log，默认 printf 丢失）
static void jni_log_cb(ggml_log_level level, const char * text, void *) {
    if (!text) return;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", text); break;
        case GGML_LOG_LEVEL_WARN:  __android_log_print(ANDROID_LOG_WARN,  TAG, "%s", text); break;
        default:                   __android_log_print(ANDROID_LOG_INFO,  TAG, "%s", text); break;
    }
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_WhisperEngine_nativeSetLogBridge(JNIEnv *, jclass) {
    whisper_log_set(jni_log_cb, nullptr);
}

} // extern C
