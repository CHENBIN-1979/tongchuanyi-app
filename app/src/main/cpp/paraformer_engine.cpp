// paraformer_engine.cpp — 同传译 Paraformer-zh-small ASR JNI shim（sherpa-onnx C API）
//
// 设计（2026-10-15 v0.4.0）：
//   - 动机：whisper 自回归 decoder 对重复音节必然膨胀/幻觉（PC A/B 实证：真×6→"上"×8，
//     真×30→"(拍攝)"幻觉；真机"去"×22 同源）。Paraformer 是非自回归（NAR）一次性对齐，
//     结构上不可能复读环；且中文特化更准、int8 79MB 比 whisper base q8 还小、PC 实测 ~20× 快。
//   - sherpa-onnx 官方预编译 .so（libsherpa-onnx-c-api.so + libonnxruntime.so）走 jniLibs
//     出包 + IMPORTED SHARED 链接（同 local_engine 的 llama 预编译链纪律）。
//     onnxruntime 与 ggml 零符号交集 → 无需 -Bsymbolic 防串扰（whisper 双 ggml 教训不适用）。
//   - 每段一个 OfflineStream（便宜），recognizer 常驻。热词走
//     SherpaOnnxCreateOfflineStreamWithHotwords（补 whisper initial_prompt 失去的词典偏置）。
//   - 返回 byte[] UTF-8（emoji/补充平面教训同 WA/whisper shim）。
//   - language 参数保留签名兼容但忽略：Paraformer-zh-small 只认中文/英文，
//     Kotlin 侧只在 srcLang=="zh" 时调用本引擎（id 源仍走 whisper）。

#include <jni.h>
#include <android/log.h>
#include <chrono>
#include <string>

#include "sherpa-onnx/c-api/c-api.h"

#define TAG "ParaformerEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

extern "C" {

// asrInit(modelPath, tokensPath, threads) -> recognizer ptr (0 = fail)
JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_ParaformerEngine_nativeInit(JNIEnv * env, jclass,
                                                   jstring modelPath, jstring tokensPath,
                                                   jint threads) {
    const char * model = env->GetStringUTFChars(modelPath, nullptr);
    const char * tokens = env->GetStringUTFChars(tokensPath, nullptr);

    SherpaOnnxOfflineRecognizerConfig cfg = {};
    cfg.model_config.paraformer.model = model;
    cfg.model_config.tokens = tokens;
    cfg.model_config.num_threads = threads > 0 ? threads : 4;
    cfg.model_config.provider = "cpu";
    cfg.model_config.debug = 0;
    // decoding_method=nullptr → sherpa 按模型选默认（paraformer=greedy_search）
    // hotwords 走 per-stream（CreateOfflineStreamWithHotwords），词典热更新零重启

    const auto st = std::chrono::steady_clock::now();
    const SherpaOnnxOfflineRecognizer * rec = SherpaOnnxCreateOfflineRecognizer(&cfg);
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                        std::chrono::steady_clock::now() - st).count();
    env->ReleaseStringUTFChars(modelPath, model);
    env->ReleaseStringUTFChars(tokensPath, tokens);
    if (!rec) { LOGE("init FAILED"); return 0; }
    LOGI("init ok threads=%d load_ms=%lld", cfg.model_config.num_threads, (long long) ms);
    return (jlong) (intptr_t) rec;
}

// asrRun(rec, float[] pcm16k, hotwords(保留签名，忽略)) -> UTF-8 bytes
// ⚠ v0.4.0 冒烟实证：sherpa-onnx 的 contextual biasing（热词）**只支持 transducer 模型**；
// 对 Paraformer 调 CreateOfflineStreamWithHotwords → sherpa 内部直接 exit(-1) 杀进程
// （logcat: "Only transducer models support contextual biasing" + exited cleanly 255）。
// 因此 hotwords 参数保留（Kotlin 签名兼容）但 native 忽略；词典偏置由 MT 层兜。
JNIEXPORT jbyteArray JNICALL
Java_id_co_tongchuanyi_ParaformerEngine_nativeRun(JNIEnv * env, jclass, jlong recHandle,
                                                  jfloatArray pcm, jstring hotwords) {
    (void) hotwords;   // 见上：Paraformer 路径热词必崩，恒忽略
    auto fail = [&]() -> jbyteArray { return env->NewByteArray(0); };
    auto * rec = (const SherpaOnnxOfflineRecognizer *) (intptr_t) recHandle;
    if (!rec) return fail();

    const jsize n = env->GetArrayLength(pcm);
    if (n < 160) return fail();                     // <0.01s 不跑
    jfloat * samples = env->GetFloatArrayElements(pcm, nullptr);

    const SherpaOnnxOfflineStream * stream = SherpaOnnxCreateOfflineStream(rec);
    if (!stream) {
        env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
        LOGE("stream create failed");
        return fail();
    }

    const auto st = std::chrono::steady_clock::now();
    SherpaOnnxAcceptWaveformOffline(stream, 16000, samples, (int) n);
    SherpaOnnxDecodeOfflineStream(rec, stream);
    const auto msAsr = std::chrono::duration_cast<std::chrono::milliseconds>(
                           std::chrono::steady_clock::now() - st).count();
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);

    const SherpaOnnxOfflineRecognizerResult * r = SherpaOnnxGetOfflineStreamResult(stream);
    std::string text;
    if (r && r->text) text = r->text;
    SherpaOnnxDestroyOfflineRecognizerResult(r);
    SherpaOnnxDestroyOfflineStream(stream);

    // 结构化速度日志（同 whisper shim measure: 前缀，真机日志一眼对比两引擎）
    LOGI("measure: asr audio_ms=%d asr_ms=%lld rtf=%.3f chars=%zu engine=paraformer",
         (int) (n / 16), (long long) msAsr, (double) msAsr / (n / 16.0), text.size());

    jbyteArray arr = env->NewByteArray((jsize) text.size());
    if (arr && !text.empty())
        env->SetByteArrayRegion(arr, 0, (jsize) text.size(), (const jbyte *) text.data());
    return arr;
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_ParaformerEngine_nativeFree(JNIEnv *, jclass, jlong recHandle) {
    auto * rec = (const SherpaOnnxOfflineRecognizer *) (intptr_t) recHandle;
    if (rec) { SherpaOnnxDestroyOfflineRecognizer(rec); LOGI("freed"); }
}

} // extern C
