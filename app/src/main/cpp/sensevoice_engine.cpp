// sensevoice_engine.cpp — 同传译 SenseVoiceSmall ASR JNI shim（sherpa-onnx C API）
//
// 设计（2026-10-16 v0.5.1）：
//   - 动机：chenbin 真机反馈普通话不标准 → Paraformer 听错。PC A/B 实证（19 句：
//     干净/川/津/豫 + 压平语调/闷音退化）SenseVoice 方言与退化音频更稳
//     （"楼缸"→"楼高"不错），自带标点+ITN 数字规整对 MT 更友好。
//   - 与 paraformer_engine.cpp 同一 sherpa-onnx C API、同一出包纪律
//     （libsherpa-onnx-c-api.so IMPORTED SHARED，jniLibs 提供运行时）。
//   - hotwords 恒忽略：contextual biasing 只支持 transducer（v0.4.0 冒烟实证
//     Paraformer 传热词 exit(-1)；SenseVoice 同属非 transducer，同纪律）。
//   - language="zh" 固定：本 app 终稿链路只在 srcLang=="zh" 启用本引擎
//     （id 源仍走 whisper）；use_itn=1（数字规整，"三点"→"3点"对 MT 更友好）。
//   - 返回 byte[] UTF-8（emoji/补充平面教训同 WA/whisper shim）。

#include <jni.h>
#include <android/log.h>
#include <chrono>
#include <string>

#include "sherpa-onnx/c-api/c-api.h"

#define TAG "SenseVoiceEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

extern "C" {

// nativeInit(modelPath, tokensPath, threads) -> recognizer ptr (0 = fail)
JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_SenseVoiceEngine_nativeInit(JNIEnv * env, jclass,
                                                   jstring modelPath, jstring tokensPath,
                                                   jint threads) {
    const char * model = env->GetStringUTFChars(modelPath, nullptr);
    const char * tokens = env->GetStringUTFChars(tokensPath, nullptr);

    SherpaOnnxOfflineRecognizerConfig cfg = {};
    cfg.model_config.sense_voice.model = model;
    cfg.model_config.sense_voice.language = "zh";
    cfg.model_config.sense_voice.use_itn = 1;
    cfg.model_config.tokens = tokens;
    cfg.model_config.num_threads = threads > 0 ? threads : 4;
    cfg.model_config.provider = "cpu";
    cfg.model_config.debug = 0;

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

// nativeRun(rec, float[] pcm16k, hotwords(保留签名，恒忽略——非 transducer 必崩)) -> UTF-8 bytes
JNIEXPORT jbyteArray JNICALL
Java_id_co_tongchuanyi_SenseVoiceEngine_nativeRun(JNIEnv * env, jclass, jlong recHandle,
                                                  jfloatArray pcm, jstring hotwords) {
    (void) hotwords;
    auto fail = [&]() -> jbyteArray { return env->NewByteArray(0); };
    auto * rec = (const SherpaOnnxOfflineRecognizer *) (intptr_t) recHandle;
    if (!rec) return fail();

    const jsize n = env->GetArrayLength(pcm);
    if (n < 160) return fail();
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

    LOGI("measure: asr audio_ms=%d asr_ms=%lld rtf=%.3f chars=%zu engine=sensevoice",
         (int) (n / 16), (long long) msAsr, (double) msAsr / (n / 16.0), text.size());

    jbyteArray arr = env->NewByteArray((jsize) text.size());
    if (arr && !text.empty())
        env->SetByteArrayRegion(arr, 0, (jsize) text.size(), (const jbyte *) text.data());
    return arr;
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_SenseVoiceEngine_nativeFree(JNIEnv *, jclass, jlong recHandle) {
    auto * rec = (const SherpaOnnxOfflineRecognizer *) (intptr_t) recHandle;
    if (rec) { SherpaOnnxDestroyOfflineRecognizer(rec); LOGI("freed"); }
}

} // extern C
