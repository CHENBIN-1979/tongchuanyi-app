package id.co.tongchuanyi

import android.content.Context
import android.net.TrafficStats
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/*
 * ModelManager.kt — 应用内模型下载器（移植 wa-translate M2，注册表换成同传译三件套）。
 *
 * 注册表（2026-10-15 v0.5.2 换 MT；sha=HF API tree 的 lfs oid 实测）：
 *   idxq4    Index-Translate-2B.Q4_K_M.gguf 1,312,164,352B
 *            sha 044b313d…（HF 官方 SHA256SUMS 比对 + AVD 引擎 A/B 20/20 全对件）
 *   hyq4     Hy-MT2-1.8B-Q4_K_M.gguf   1,133,080,448B  ← v0.5.2 起 legacy：
 *            不再必装不进 SPECS，仅保留条目供已装用户手动删除腾空间
 *   wspsmall ggml-small-q8_0.bin          264,464,607B
 *            sha 49c8fb02b65e…（ggerganov/whisper.cpp；264MB 内存 ~0.8GB，RTF 有余量）
 *   silero   ggml-silero-v5.1.2.bin           885,098B
 *            sha 29940d98d42b…（ggml-org/whisper-vad；whisper.cpp 内置 VAD 加载格式）
 *
 * 源：HUGGINGFACE 直连 / HF-MIRROR（国内网络备用）/ MODELSCOPE（whisper 系无 ms 同步则回落）。
 * 断点续传/sha 校验/重试退避逻辑与 WA M2 逐字一致。
 */
object ModelManager {

    private const val TAG = "tongchuanyi"
    private const val MAX_ATTEMPTS = 5

    enum class Source { HUGGINGFACE, HFMIRROR, MODELSCOPE }
    enum class State { IDLE, RUNNING, VERIFYING, READY, FAILED }

    class ModelSpec(
        val id: String, val title: String, val fileName: String,
        val sizeBytes: Long, val sha256: String,
        val urls: Map<Source, String>,
    )

    class Progress(
        val specId: String, val state: State,
        val done: Long, val total: Long,
        val bytesPerSec: Long, val note: String,
    )

