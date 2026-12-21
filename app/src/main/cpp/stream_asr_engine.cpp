// stream_asr_engine.cpp — 同传译 流式 ASR JNI shim（sherpa-onnx OnlineRecognizer,
// streaming zipformer small bilingual zh-en, transducer）
//
// 设计（2026-10-16 v0.5.0 方案A 两段式）：
//   - 动机：v0.4.0 真机端到端中位 1.2s / p90 5.5s，瓶颈=「等 VAD 定段 + MT 整段」。
//     两段式：流式 zipformer 边说边出 partial → MT 提前出草稿译文；VAD 定段后
//     Paraformer 终稿重译替换（草稿行→终稿行，UI 已有 onDraft/onSegment 机制）。
//   - 线程纪律：AcceptWaveform 与 Decode 全部在本 shim 的调用线程（Kotlin 流式 worker）
//     串行执行——capture 线程只把 PCM 塞队列，不碰 stream（sherpa OnlineStream 非线程安全）。
//   - transducer 支持热词（contextual biasing）——v0.4.0 Paraformer 禁掉的热词在这层复活，
//     词典中文侧偏置 partial 文本。
//   - 每段一个 OnlineStream（便宜），recognizer 常驻。reset = destroy+create。
//   - 返回 String（partial 文本，UTF-8；JNI NewStringUTF 对 CJK 安全，BMP 内无问题；
//     补充平面字符 whisper shim 教训——ASR tokens.txt 不含 emoji，可接受）。

#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <string>

#include "sherpa-onnx/c-api/c-api.h"

#define TAG "StreamAsrEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

extern "C" {

// init(encoder, decoder, joiner, tokens, threads, hotwords|null) -> recHandle(0=fail)
// 注意：热词走 recognizer 级 hotwords_buf（v1.13.8 C API 支持），transducer 合法。
JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_StreamAsrEngine_nativeInit(JNIEnv * env, jclass,
        jstring encoder, jstring decoder, jstring joiner, jstring tokens,
        jint threads, jstring hotwords) {
    const char * enc = env->GetStringUTFChars(encoder, nullptr);
    const char * dec = env->GetStringUTFChars(decoder, nullptr);
    const char * jn  = env->GetStringUTFChars(joiner, nullptr);
    const char * tok = env->GetStringUTFChars(tokens, nullptr);
    const char * hw  = hotwords ? env->GetStringUTFChars(hotwords, nullptr) : nullptr;

    SherpaOnnxOnlineRecognizerConfig cfg = {};
    cfg.feat_config.sample_rate = 16000;
    cfg.feat_config.feature_dim = 80;
    cfg.model_config.transducer.encoder = enc;
    cfg.model_config.transducer.decoder = dec;
    cfg.model_config.transducer.joiner  = jn;
    cfg.model_config.tokens = tok;
    cfg.model_config.num_threads = threads > 0 ? threads : 2;
    cfg.model_config.provider = "cpu";
    cfg.decoding_method = "greedy_search";
    // 端点检测关掉——分段由我们的 VAD 管，stream 只负责出 partial。
    cfg.enable_endpoint = 0;
    if (hw) { cfg.hotwords_buf = hw; cfg.hotwords_score = 1.5f; }

    const SherpaOnnxOnlineRecognizer * rec = SherpaOnnxCreateOnlineRecognizer(&cfg);
    env->ReleaseStringUTFChars(encoder, enc);
    env->ReleaseStringUTFChars(decoder, dec);
    env->ReleaseStringUTFChars(joiner, jn);
    env->ReleaseStringUTFChars(tokens, tok);
    if (hw) env->ReleaseStringUTFChars(hotwords, hw);
    if (!rec) { LOGE("init FAILED"); return 0; }
    LOGI("init ok threads=%d hotwords=%d", cfg.model_config.num_threads, hw ? 1 : 0);
    return (jlong) (intptr_t) rec;
}

// createStream(rec) -> streamHandle(0=fail)
JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_StreamAsrEngine_nativeCreateStream(JNIEnv *, jclass, jlong recHandle) {
    auto * rec = (const SherpaOnnxOnlineRecognizer *) (intptr_t) recHandle;
    if (!rec) return 0;
    const SherpaOnnxOnlineStream * st = SherpaOnnxCreateOnlineStream(rec);
    return (jlong) (intptr_t) st;
}

// feedAndDecode(rec, stream, float[] pcm) -> partial text ("" = 无变化/无输出)
// 一次调用 = AcceptWaveform + 全部 ready 步 decode + 取当前累计文本。
JNIEXPORT jstring JNICALL
Java_id_co_tongchuanyi_StreamAsrEngine_nativeFeed(JNIEnv * env, jclass, jlong recHandle,
                                                  jlong streamHandle, jfloatArray pcm) {
    auto * rec = (const SherpaOnnxOnlineRecognizer *) (intptr_t) recHandle;
    auto * st  = (const SherpaOnnxOnlineStream *) (intptr_t) streamHandle;
    if (!rec || !st) return env->NewStringUTF("");
    const jsize n = env->GetArrayLength(pcm);
    if (n > 0) {
        jfloat * samples = env->GetFloatArrayElements(pcm, nullptr);
        SherpaOnnxOnlineStreamAcceptWaveform(st, 16000, samples, (int) n);
        env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
        while (SherpaOnnxIsOnlineStreamReady(rec, st))
            SherpaOnnxDecodeOnlineStream(rec, st);
    }
    const SherpaOnnxOnlineRecognizerResult * r = SherpaOnnxGetOnlineStreamResult(rec, st);
    std::string text;
    if (r && r->text) text = r->text;
    if (r) SherpaOnnxDestroyOnlineRecognizerResult(r);
    return env->NewStringUTF(text.c_str());
}

// resetStream(rec, oldStream) -> new streamHandle（destroy+create，避免 stream 内部状态泄漏）
JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_StreamAsrEngine_nativeReset(JNIEnv *, jclass, jlong recHandle,
                                                   jlong streamHandle) {
    auto * rec = (const SherpaOnnxOnlineRecognizer *) (intptr_t) recHandle;
    auto * st  = (const SherpaOnnxOnlineStream *) (intptr_t) streamHandle;
    if (st) SherpaOnnxDestroyOnlineStream(st);
    if (!rec) return 0;
    return (jlong) (intptr_t) SherpaOnnxCreateOnlineStream(rec);
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_StreamAsrEngine_nativeFreeStream(JNIEnv *, jclass, jlong streamHandle) {
    auto * st = (const SherpaOnnxOnlineStream *) (intptr_t) streamHandle;
    if (st) SherpaOnnxDestroyOnlineStream(st);
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_StreamAsrEngine_nativeFree(JNIEnv *, jclass, jlong recHandle) {
    auto * rec = (const SherpaOnnxOnlineRecognizer *) (intptr_t) recHandle;
    if (rec) { SherpaOnnxDestroyOnlineRecognizer(rec); LOGI("freed"); }
}

// ---------------------------------------------------------------------------
// v0.5.5.16: ZipIdEngine aliases — Indonesian streaming Zipformer2 (spacewave/
// sherpa-onnx-streaming-zipformer2-id) loads a SECOND OnlineRecognizer instance
// from the same native code. Kotlin-side object ZipIdEngine declares the same
// external funs; bodies are identical, so we just forward to the implementations
// above. Two handles (zh-en draft + id main) coexist; each Kotlin object keeps
// its own lock (handle-level serialization only).
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_ZipIdEngine_nativeInit(JNIEnv * env, jclass,
        jstring encoder, jstring decoder, jstring joiner, jstring tokens,
        jint threads, jstring hotwords) {
    return Java_id_co_tongchuanyi_StreamAsrEngine_nativeInit(
        env, nullptr, encoder, decoder, joiner, tokens, threads, hotwords);
}

JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_ZipIdEngine_nativeCreateStream(JNIEnv * env, jclass, jlong recHandle) {
    return Java_id_co_tongchuanyi_StreamAsrEngine_nativeCreateStream(env, nullptr, recHandle);
}

JNIEXPORT jstring JNICALL
Java_id_co_tongchuanyi_ZipIdEngine_nativeFeed(JNIEnv * env, jclass, jlong recHandle,
                                              jlong streamHandle, jfloatArray pcm) {
    return Java_id_co_tongchuanyi_StreamAsrEngine_nativeFeed(env, nullptr, recHandle, streamHandle, pcm);
}

JNIEXPORT jlong JNICALL
Java_id_co_tongchuanyi_ZipIdEngine_nativeReset(JNIEnv * env, jclass, jlong recHandle,
                                               jlong streamHandle) {
    return Java_id_co_tongchuanyi_StreamAsrEngine_nativeReset(env, nullptr, recHandle, streamHandle);
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_ZipIdEngine_nativeFreeStream(JNIEnv * env, jclass, jlong streamHandle) {
    Java_id_co_tongchuanyi_StreamAsrEngine_nativeFreeStream(env, nullptr, streamHandle);
}

JNIEXPORT void JNICALL
Java_id_co_tongchuanyi_ZipIdEngine_nativeFree(JNIEnv * env, jclass, jlong recHandle) {
    Java_id_co_tongchuanyi_StreamAsrEngine_nativeFree(env, nullptr, recHandle);
}

// transcribeSegment(rec, pcm) -> final text. Creates a throwaway stream, feeds
// the whole segment in 1600-sample chunks (decode-each, same discipline as the
// draft loop), takes the accumulated text and destroys the stream. RNN-T has no
// whisper-style repetition loop, so a full-segment re-feed is safe and costs
// ~RTF 0.05 (8s segment ≈ 0.4s on 4 threads). Used as the id-source FINAL pass
// in v0.5.5.16 (replaces whisper small-id when zid models are installed).
JNIEXPORT jstring JNICALL
Java_id_co_tongchuanyi_ZipIdEngine_nativeTranscribe(JNIEnv * env, jclass, jlong recHandle,
                                                    jfloatArray pcm) {
    auto * rec = (const SherpaOnnxOnlineRecognizer *) (intptr_t) recHandle;
    if (!rec) return env->NewStringUTF("");
    const jsize n = env->GetArrayLength(pcm);
    const SherpaOnnxOnlineStream * st = SherpaOnnxCreateOnlineStream(rec);
    if (!st) return env->NewStringUTF("");
    std::string text;
    if (n > 0) {
        jfloat * samples = env->GetFloatArrayElements(pcm, nullptr);
        const int CH = 1600;
        for (jsize off = 0; off < n; off += CH) {
            const jsize len = std::min<jsize>(CH, n - off);
            SherpaOnnxOnlineStreamAcceptWaveform(st, 16000, samples + off, (int) len);
            while (SherpaOnnxIsOnlineStreamReady(rec, st))
                SherpaOnnxDecodeOnlineStream(rec, st);
        }
        env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
        SherpaOnnxOnlineStreamInputFinished(st);
        while (SherpaOnnxIsOnlineStreamReady(rec, st))
            SherpaOnnxDecodeOnlineStream(rec, st);
    }
    const SherpaOnnxOnlineRecognizerResult * r = SherpaOnnxGetOnlineStreamResult(rec, st);
    if (r && r->text) text = r->text;
    if (r) SherpaOnnxDestroyOnlineRecognizerResult(r);
    SherpaOnnxDestroyOnlineStream(st);
    return env->NewStringUTF(text.c_str());
}

} // extern C