    // v0.5.2 新 MT：Index-Translate-2B（qwen35 SSM 混合架构，APK 内 libllama 已带
    // qwen35 graph 支持，实锤）。AVD 引擎 A/B 20/20 全对（Pak→先生、450rb→45万印尼盾、
    // Semarang→三宝垄），tg128 与 Hy 持平。输出恒带空 think 块前缀，
    // 由引擎侧剥离（local_engine.cpp kThinkWrap）。
    val IDXQ4 = ModelSpec(
        id = "idxq4", title = "翻译模型 Index-Translate 2B Q4（1251MB，必装）",
        fileName = "Index-Translate-2B.Q4_K_M.gguf", sizeBytes = 1_312_164_352L,
        sha256 = "044b313d29342bd3b2c77cbb64023ca0d209bd9b3247763f9d162767ef2d746a",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/IndexTeam/Index-Translate-2B-GGUF/resolve/main/Index-Translate-2B.Q4_K_M.gguf",
            Source.HFMIRROR to "https://hf-mirror.com/IndexTeam/Index-Translate-2B-GGUF/resolve/main/Index-Translate-2B.Q4_K_M.gguf",
        ),
    )

    // v0.5.2 legacy：上一代 MT（Hy）。不进 SPECS=不再必装、不再给下载；
    // 已装用户在设置页显示"已停用可删除"行，手动删除腾 1080MB（不静默删）。
    val HYQ4 = ModelSpec(
        id = "hyq4", title = "旧翻译模型 Hy-MT2 1.8B Q4（1080MB，已停用）",
        fileName = "Hy-MT2-1.8B-Q4_K_M.gguf", sizeBytes = 1_133_080_448L,
        sha256 = "dc5f44fcf1fa496ee7ad725982c0c8c553a4de00259b53af84c4b89fb0c06699",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/tencent/Hy-MT2-1.8B-GGUF/resolve/main/Hy-MT2-1.8B-Q4_K_M.gguf",
            Source.HFMIRROR to "https://hf-mirror.com/tencent/Hy-MT2-1.8B-GGUF/resolve/main/Hy-MT2-1.8B-Q4_K_M.gguf",
        ),
    )

    val WSP_SMALL = ModelSpec(
        id = "wspsmall", title = "语音识别 Whisper small q8（264MB，精度好、慢）",
        fileName = "ggml-small-q8_0.bin", sizeBytes = 264_464_607L,
        sha256 = "49c8fb02b65e6049d5fa6c04f81f53b867b5ec9540406812c643f177317f779f",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q8_0.bin",
            Source.HFMIRROR to "https://hf-mirror.com/ggerganov/whisper.cpp/resolve/main/ggml-small-q8_0.bin",
        ),
    )

    // v0.5.5.9：印尼语专用 Whisper 微调（maleo-ai/whisper-small-id，Apache-2.0）。
    // 本机 fleurs id_id 60 条复测 WER 9.4%（现用 ggml-small-q8_0 15.9%），官方
    // Common Voice id 8.9 vs 21.1；训练含电话/Opus/AAC/噪声增强，贴近手机同传工况。
    // GGUF q8_0 官方仓库直供（264,464,624 字节，与 ggml-small-q8_0 体积几乎一致）。
    // 注意：输出恒小写无标点；仅用于印尼语源，中文源仍走 SenseVoice/Paraformer。
    val WSP_SMALL_ID = ModelSpec(
        id = "wspid", title = "语音识别 Whisper small-id 印尼语专用 q8（264MB，推荐）",
        fileName = "ggml-small-id-q8_0.bin", sizeBytes = 264_464_624L,
        sha256 = "4f976a9aeae18e30d2043887302fe35ba45e8f8cb0a9f9f727d56d32cdef33c9",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/maleo-ai/whisper-small-id/resolve/main/ggml-small-id-q8_0.bin",
            Source.HFMIRROR to "https://hf-mirror.com/maleo-ai/whisper-small-id/resolve/main/ggml-small-id-q8_0.bin",
        ),
    )

    // v0.2.2：Whisper base q8，encoder 算力比 small 小 ~3×，
    // ASR 单段从 ~8s 降到 ~3s，代价是中文/印尼文识别精度略降。设置页可选 A/B 验证。
    // v0.2.3：size/sha 换成 HF API 实测（ggerganov/whisper.cpp tree，2026-10-13），
    // 旧值 78,514,879 是猜的且空 sha 会让下载校验必失败。
    val WSP_BASE = ModelSpec(
        id = "wspbase", title = "语音识别 Whisper base q8（78MB，快、精度略降）",
        fileName = "ggml-base-q8_0.bin", sizeBytes = 81_768_585L,
        sha256 = "c577b9a86e7e048a0b7eada054f4dd79a56bbfa911fbdacf900ac5b567cbb7d9",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q8_0.bin",
            Source.HFMIRROR to "https://hf-mirror.com/ggerganov/whisper.cpp/resolve/main/ggml-base-q8_0.bin",
        ),
    )

    val SILERO_VAD = ModelSpec(
        id = "silero", title = "断句模型 Silero VAD v5（0.8MB，必装）",
        fileName = "ggml-silero-v5.1.2.bin", sizeBytes = 885_098L,
        sha256 = "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/ggml-org/whisper-vad/resolve/main/ggml-silero-v5.1.2.bin",
            Source.HFMIRROR to "https://hf-mirror.com/ggml-org/whisper-vad/resolve/main/ggml-silero-v5.1.2.bin",
        ),
    )

    // v0.5.5.12：中印互译固定最优配置——必装只剩 MT + VAD。通用 Whisper small
    // 从必装降级为 legacy 回退（存量已装用户仍可用），不再逼新用户下载 264MB。
    val SPECS: List<ModelSpec> = listOf(IDXQ4, SILERO_VAD)
    val WSP_SPECS: List<ModelSpec> = listOf(WSP_SMALL, WSP_BASE, WSP_SMALL_ID)

    // v0.4.0：Paraformer-zh-small int8（sherpa-onnx 官方 csukuangfj 仓库；sha=本地实测
    // + HF tree lfs oid 双对 3ef6c193…）。NAR 非自回归——whisper 叠字膨胀/幻觉的根治。
    // 与 tokens.txt 成对（74KB 非 lfs，plain sha）。不进 SPECS=不逼装、可选。
    val PF_MODEL = ModelSpec(
        id = "pfmodel", title = "语音识别 Paraformer 中文 int8（78MB，推荐，防叠字）",
        fileName = "paraformer-model.int8.onnx", sizeBytes = 81_828_675L,
        sha256 = "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/model.int8.onnx",
            Source.HFMIRROR to "https://hf-mirror.com/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/model.int8.onnx",
        ),
    )
    val PF_TOKENS = ModelSpec(
        id = "pftokens", title = "Paraformer 词表（74KB，随 Paraformer 自动下载）",
        fileName = "paraformer-tokens.txt", sizeBytes = 75_352L,
        sha256 = "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/tokens.txt",
            Source.HFMIRROR to "https://hf-mirror.com/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/tokens.txt",
        ),
    )
    val PF_SPECS: List<ModelSpec> = listOf(PF_MODEL, PF_TOKENS)
    fun pfReady(context: Context): Boolean = PF_SPECS.all { isReady(context, it) }

    // v0.5.1：SenseVoiceSmall int8（zh-en-ja-ko-yue + 中文方言，多口音鲁棒）。
    // 动机（chenbin 真机反馈 2026-10-16）：普通话不标准 → Paraformer 听错。
    // PC A/B 实证（19 句：干净/川/津/豫 + 压平语调/闷音退化）：SenseVoice 方言与
    // 退化音频全对且更稳（"楼缸"→"楼高"不错），自带标点+ITN 数字规整对 MT 更友好；
    // 代价 239MB（vs 82MB）、PC +0.24s/段（远小于 MT 1.4s）。sherpa-onnx 同一 C API。
    // HF 源有效（302 实测 2026-10-16），无需自托管。sha=本地解包件实测。
    val SV_MODEL = ModelSpec(
        id = "svmodel", title = "语音识别 SenseVoice 多语 int8（239MB，口音/方言最稳）",
        fileName = "sensevoice-model.int8.onnx", sizeBytes = 239_233_841L,
        sha256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
            Source.HFMIRROR to "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
        ),
    )
    val SV_TOKENS = ModelSpec(
        id = "svtokens", title = "SenseVoice 词表（316KB，随 SenseVoice 自动下载）",
        fileName = "sensevoice-tokens.txt", sizeBytes = 315_894L,
        sha256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
        urls = mapOf(
            Source.HUGGINGFACE to "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
            Source.HFMIRROR to "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
        ),
    )
    val SV_SPECS: List<ModelSpec> = listOf(SV_MODEL, SV_TOKENS)
    fun svReady(context: Context): Boolean = SV_SPECS.all { isReady(context, it) }

    // v0.5.0 方案A：streaming zipformer small bilingual zh-en int8（流式草稿链路）。
    // 原 HF 仓库 csukuangfj/…-2023-02-16 已下架（401 实测 2026-10-16）；单文件自托管
    // 在 CHENBIN-1979 GitHub release（sha=本地解包件实测，与官方 tar.bz2 内容一致）。
    private val ST_BASE = "https://github.com/CHENBIN-1979/tcy-models/releases/download/zipformer-small-bilingual-v1"
    val ST_ENC = ModelSpec(
        id = "stenc", title = "流式识别 Zipformer 中英 int8（41MB，边说边出草稿）",
        fileName = "stream-enc.int8.onnx", sizeBytes = 42_980_793L,
        sha256 = "db6f51551762e40e549166fe041ea3e45464370b595e9ad23f06478ec3794fbb",
        urls = mapOf(Source.HUGGINGFACE to "$ST_BASE/stream-enc.int8.onnx"),
    )
    val ST_DEC = ModelSpec(
        id = "stdec", title = "流式识别 Zipformer decoder（3.3MB，随流式模型自动下载）",
        fileName = "stream-dec.int8.onnx", sizeBytes = 3_486_740L,
        sha256 = "4b618d383af304cfae281dbf0a53e8bf442c2f0502256cd5694bd6567ebdd834",
        urls = mapOf(Source.HUGGINGFACE to "$ST_BASE/stream-dec.int8.onnx"),
    )
    val ST_JOINER = ModelSpec(
        id = "stjoiner", title = "流式识别 Zipformer joiner（3.1MB，随流式模型自动下载）",
        fileName = "stream-joiner.int8.onnx", sizeBytes = 3_228_485L,
        sha256 = "bdda356d6f9b8c2d7cee9ee0e26075fa537490f7fd06520be408d287073667b9",
        urls = mapOf(Source.HUGGINGFACE to "$ST_BASE/stream-joiner.int8.onnx"),
    )
    val ST_TOKENS = ModelSpec(
        id = "sttokens", title = "流式识别词表（55KB，随流式模型自动下载）",
        fileName = "stream-tokens.txt", sizeBytes = 56_317L,
        sha256 = "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3",
        urls = mapOf(Source.HUGGINGFACE to "$ST_BASE/stream-tokens.txt"),
    )
    val STREAM_SPECS: List<ModelSpec> = listOf(ST_ENC, ST_DEC, ST_JOINER, ST_TOKENS)
    fun streamReady(context: Context): Boolean = STREAM_SPECS.all { isReady(context, it) }

    // v0.5.5.16：印尼语流式 Zipformer2（spacewave/sherpa-onnx-streaming-zipformer2-id，
    // MIT，2025-11-22）。桌面 4 线程实测 RTF 0.050（whisper small-id -ac=0.19、全量
    // 0.53），fleurs 60 条 WER 10.1%/CER 5.3%（≈ maleo -ac 手机实际挡 10.4%），四件套
    // 合计 ~71MB（maleo q8 264MB 的 1/4）。定段后整段重喂出终稿（RNN-T 无 whisper
    // 复读环），替代 id 源 whisper；small-id 降为未装 zid 用户的备选。
    private const val ZID_BASE = "https://huggingface.co/spacewave/sherpa-onnx-streaming-zipformer2-id/resolve/main"
    private const val ZID_BASE_M = "https://hf-mirror.com/spacewave/sherpa-onnx-streaming-zipformer2-id/resolve/main"
    private const val ZID_STEM = "iter-100000-avg-15-chunk-32-left-256"
    val ZID_ENC = ModelSpec(
        id = "zidenc", title = "印尼语流式识别 Zipformer2 int8（71MB 四件套，推荐）",
        fileName = "zid-enc.int8.onnx", sizeBytes = 70_103_186L,
        sha256 = "3a6f85f5d199ad0d495562988af017a75d4ae81b51126db240d959b065d6eaad",
        urls = mapOf(Source.HUGGINGFACE to "$ZID_BASE/encoder-$ZID_STEM.int8.onnx",
                     Source.HFMIRROR to "$ZID_BASE_M/encoder-$ZID_STEM.int8.onnx"),
    )
    val ZID_DEC = ModelSpec(
        id = "ziddec", title = "印尼语流式 Zipformer2 decoder（0.5MB，随流式模型自动下载）",
        fileName = "zid-dec.int8.onnx", sizeBytes = 540_688L,
        sha256 = "6544848ca80b557ec3c8569169522dc6243b5bc9b296ea73791728510caacb4a",
        urls = mapOf(Source.HUGGINGFACE to "$ZID_BASE/decoder-$ZID_STEM.int8.onnx",
                     Source.HFMIRROR to "$ZID_BASE_M/decoder-$ZID_STEM.int8.onnx"),
    )
    val ZID_JOINER = ModelSpec(
        id = "zidjoiner", title = "印尼语流式 Zipformer2 joiner（0.25MB，随流式模型自动下载）",
        fileName = "zid-joiner.int8.onnx", sizeBytes = 259_417L,
        sha256 = "4b89d96292460a92dedcb39e0b17904f10dbad335a8ab11015e567b4864102e0",
        urls = mapOf(Source.HUGGINGFACE to "$ZID_BASE/joiner-$ZID_STEM.int8.onnx",
                     Source.HFMIRROR to "$ZID_BASE_M/joiner-$ZID_STEM.int8.onnx"),
    )
    val ZID_TOKENS = ModelSpec(
        id = "zidtokens", title = "印尼语流式词表（5KB，随流式模型自动下载）",
        fileName = "zid-tokens.txt", sizeBytes = 5_403L,
        sha256 = "f0b6f5bf602d96f60d79bb17192c51eeffb6189250f132b1dfdf72b130d66968",
        urls = mapOf(Source.HUGGINGFACE to "$ZID_BASE/tokens.txt",
                     Source.HFMIRROR to "$ZID_BASE_M/tokens.txt"),
    )
    val ZID_SPECS: List<ModelSpec> = listOf(ZID_ENC, ZID_DEC, ZID_JOINER, ZID_TOKENS)
    fun zidReady(context: Context): Boolean = ZID_SPECS.all { isReady(context, it) }

    /** v0.5.5.12：中印互译固定最优配置——不再提供引擎/挡位选择。
     *  zh 源：SenseVoice（口音/方言最稳，PC A/B 实证）→ 未装回退 legacy
     *  Paraformer（存量用户）→ 再回退 legacy 通用 Whisper small。
     *  id 源：v0.5.5.16 起 zipformer2-id（zid，流式，RTF 0.05）→ 未装回退
     *  small-id（maleo whisper 微调）→ 再回退 generic small（存量用户）。
     *  偏好键 asrEngine/wspModel 已废弃不读。 */
    fun activeAsrZh(context: Context): String = when {
        svReady(context) -> "sensevoice"
        pfReady(context) -> "paraformer"
        else -> "whisper"
    }
    /** v0.5.5.16：id 源首选引擎 = "zipformer-id"（zid 四件套就绪）；否则维持
     *  whisper 路径（small-id → generic small）。 */
    fun activeAsrId(context: Context): String =
        if (zidReady(context)) "zipformer-id" else "whisper"
    fun activeWsp(context: Context): ModelSpec =
        if (isReady(context, WSP_SMALL_ID)) WSP_SMALL_ID else WSP_SMALL

    /** v0.3.0：采集输入源（MIC=原始麦克风，VOICE_RECOGNITION=系统预处理的近场识别源）
     *  默认 MIC。远场/外放场景（平板外放给手机听）= MIC 避免 AGC/NS/AEC 误处理；
     *  真人近场说话= VOICE_RECOGNITION 让系统预处理帮一把（更安静）。 */
    fun readAudioSourcePref(context: Context): String =
        context.getSharedPreferences("tcy", Context.MODE_PRIVATE).getString("audioSource", "MIC") ?: "MIC"
    fun writeAudioSourcePref(context: Context, v: String) =
        context.getSharedPreferences("tcy", Context.MODE_PRIVATE).edit().putString("audioSource", v).apply()

    fun spec(id: String): ModelSpec? = (SPECS + HYQ4 + WSP_BASE + WSP_SMALL_ID + PF_SPECS + SV_SPECS + ZID_SPECS).firstOrNull { it.id == id }

    fun allReady(context: Context): Boolean = SPECS.all { isReady(context, it) }

    /** v0.5.3 真机 bug（2026-10-17 chenbin 截图）：首页闸门硬编码 SPECS 与实际
     *  引擎不一致 → 本函数复刻 startSession 的就绪判定。
     *  v0.5.5.12：中印互译固定配置——MT(idxq4) + VAD(silero) 必装；
     *  zh2id = SenseVoice（或 legacy Paraformer/generic small 任一就绪）；
     *  id2zh = small-id（或 legacy generic small）；
     *  auto = whisper(id 挡位) + SenseVoice 都要就绪（中文段重转写依赖）。 */
    fun sessionGateReady(context: Context): Boolean {
        val sp = context.getSharedPreferences("tcy", Context.MODE_PRIVATE)
        val direction = sp.getString("direction", "id2zh") ?: "id2zh"
        if (!isReady(context, spec("idxq4")!!) || !isReady(context, spec("silero")!!)) return false
        // v0.5.5.16：id 源首选 zid（四件套）；未装回退 small-id/generic small。
        val idAsrReady = zidReady(context) || isReady(context, activeWsp(context))
        if (direction == "auto") return idAsrReady && svReady(context)
        return if (direction == "zh2id") {
            svReady(context) || pfReady(context) || isReady(context, WSP_SMALL)
        } else {
            idAsrReady
        }
    }

    fun modelsDir(context: Context): File =
        File(context.filesDir, "models").apply { mkdirs() }

    fun modelFile(context: Context, s: ModelSpec): File = File(modelsDir(context), s.fileName)
    private fun partFile(context: Context, s: ModelSpec): File =
        File(modelsDir(context), s.fileName + ".part")

    fun isReady(context: Context, s: ModelSpec): Boolean {
        val f = modelFile(context, s)
        if (!f.isFile || f.length() != s.sizeBytes) return false
        val sp = context.getSharedPreferences("tcy", Context.MODE_PRIVATE)
        return sp.getString("model_ok_" + s.id, null) == s.sha256.lowercase()
    }

    /** sideload：/sdcard/Android/data/<pkg>/files/models 下同文件名+同大小 → 移入正式目录
     *  并后台 sha256 校验（校验通过自动置 model_ok，UI 轮询刷绿）。 */
    fun adoptSideload(context: Context, s: ModelSpec): Boolean {
        val ext = context.getExternalFilesDir("models") ?: return false
        val src = File(ext, s.fileName)
        if (!src.isFile || src.length() != s.sizeBytes) return false
        val dst = modelFile(context, s)
        if (dst.isFile && dst.length() == s.sizeBytes) { verifyAsync(context, s); return true }
        val moved = runCatching {
            if (dst.isFile) dst.delete()
            if (src.renameTo(dst)) true
            else { src.copyTo(dst, overwrite = true); src.delete(); true }
        }.isSuccess
        if (moved) verifyAsync(context, s)
        return moved
    }

    /** 后台 sha 校验（1GB≈10-20s）；通过=model_ok。重复调用幂等。 */
    private val verifying = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    fun verifyAsync(context: Context, s: ModelSpec) {
        if (isReady(context, s)) return
        if (verifying.putIfAbsent(s.id, true) != null) return
        val app = context.applicationContext
        Thread {
            try {
                val actual = sha256OfFile(modelFile(app, s))
                if (actual.equals(s.sha256, true)) {
                    app.getSharedPreferences("tcy", Context.MODE_PRIVATE).edit()
                        .putString("model_ok_" + s.id, s.sha256.lowercase()).apply()
                    LogBuf.log("sideload 校验通过 ${s.id}")
                    emit(Progress(s.id, State.READY, s.sizeBytes, s.sizeBytes, 0, "✔ sideload 接管完成"))
                } else {
                    runCatching { modelFile(app, s).delete() }
                    LogBuf.log("sideload 校验失败 ${s.id}（文件已删，需重下）")
                    emit(Progress(s.id, State.FAILED, 0, s.sizeBytes, 0, "✘ sideload 文件 sha 不符"))
                }
            } finally {
                verifying.remove(s.id)
            }
        }.start()
    }

    fun partBytes(context: Context, s: ModelSpec): Long {
        val p = partFile(context, s)
        return if (p.isFile && p.length() in 1 until s.sizeBytes) p.length() else 0L
    }

    fun sourceOf(context: Context): Source =
        when (context.getSharedPreferences("tcy", Context.MODE_PRIVATE).getString("model_src", "hf")) {
            "ms" -> Source.MODELSCOPE
            "hfm" -> Source.HFMIRROR
            else -> Source.HUGGINGFACE
        }

    fun setSource(context: Context, src: Source) {
        context.getSharedPreferences("tcy", Context.MODE_PRIVATE).edit()
            .putString("model_src", when (src) {
                Source.MODELSCOPE -> "ms"; Source.HFMIRROR -> "hfm"; else -> "hf"
            }).apply()
    }

    // ---- 下载调度（单任务后台线程；UI 经 listener 收主线程进度回调）——同 WA M2 逐字 ----
    private val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val mainH = Handler(Looper.getMainLooper())
    @Volatile private var activeId: String? = null
    @Volatile private var cancelReq = AtomicBoolean(false)
    @Volatile private var listener: ((Progress) -> Unit)? = null

    fun setListener(l: ((Progress) -> Unit)?) { listener = l }
    fun busy(): Boolean = activeId != null

    fun delete(context: Context, s: ModelSpec) {
        if (activeId == s.id) cancelReq.set(true)
        runCatching { modelFile(context, s).delete() }
        runCatching { partFile(context, s).delete() }
        context.getSharedPreferences("tcy", Context.MODE_PRIVATE).edit()
            .remove("model_ok_" + s.id).apply()
        LogBuf.log("模型删除 ${s.id}")
    }

    fun download(context: Context, s: ModelSpec, forceUrl: String? = null): Boolean {
        if (activeId != null) {
            emit(Progress(s.id, State.FAILED, 0, s.sizeBytes, 0, "已有下载任务在跑（$activeId），先等它结束"))
            return false
        }
        val app = context.applicationContext
        val need = s.sizeBytes + 50_000_000L
        val st = StatFs(app.filesDir.path)
        if (st.availableBytes < need) {
            emit(Progress(s.id, State.FAILED, 0, s.sizeBytes, 0,
                "存储空间不足（需约 ${"%.0f".format(need / 1048576.0)} MB）"))
            return false
        }
        val url = forceUrl ?: s.urls[sourceOf(app)] ?: s.urls[Source.HUGGINGFACE]
        if (url == null) {
            emit(Progress(s.id, State.FAILED, 0, s.sizeBytes, 0, "该模型无可用源地址"))
            return false
        }
        activeId = s.id; cancelReq = AtomicBoolean(false)
        exec.execute { runDownload(app, s, url) }
        return true
    }

    fun cancel() { cancelReq.set(true) }

    private fun runDownload(app: Context, s: ModelSpec, urlStr: String) {
        TrafficStats.setThreadStatsTag(0x54435901)
        val part = partFile(app, s)
        var attempt = 0
        var lastErr = "未知错误"
        try {
            while (attempt < MAX_ATTEMPTS && !cancelReq.get()) {
                attempt++
                var conn: HttpURLConnection? = null
                try {
                    val from = if (part.isFile) part.length().coerceAtMost(s.sizeBytes - 1) else 0L
                    conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15_000; readTimeout = 30_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "tongchuanyi/0.1")
                        if (from > 0) setRequestProperty("Range", "bytes=$from-")
                    }
                    conn.connect()
                    when {
                        conn.responseCode == 206 && from > 0 -> {}
                        conn.responseCode == 200 -> { part.delete() }
                        else -> error("HTTP ${conn.responseCode}")
                    }
                    val startFrom = if (conn.responseCode == 206) from else 0L
                    emit(Progress(s.id, State.RUNNING, startFrom, s.sizeBytes, 0,
                        if (startFrom > 0) "从 ${mb(startFrom)} 处续传…" else "连接成功，下载中…"))
                    val written = streamTo(part, conn, s, startFrom)
                    if (cancelReq.get()) break
                    if (written != s.sizeBytes) { part.delete(); error("大小不符 $written/${s.sizeBytes}（已清，重下）") }
                    emit(Progress(s.id, State.VERIFYING, s.sizeBytes, s.sizeBytes, 0, "校验 sha256 中…"))
                    val actual = sha256OfFile(part)
                    if (!actual.equals(s.sha256, true)) {
                        part.delete()
                        error("sha256 不匹配（文件已丢弃，重新下载）")
                    }
                    val dst = modelFile(app, s)
                    runCatching { dst.delete() }
                    if (!part.renameTo(dst)) error("改名失败")
                    app.getSharedPreferences("tcy", Context.MODE_PRIVATE).edit()
                        .putString("model_ok_" + s.id, s.sha256.lowercase()).apply()
                    Log.i(TAG, "模型就绪 ${s.id} ${dst.length()}B")
                    LogBuf.log("模型就绪 ${s.id}")
                    emit(Progress(s.id, State.READY, s.sizeBytes, s.sizeBytes, 0, "✔ 下载并校验完成"))
                    return
                } catch (t: Throwable) {
                    if (cancelReq.get()) break
                    lastErr = t.message ?: t.javaClass.simpleName
                    LogBuf.log("下载异常(第${attempt}次) ${s.id}: $lastErr")
                    if (attempt < MAX_ATTEMPTS) {
                        emit(Progress(s.id, State.RUNNING, part.length(), s.sizeBytes, 0,
                            "$lastErr → 自动重试（$attempt/$MAX_ATTEMPTS）"))
                        Thread.sleep(longArrayOf(2_000, 4_000, 8_000, 16_000, 30_000)[(attempt - 1).coerceAtMost(4)])
                    }
                } finally {
                    runCatching { conn?.disconnect() }
                }
            }
            if (cancelReq.get()) {
                emit(Progress(s.id, State.IDLE, part.length(), s.sizeBytes, 0, "已暂停（进度保留，可续传）"))
            } else {
                LogBuf.log("最终失败 ${s.id}: $lastErr")
                emit(Progress(s.id, State.FAILED, part.length(), s.sizeBytes, 0, "✘ $lastErr（再点下载即续传）"))
            }
        } finally {
            activeId = null
        }
    }

    private fun streamTo(part: File, conn: HttpURLConnection, s: ModelSpec, startFrom: Long): Long {
        FileOutputStream(part, startFrom > 0).use { fo ->
            val input = conn.inputStream
            val buf = ByteArray(128 * 1024)
            var done = startFrom
            var lastReport = System.currentTimeMillis()
            var lastBytes = done
            var speed = 0L
            while (true) {
                if (cancelReq.get()) { fo.flush(); return done }
                val n = input.read(buf)
                if (n < 0) break
                fo.write(buf, 0, n); done += n
                val now = System.currentTimeMillis()
                if (now - lastReport >= 300) {
                    val dt = now - lastReport
                    if (dt > 0) speed = (done - lastBytes) * 1000 / dt
                    lastReport = now; lastBytes = done
                    emit(Progress(s.id, State.RUNNING, done, s.sizeBytes, speed, ""))
                }
            }
            runCatching { input.close() }
            return done
        }
    }

    private fun sha256OfFile(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun mb(b: Long) = String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0)

    private fun emit(p: Progress) {
        val l = listener ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) l(p) else mainH.post { l(p) }
    }
}
