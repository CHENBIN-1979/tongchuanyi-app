package id.co.tongchuanyi

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * TcySmoke — debug-only 引擎冒烟（flag 文件触发，release 永不跑；WA LocalSmoke/
 * ModelSmoke 同纪律）。/data/local/tmp/tcy-smoke 存在时后台执行：
 *   S-A MtEngine.load(hyq4) + 固定 prompt 贪婪一句 → 含汉字=PASS（双 ggml 共存首验）
 *   S-B WhisperEngine.initVad + jfk 静音样本喂窗 → probs 非零长度
 *   S-C WhisperEngine.initAsr(small-q8) + jfk.wav（若 pushed）→ 转写含 "ask not"
 *   S-D MT 流式回调：piece 拼接 == 整段返回（UTF-8 续接协议验证，S3 系列的运行时版）
 * 关键行全走 logcat tag tongchuanyi，SMOKE-TCY PASS/FAIL 收尾。
 */
object TcySmoke {
    private const val FLAG = "/data/local/tmp/tcy-smoke"
    private const val TAG = "tongchuanyi"

    fun maybeRun(context: Context) {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable || !File(FLAG).exists()) return
        Executors.newSingleThreadExecutor().execute {
            val app = context.applicationContext
            var pass = true
            try {
                val hy = ModelManager.spec("idxq4")!!   // v0.5.2：MT 换 Index-Translate-2B
                val ws = ModelManager.WSP_SMALL   // v0.5.5.13：wspsmall 已从 spec() 下架，直接引 val
                val sv = ModelManager.spec("silero")!!
                if (!(ModelManager.isReady(app, hy) && ModelManager.isReady(app, ws) &&
                        ModelManager.isReady(app, sv))) {
                    Log.i(TAG, "SMOKE-TCY FAIL models-not-ready"); return@execute
                }

                // S-A MT 整段
                val t0 = System.currentTimeMillis()
                if (!MtEngine.load(app, ModelManager.modelFile(app, hy).path)) {
                    Log.i(TAG, "SMOKE-TCY FAIL mt-load"); return@execute
                }
                Log.i(TAG, "SMOKE mt-load ms=${System.currentTimeMillis() - t0}")
                val prompt = LocalPrompt.withDict(
                    "Apakah perbaikan mesin A009 sudah selesai?", "zh-CN", emptyList())
                val whole = MtEngine.translatePrompt(prompt)
                val gateCjk = LangGate.cjkCount(whole)
                Log.i(TAG, "SMOKE-A mt=[$whole] cjk=$gateCjk")
                pass = pass && gateCjk >= 1 && !LocalPrompt.parrotExamples(whole) &&
                    InstructionEcho.hit(whole) == null

                // S-D 流式协议：piece 拼接 == 整段（同 prompt 贪婪确定性重跑）
                val sb = StringBuilder()
                MtEngine.setPieceListener { piece, _ -> sb.append(piece) }
                val again = MtEngine.translatePrompt(prompt)
                MtEngine.setPieceListener(null)
                val streamEq = sb.toString() == again
                Log.i(TAG, "SMOKE-D stream_eq=$streamEq streamed=[${sb}] whole2=[${again}]")
                pass = pass && streamEq

                // S-B VAD：静音 3 窗概率应存在且 ≈0
                val vad = WhisperEngine.initVad(app, ModelManager.modelFile(app, sv).path)
                if (vad == null) { Log.i(TAG, "SMOKE-TCY FAIL vad-load"); pass = false }
                else {
                    val probs = vad.feed(FloatArray(vad.windowSize * 3))
                    Log.i(TAG, "SMOKE-B vad probs=${probs.size} max=${if (probs.isEmpty()) -1 else probs.max()}")
                    pass = pass && probs.isNotEmpty() && (probs.max() < 0.5f)
                    vad.free()
                }

                // S-C ASR（jfk.wav → 16k float32 raw，由脚本 sox 预转换 push；缺文件=跳过）
                val raw = File(app.filesDir, "smoke-jfk-f32.raw")
                if (!WhisperEngine.initAsr(app, ModelManager.modelFile(app, ws).path)) {
                    Log.i(TAG, "SMOKE-TCY FAIL asr-load"); pass = false
                } else if (raw.isFile) {
                    val t1 = System.currentTimeMillis()
                    val pcm = ByteArray(raw.length().toInt()).let {
                        raw.inputStream().use { ins -> ins.read(it) }; it
                    }
                    val f = FloatArray(pcm.size / 4) { i ->
                        java.nio.ByteBuffer.wrap(pcm, i * 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).float
                    }
                    val txt = WhisperEngine.transcribe(f, "en")
                    val ms = System.currentTimeMillis() - t1
                    Log.i(TAG, "SMOKE-C asr=[$txt] ms=$ms rtf=" +
                        "%.2f".format(ms.toFloat() / (f.size / 16000.0 * 1000)))
                    pass = pass && txt.lowercase().contains("ask not")

                    // S-E v0.2.7 分桶窗 A/B：jfk 前 5s 切片（1.3s pad 前无，纯 5s 段 →
                    // 250帧 → 400 桶）vs 整窗。断言：①逐字相等（截尾/幻觉防线）
                    // ②桶窗更快（≥15% 才算收益成立）。失败=SMOKE-TCY FAIL，不发版。
                    val n5 = 5 * 16000
                    if (f.size >= n5) {
                        val seg = f.copyOfRange(0, n5)
                        val bkt = AsrBucket.pick(seg.size, WhisperEngine.windowFrames)
                        // 预热各一轮（首跑含 ggml 建图，直接 A/B 会偏袒先跑的形状）
                        val fullW = WhisperEngine.transcribe(seg, "en", 0, 0)
                        val buckW = WhisperEngine.transcribe(seg, "en", 0, bkt)
                        val tb0 = System.currentTimeMillis()
                        val fullTxt = WhisperEngine.transcribe(seg, "en", 0, 0)
                        val msFull = System.currentTimeMillis() - tb0
                        val tb1 = System.currentTimeMillis()
                        val buckTxt = WhisperEngine.transcribe(seg, "en", 0, bkt)
                        val msBuck = System.currentTimeMillis() - tb1
                        val eq = fullTxt.trim() == buckTxt.trim()
                        val eqWarm = fullW.trim() == buckW.trim()
                        // 忠实度门槛=词内容相等（防截字/幻觉）；标点差异放行——
                        // 模拟器实测 full vs bucket 唯一差一个逗号（"And so, my" vs
                        // "And so my"），whisper greedy 解码对逗号本就不稳定，整窗重跑
                        // 同一段也会抖，把它当发版闸门会误杀。
                        val norm = { s: String -> s.lowercase().filter { it.isLetterOrDigit() || it.code > 0x2E7F } }
                        val wordEq = norm(fullW) == norm(buckW) && norm(fullTxt) == norm(buckTxt)
                        val faster = msFull == 0L || msBuck <= msFull * 0.85
                        Log.i(TAG, "SMOKE-E bucket=$bkt full_ms=$msFull buck_ms=$msBuck wordEq=$wordEq faster=$faster full=[$fullTxt] buck=[$buckTxt]")
                        pass = pass && wordEq && faster
                    } else Log.i(TAG, "SMOKE-E skipped (jfk<5s)")
                } else Log.i(TAG, "SMOKE-C skipped (no raw)")

                // S-F v0.4.0 Paraformer：中文 raw（smoke-pf-f32.raw，脚本 sox 预转换 push）
                // → 转写含预期子串 + 叠字 A/B：rep6 raw（真×6 音节）→ 引擎出文 ≤8 字
                // （whisper base 同音频出 8 且膨胀；NAR 应=6±1）。缺文件=跳过不算失败。
                val pfRaw = File(app.filesDir, "smoke-pf-f32.raw")
                val pfRep = File(app.filesDir, "smoke-pf-rep6-f32.raw")
                val pf = ModelManager.spec("pfmodel")!!
                val pft = ModelManager.spec("pftokens")!!
                if (!ModelManager.isReady(app, pf) || !ModelManager.isReady(app, pft)) {
                    Log.i(TAG, "SMOKE-F skipped (pf models not injected)")
                } else if (!ParaformerEngine.init(app, ModelManager.modelFile(app, pf).path,
                        ModelManager.modelFile(app, pft).path)) {
                    Log.i(TAG, "SMOKE-TCY FAIL paraformer-load"); pass = false
                } else {
                    fun readRaw(f: File): FloatArray {
                        val pcm = ByteArray(f.length().toInt()).let {
                            f.inputStream().use { ins -> ins.read(it) }; it
                        }
                        return FloatArray(pcm.size / 4) { i ->
                            java.nio.ByteBuffer.wrap(pcm, i * 4, 4)
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN).float
                        }
                    }
                    if (pfRaw.isFile) {
                        val f = readRaw(pfRaw)
                        val txt = ParaformerEngine.transcribe(f, "发动机 维修")
                        Log.i(TAG, "SMOKE-F pf=[$txt]")
                        pass = pass && (txt.contains("介绍") || txt.contains("说"))   // 官方 0.wav 参考含"我想说的是"
                    } else Log.i(TAG, "SMOKE-F pf raw skipped (no file)")
                    if (pfRep.isFile) {
                        val f = readRaw(pfRep)
                        val txt = ParaformerEngine.transcribe(f, null)
                        val cjk = txt.count { it.code > 0x2E7F }
                        Log.i(TAG, "SMOKE-F rep6 pf=[$txt] cjk=$cjk")
                        // 叠字防线：6 个真实音节，NAR 出文必须 ≤8 字（whisper base=8 膨胀、
                        // ×30 场景出幻觉；NAR 若也 >8 = 引擎接入有问题）
                        pass = pass && cjk in 1..8
                    } else Log.i(TAG, "SMOKE-F rep6 skipped (no file)")
                    ParaformerEngine.free()
                }

                // S-G v0.5.0 两段式：流式 zipformer（transducer）——同一段中文 raw 分
                // 0.1s 块喂入，partial 必须逐步增长且终态含预期子串；reset 后新流
                // partial 必须清零（跨段不串）。缺模型/raw=跳过不算失败。
                val stSpecs = listOf(ModelManager.ST_ENC, ModelManager.ST_DEC,
                    ModelManager.ST_JOINER, ModelManager.ST_TOKENS)
                if (!stSpecs.all { ModelManager.isReady(app, it) }) {
                    Log.i(TAG, "SMOKE-G skipped (stream models not injected)")
                } else if (!StreamAsrEngine.init(app,
                        ModelManager.modelFile(app, ModelManager.ST_ENC).path,
                        ModelManager.modelFile(app, ModelManager.ST_DEC).path,
                        ModelManager.modelFile(app, ModelManager.ST_JOINER).path,
                        ModelManager.modelFile(app, ModelManager.ST_TOKENS).path,
                        "发动机 维修")) {
                    Log.i(TAG, "SMOKE-TCY FAIL stream-load"); pass = false
                } else if (!pfRaw.isFile) {
                    Log.i(TAG, "SMOKE-G stream raw skipped (no file)")
                    StreamAsrEngine.free()
                } else {
                    fun readRawG(f: java.io.File): FloatArray {
                        val pcm = ByteArray(f.length().toInt()).let {
                            f.inputStream().use { ins -> ins.read(it) }; it
                        }
                        return FloatArray(pcm.size / 4) { i ->
                            java.nio.ByteBuffer.wrap(pcm, i * 4, 4)
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN).float
                        }
                    }
                    val st = StreamAsrEngine.openStream()
                    if (st == null) { Log.i(TAG, "SMOKE-TCY FAIL stream-open"); pass = false }
                    else {
                        val f = readRawG(pfRaw)
                        var last = ""; var grew = 0; val t0 = System.currentTimeMillis()
                        var i = 0
                        while (i < f.size) {
                            val part = StreamAsrEngine.feed(st,
                                f.copyOfRange(i, minOf(i + 1600, f.size)))
                            i += 1600
                            if (part.length > last.length) grew++
                            last = part
                        }
                        val ms = System.currentTimeMillis() - t0
                        Log.i(TAG, "SMOKE-G stream final=[$last] grows=$grew ms=$ms audio_ms=${f.size / 16}")
                        pass = pass && (last.contains("介绍") || last.contains("说")) && grew >= 2
                        // reset 纪律：新流 partial 必须空
                        val ok = StreamAsrEngine.reset(st)
                        val after = if (ok) StreamAsrEngine.feed(st, FloatArray(0)) else "?"
                        Log.i(TAG, "SMOKE-G reset ok=$ok after=[$after]")
                        pass = pass && ok && after.isEmpty()
                    }
                    StreamAsrEngine.free()
                }

                // S-H v0.5.5.16：ZipIdEngine（印尼语流式）——transcribe 整段重喂
                // 必须出印尼文（t000 音频，期望含 "virtual"），且 openStream/feed
                // 草稿链路可用、reset 后清零。缺模型/raw=跳过不算失败。
                val zidSpecs = listOf(ModelManager.ZID_ENC, ModelManager.ZID_DEC,
                    ModelManager.ZID_JOINER, ModelManager.ZID_TOKENS)
                if (!zidSpecs.all { ModelManager.isReady(app, it) }) {
                    Log.i(TAG, "SMOKE-H skipped (zid models not injected)")
                } else if (!ZipIdEngine.init(app,
                        ModelManager.modelFile(app, ModelManager.ZID_ENC).path,
                        ModelManager.modelFile(app, ModelManager.ZID_DEC).path,
                        ModelManager.modelFile(app, ModelManager.ZID_JOINER).path,
                        ModelManager.modelFile(app, ModelManager.ZID_TOKENS).path, null)) {
                    Log.i(TAG, "SMOKE-TCY FAIL zipid-load"); pass = false
                } else {
                    val zraw = File(app.filesDir, "smoke-zid-f32.raw")
                    if (zraw.isFile) {
                        val f = run {
                            val pcm = ByteArray(zraw.length().toInt()).let {
                                zraw.inputStream().use { ins -> ins.read(it) }; it
                            }
                            FloatArray(pcm.size / 4) { i ->
                                java.nio.ByteBuffer.wrap(pcm, i * 4, 4)
                                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).float
                            }
                        }
                        val t1 = System.currentTimeMillis()
                        val fin = ZipIdEngine.transcribe(f).lowercase()
                        val ms = System.currentTimeMillis() - t1
                        Log.i(TAG, "SMOKE-H final=[$fin] ms=$ms audio_ms=${f.size / 16}")
                        pass = pass && fin.contains("virtual")
                        // 草稿链路 smoke：feed 增长 + reset 清零
                        val zs = ZipIdEngine.openStream()
                        if (zs == null) { Log.i(TAG, "SMOKE-TCY FAIL zipid-open"); pass = false }
                        else {
                            var last = ""; var grew = 0; var i = 0
                            while (i < f.size) {
                                val part = ZipIdEngine.feed(zs, f.copyOfRange(i, minOf(i + 1600, f.size)))
                                i += 1600
                                if (part.length > last.length) grew++
                                last = part
                            }
                            Log.i(TAG, "SMOKE-H draft final=[$last] grows=$grew")
                            pass = pass && grew >= 2
                            val rok = ZipIdEngine.reset(zs)
                            val after = if (rok) ZipIdEngine.feed(zs, FloatArray(0)) else "?"
                            pass = pass && rok && after.isEmpty()
                        }
                    } else Log.i(TAG, "SMOKE-H skipped (no zid raw)")
                    ZipIdEngine.free()
                }

                Log.i(TAG, if (pass) "SMOKE-TCY PASS" else "SMOKE-TCY FAIL")
            } catch (t: Throwable) {
                Log.i(TAG, "SMOKE-TCY crash: $t")
                Log.i(TAG, "SMOKE-TCY FAIL")
            }
        }
    }
}

/**
 * MtEngine — Hy-MT2-1.8B 本地翻译引擎（移植 wa-translate LocalEngine v0.4.x，
 * native 层=本项目 local_engine.cpp：+流式回调 + JNI_OnLoad 捕获 JavaVM）。
 *
 * 与 WA 版行为差异（同传专用，其余零改动=已验证资产）：
 *   - init 时注册流式回调：decode 每出一个 piece → onStreamNative → 转发 listener
 *     （Kotlin 攒 UTF-8 断字节 → 解码续接 → 主线程草稿上屏）。
 *   - 不做闲置卸载：同传会话模型常驻（内存 1.05GiB，12GB 机器；会话结束由 Service 显式 unload）。
 */
object MtEngine {

    private const val TAG = "tongchuanyi"
    const val CTX_SIZE   = 2048
    const val MAX_TOKENS = 256

    @Volatile private var backendsOk = false
    @Volatile private var loaded      = false
    @Volatile private var libsOk      = false
    private val lock = Semaphore(1)          // 串行化推理（native 层另有 mutex，双保险）

    private external fun nativeInit(libDir: String): Boolean
    private external fun nativeLoad(modelPath: String, ctxSize: Int, nThreads: Int): Boolean
    private external fun nativeTranslate(prompt: String, maxTokens: Int, temp: Float,
                                         topK: Int, topP: Float, repPen: Float,
                                         seed: Long): ByteArray
    private external fun nativeUnload()
    private external fun nativeIsLoaded(): Boolean
    // v0.5.5.18 插桩：[prefillMs, decodeMs, genTokens, kvSkip, promptTokens]
    private external fun nativeLastStats(): LongArray
    // 必须传 Class<MtEngine> 对象——不能是 JNI 隐式 jclass 局部引用（跨帧使用=CheckJNI abort）
    private external fun nativeSetStreamCallback(cls: Class<MtEngine>)

    // ---- 流式回调（native 线程进入；UTF-8 可能断在多字节中间，pending 续接） ----
    fun interface PieceListener { fun onPiece(text: String, last: Boolean) }
    @Volatile private var listener: PieceListener? = null
    private var pending = ByteArray(0)

    @JvmStatic
    fun onStreamNative(piece: ByteArray, last: Boolean) {
        val l = listener ?: return
        val merged = if (pending.isEmpty()) piece else pending + piece
        val safe = utf8CompletePrefix(merged)
        if (safe > 0) l.onPiece(String(merged, 0, safe, Charsets.UTF_8), false)
        pending = if (safe < merged.size) merged.copyOfRange(safe, merged.size) else ByteArray(0)
        if (last) {
            if (pending.isNotEmpty()) {   // 收尾：EOS 恰好截断多字节的极端情况，残字节强制输出
                l.onPiece(String(pending, Charsets.UTF_8), true)
                pending = ByteArray(0)
            } else l.onPiece("", true)
        }
    }

    /** 尾部最多回看 4 字节：0x80-0xBF=续字节；按前导字节需求长度判完整，不足则切在前导字节前。 */
    private fun utf8CompletePrefix(b: ByteArray): Int {
        var i = b.size
        var back = 0
        while (i > 0 && back < 4) {
            val c = b[i - 1].toInt() and 0xFF
            if (c and 0xC0 == 0x80) { i--; back++; continue }
            val need = when {
                c and 0x80 == 0 -> 1
                c and 0xE0 == 0xC0 -> 2
                c and 0xF0 == 0xE0 -> 3
                c and 0xF8 == 0xF0 -> 4
                else -> 1
            }
            return if (back + 1 >= need) b.size else i - 1
        }
        return b.size
    }

    fun setPieceListener(l: PieceListener?) {
        listener = l
        pending = ByteArray(0)
    }

    private fun loadAllLibs(context: Context): Boolean {
        if (libsOk) return true
        try {
            System.loadLibrary("local_engine")
            libsOk = true; return true
        } catch (_: UnsatisfiedLinkError) {
            Log.i(TAG, "MtEngine loadLibrary 失败，走绝对路径加载")
        }
        val dir = context.applicationInfo.nativeLibraryDir
        return try {
            System.load("$dir/libomp.so")
            System.load("$dir/libggml-base.so")
            System.load("$dir/libggml.so")
            System.load("$dir/libllama.so")
            System.load("$dir/liblocal_engine.so")
            libsOk = true
            Log.i(TAG, "MtEngine 绝对路径加载 OK")
            true
        } catch (t: Throwable) {
            Log.i(TAG, "MtEngine native 加载失败: $t")
            false
        }
    }

    @Synchronized
    fun init(context: Context): Boolean {
        if (backendsOk) return true
        if (!loadAllLibs(context)) return false
        backendsOk = nativeInit(context.applicationInfo.nativeLibraryDir)
        if (backendsOk) nativeSetStreamCallback(MtEngine::class.java)
        Log.i(TAG, "MtEngine.init backends=$backendsOk")
        return backendsOk
    }

    @Synchronized
    fun load(context: Context, modelPath: String): Boolean {
        if (loaded && !nativeIsLoaded()) loaded = false   // native 侧被释放，标志失效
        if (!init(context)) return false
        // v0.5.5.17：不再因 loaded 早退——native load 已幂等（同参数微秒级返回，
        // 线程数变化则 ctx 原地重建）。旧版早退会让「设置页改 MT 线程→重启会话」
        // 不生效（模型跨会话保持装载，load 直接 return true，ctx 永远是旧线程数）。
        val spThreads = context.getSharedPreferences("tcy", Context.MODE_PRIVATE)
            // v0.2.3：默认 4（真机 POCO F5 实测 4 核最快——但对手是 whisper，CPU 被占满）
            // v0.5.5.17：默认 8 + 全簇 mask A/B——zip-id 时代 ASR 每段仅占 0.5s
            // （duty≈6%），大核几乎 MT 独占；"4 核最佳"旧结论前提已变，重新验证。
            // native 已支持线程数变化时 ctx 原地重建（模型留驻）。
            .getInt("mtThreads", 8)
        val threads = if (spThreads in 2..16) spThreads
            else Runtime.getRuntime().availableProcessors().coerceAtMost(6).coerceAtLeast(2)
        loaded = nativeLoad(modelPath, CTX_SIZE, threads)
        Log.i(TAG, "MtEngine.load=$loaded path=${File(modelPath).name} threads=$threads")
        return loaded
    }

    fun isLoaded(): Boolean = loaded && nativeIsLoaded()

    @Synchronized
    fun unload() {
        if (!loaded) return
        if (lock.tryAcquire()) {
            try { nativeUnload(); loaded = false } finally { lock.release() }
        } else {
            Log.i(TAG, "MtEngine.unload 跳过（推理进行中）")
        }
    }

    /** v0.3.7 A4 官方采样默认值（腾讯 Hy-MT README 推荐；WA 四轮电池以此跑通） */
    const val OFFICIAL_TEMP = 0.7f
    const val OFFICIAL_TOP_K = 20
    const val OFFICIAL_TOP_P = 0.6f
    const val OFFICIAL_REP_PEN = 1.05f

    // v0.2.6：加 per-call piece 参数——旧会话 cleanup 不再需要 setPieceListener(null)
    // 全局清理（那会误杀新会话的流式回调）。MT 由 lock 串行化，同一时刻仅一个调用。
    // v0.5.5.18 插桩：translatePrompt 返回时缓存的 native 拆分（锁内读，无撕裂）。
    @Volatile var lastStats: LongArray = longArrayOf(-1, -1, -1, -1, -1)
        private set

    fun translatePrompt(prompt: String, temp: Float = 0f, seed: Long = 0L,
                        topK: Int = OFFICIAL_TOP_K, topP: Float = OFFICIAL_TOP_P,
                        repPen: Float = OFFICIAL_REP_PEN,
                        maxTokens: Int = MAX_TOKENS,
                        piece: PieceListener? = null): String {
        if (!loaded) return ""
        lock.acquire()
        val prev = listener
        return try {
            if (piece != null) { listener = piece; pending = ByteArray(0) }
            val t0 = System.currentTimeMillis()
            val bytes = nativeTranslate(prompt, maxTokens, temp, topK, topP, repPen, seed)
            lastStats = runCatching { nativeLastStats() }
                .getOrDefault(longArrayOf(-1, -1, -1, -1, -1))   // v0.5.5.18 插桩
            val out = if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
            Log.i(TAG, "measure: mt chars=${out.length} ms=${System.currentTimeMillis() - t0}")
            out
        } finally {
            if (piece != null) listener = prev
            lock.release()
        }
    }
}

/**
 * WhisperEngine — ASR + VAD 封装（native=whisper_simul）。
 * vad 与 asr 各自独立句柄：VAD 单线程流式跑在采集线程；ASR 4 线程跑在段消费线程。
 * 全部 JNI 调用串行由调用方保证（SimulService 单消费队列 + VAD 只在采集线程）。
 */
object WhisperEngine {

    private const val TAG = "tongchuanyi"

    @Volatile private var libsOk = false
    private external fun nativeSetLogBridge()
    private external fun nativeVadInit(modelPath: String, threads: Int): Long
    private external fun nativeVadWindowSize(vctx: Long): Int
    private external fun nativeVadFeed(vctx: Long, pcm: FloatArray): FloatArray
    private external fun nativeVadReset(vctx: Long)
    private external fun nativeVadFree(vctx: Long)
    private external fun nativeAsrInit(modelPath: String, threads: Int): Long
    private external fun nativeAsrRun(wctx: Long, pcm: FloatArray, lang: String, threads: Int, audioCtx: Int, tokenCap: Int, initialPrompt: String?): ByteArray
    private external fun nativeAsrLastStats(): LongArray
    private external fun nativeAsrFree(wctx: Long)
    private external fun nativeAsrWindowFrames(wctx: Long): Int
    private external fun nativePinCallingThread(mask: Long): Boolean

    private fun loadLibs(context: Context): Boolean {
        if (libsOk) return true
        try {
            System.loadLibrary("whisper_simul")
            libsOk = true; return true
        } catch (_: UnsatisfiedLinkError) {
            Log.i(TAG, "Whisper loadLibrary 失败，走绝对路径")
        }
        val dir = context.applicationInfo.nativeLibraryDir
        return try {
            System.load("$dir/libwhisper_simul.so")
            libsOk = true; true
        } catch (t: Throwable) {
            Log.i(TAG, "Whisper native 加载失败: $t"); false
        }
    }

    class Vad(private val vctx: Long) {
        val windowSize: Int
        // v0.2.6：幂等 free——cleanup 线程与 onDestroy 可能对同一实例双调 free，
        // 原生层 whisper_vad_free 双释放=堆损坏闪退。CAS 只放行第一次。
        private val freed = java.util.concurrent.atomic.AtomicBoolean(false)
        init { windowSize = nativeVadWindowSize(vctx).coerceAtLeast(1) }
        fun feed(pcm: FloatArray): FloatArray = nativeVadFeed(vctx, pcm)
        fun reset() = nativeVadReset(vctx)
        fun free() { if (freed.compareAndSet(false, true)) nativeVadFree(vctx) }
    }

    fun initVad(context: Context, modelPath: String): Vad? {
        if (!loadLibs(context)) return null
        nativeSetLogBridge()
        val h = nativeVadInit(modelPath, 1)
        if (h == 0L) { Log.i(TAG, "Vad init FAILED"); return null }
        return Vad(h)
    }

    @Volatile private var asrCtx = 0L
    /** v0.5.5.11 B：最近一次 transcribe 的 [enc_ms, dec_ms, samp_ms, early_stops]。
     *  ThreadLocal——2 个 ASR worker 并发时各读各的（asrLock 内写、出锁后读，
     *  普通字段会被另一 worker 覆盖）。非 transcribe 线程读=null。 */
    private val statsTl = ThreadLocal<LongArray>()
    fun lastStats(): LongArray? = statsTl.get()
    /** v0.2.7：模型窗帧数（initAsr 读出；0=未知→整窗兜底）。同 worker 串行/lock 内只读。 */
    @Volatile var windowFrames = 0
        private set
    // v0.2.2：freeAsr 与 nativeAsrRun 互斥——避免推理中释放触发 SIGSEGV。
    // transcribe() 仍持 lock（acquire，阻塞等到拿到），freeAsr 只 tryAcquire 不阻塞。
    private val asrLock = Semaphore(1)

    @Synchronized
    fun initAsr(context: Context, modelPath: String): Boolean {
        if (asrCtx != 0L) return true
        if (!loadLibs(context)) return false
        nativeSetLogBridge()
        val sp = context.getSharedPreferences("tcy", Context.MODE_PRIVATE)
        val threads = sp.getInt("asrThreads", 0).let { if (it in 2..8) it else 4 }
        asrCtx = nativeAsrInit(modelPath, threads)
        windowFrames = if (asrCtx != 0L) nativeAsrWindowFrames(asrCtx) else 0
        Log.i(TAG, "Asr init=${asrCtx != 0L} threads=$threads windowFrames=$windowFrames")
        return asrCtx != 0L
    }

    /** 定段转写。lang="id"|"zh"|"auto"。返回文本（""=失败/空段）。
     *  v0.2.7：内部按 AsrBucket 分桶窗选 audio_ctx（windowFrames 由 initAsr 从模型读出；
     *  =0 时走整窗兜底，行为同 v0.2.6）。
     *  v0.2.9：tokenCap=AsrRepeat.tokenCap(frames)，frames 取实际音频帧——复读环引擎侧
     *  硬截断（自适应上限，正常语音撞不到）。
     *  v0.3.0：initialPrompt 段间上下文——VAD 切碎句子时把上一段尾部 20 字喂给下一段
     *  作 decode 条件，治同音错字（"排钱/赔钱/网袋/望外"类）。null/空=无（whisper 默认）。 */
    fun transcribe(pcm: FloatArray, lang: String, threads: Int, forceCtx: Int = -1,
                   initialPrompt: String? = null): String {
        if (asrCtx == 0L) return ""
        // v0.2.2：用 asrLock 包裹 native 调用，让 freeAsr 的 tryAcquire 真能抢到锁。
        // forceCtx（仅 smoke A/B 用）：-1=自动分桶；0=整窗；>0=指定桶。
        val ctxFrames = when {
            forceCtx >= 0 -> forceCtx
            windowFrames > 0 -> AsrBucket.pick(pcm.size, windowFrames)
            else -> 0
        }
        // tokenCap 按实际音频帧（非桶帧）算：环拦在音频物理上限之内
        val tokenCap = AsrRepeat.tokenCap(AsrBucket.framesOf(pcm.size))
        asrLock.acquire()
        return try {
            val bytes = nativeAsrRun(asrCtx, pcm, lang, threads, ctxFrames, tokenCap, initialPrompt)
            // v0.5.5.11 B：同锁内取回本段 enc/dec/samp/early-stop（供 measure 导出行）。
            statsTl.set(runCatching { nativeAsrLastStats() }.getOrNull())
            if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
        } finally { asrLock.release() }
    }

    /** 旧签名保留（compile_core 测时用）——直接给 threads=0 让 native 兜底到 4 核 */
    fun transcribe(pcm: FloatArray, lang: String): String = transcribe(pcm, lang, 0)

    @Synchronized
    fun freeAsr() {
        if (asrCtx == 0L) return
        // v0.2.2：与 MT unload 同款 tryAcquire。worker 推理中点停止→onDestroy 撞
        // nativeAsrFree→use-after-free 是 v0.2.1 真机闪退的根因。抢不到就跳过，模型留驻
        // 264MB（12GB 机器无压力），下次会话 0 冷启动——比"必然闪退"好得多。
        if (asrLock.tryAcquire(200, TimeUnit.MILLISECONDS)) {
            try { nativeAsrFree(asrCtx); asrCtx = 0L }
            finally { asrLock.release() }
        } else {
            Log.i(TAG, "Asr free 跳过（推理进行中，模型留驻）")
        }
    }

    fun asrReady(): Boolean = asrCtx != 0L

    /** v0.5.5 核簇绑定：把**当前调用线程**绑到 mask。llama/ggml/whisper 的推理
     *  工作线程在 init 时的调用线程内派生并继承其亲和性——所以绑定时机=引擎 init
     *  之前（boot 线程）+ worker 线程自身开头各绑一次。mask=0 → 不绑直接成功。
     *  ⚠ v0.5.5.1 真机闪退修复：boot 线程在 initVad（唯一 loadLibs 处）之前先调
     *  pin → native 未加载 → UnsatisfiedLinkError 杀线程 → 会话起不来。这里先
     *  loadLibs 再调 JNI，且整段 runCatching——绑核失败最多退回不绑，绝不允许杀会话。 */
    fun pinCallingThread(context: Context, mask: Long): Boolean =
        mask == 0L || runCatching {
            loadLibs(context) && nativePinCallingThread(mask)
        }.getOrDefault(false)
}

/**
 * ParaformerEngine — v0.4.0 中文 ASR（sherpa-onnx + Paraformer-zh-small int8，NAR）。
 *
 * 动机（PC A/B 实证 2026-10-15）：whisper 自回归 decoder 对重复音节必然膨胀/幻觉
 * （真×6→"上"×8，真×30→"(拍攝)"；真机"去"×22 同源）。Paraformer 非自回归一次性
 * 对齐，结构上无复读环；中文特化更准（方言样本 whisper base 全崩它全对）、简体直出、
 * int8 79MB < whisper base q8 81MB、PC 实测 ~20× 快。
 * 限制：只认中文/英文 → 仅 srcLang=="zh"（zh2id 方向）可启用；id 源仍走 whisper。
 * 锁纪律与 WhisperEngine 同款：transcribe acquire / free tryAcquire 抢不到=模型留驻。
 */
object ParaformerEngine {

    private const val TAG = "tongchuanyi"

    @Volatile private var libsOk = false
    private external fun nativeInit(modelPath: String, tokensPath: String, threads: Int): Long
    private external fun nativeRun(rec: Long, pcm: FloatArray, hotwords: String?): ByteArray
    private external fun nativeFree(rec: Long)

    @Volatile private var recCtx = 0L
    private val lock = Semaphore(1)

    private fun loadLibs(context: Context): Boolean {
        if (libsOk) return true
        try {
            // onnxruntime 是 c-api 的 NEEDED 依赖，System.loadLibrary 按 DT_NEEDED
            // 自动解析同目录 libonnxruntime.so；失败再走绝对路径兜底（同 WA 纪律）。
            System.loadLibrary("paraformer_simul")
            libsOk = true; return true
        } catch (_: UnsatisfiedLinkError) {
            Log.i(TAG, "Paraformer loadLibrary 失败，走绝对路径")
        }
        val dir = context.applicationInfo.nativeLibraryDir
        return try {
            System.load("$dir/libonnxruntime.so")
            System.load("$dir/libsherpa-onnx-c-api.so")
            System.load("$dir/libparaformer_simul.so")
            libsOk = true; true
        } catch (t: Throwable) {
            Log.i(TAG, "Paraformer native 加载失败: $t"); false
        }
    }

    @Synchronized
    fun init(context: Context, modelPath: String, tokensPath: String): Boolean {
        if (recCtx != 0L) return true
        if (!loadLibs(context)) return false
        val threads = context.getSharedPreferences("tcy", Context.MODE_PRIVATE)
            .getInt("asrThreads", 0).let { if (it in 2..8) it else 4 }
        recCtx = nativeInit(modelPath, tokensPath, threads)
        Log.i(TAG, "Paraformer init=${recCtx != 0L} threads=$threads")
        return recCtx != 0L
    }

    /** 定段转写。hotwords=空格分隔热词（词典中文侧），null/空=无。""=失败/空段。 */
    fun transcribe(pcm: FloatArray, hotwords: String?): String {
        if (recCtx == 0L) return ""
        lock.acquire()
        return try {
            val bytes = nativeRun(recCtx, pcm, hotwords)
            if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
        } finally { lock.release() }
    }

    @Synchronized
    fun free() {
        if (recCtx == 0L) return
        if (lock.tryAcquire(200, TimeUnit.MILLISECONDS)) {
            try { nativeFree(recCtx); recCtx = 0L }
            finally { lock.release() }
        } else {
            Log.i(TAG, "Paraformer free 跳过（推理进行中，模型留驻）")
        }
    }

    fun ready(): Boolean = recCtx != 0L
}

/**
 * SenseVoiceEngine — v0.5.1 中文 ASR 选项（sherpa-onnx + SenseVoiceSmall int8，NAR）。
 *
 * 动机（chenbin 真机反馈 2026-10-16）：普通话不标准 → Paraformer 听错。
 * PC A/B 实证（19 句：干净/川/津/豫 + 压平语调/闷音退化）：SenseVoice 方言与
 * 退化音频更稳（"楼缸"→"楼高"不错），自带标点+ITN 数字规整对 MT 更友好；
 * 代价 239MB、PC +0.24s/段。训练覆盖中英日韩粤+中文方言 → 口音鲁棒性最好。
 * 锁纪律与 ParaformerEngine 同款。hotwords 恒忽略（非 transducer，v0.4.0 实证必崩）。
 */
object SenseVoiceEngine {

    private const val TAG = "tongchuanyi"

    @Volatile private var libsOk = false
    private external fun nativeInit(modelPath: String, tokensPath: String, threads: Int): Long
    private external fun nativeRun(rec: Long, pcm: FloatArray, hotwords: String?): ByteArray
    private external fun nativeFree(rec: Long)

    @Volatile private var recCtx = 0L
    private val lock = Semaphore(1)

    private fun loadLibs(context: Context): Boolean {
        if (libsOk) return true
        try {
            System.loadLibrary("sensevoice_simul")
            libsOk = true; return true
        } catch (_: UnsatisfiedLinkError) {
            Log.i(TAG, "SenseVoice loadLibrary 失败，走绝对路径")
        }
        val dir = context.applicationInfo.nativeLibraryDir
        return try {
            System.load("$dir/libonnxruntime.so")
            System.load("$dir/libsherpa-onnx-c-api.so")
            System.load("$dir/libsensevoice_simul.so")
            libsOk = true; true
        } catch (t: Throwable) {
            Log.i(TAG, "SenseVoice native 加载失败: $t"); false
        }
    }

    @Synchronized
    fun init(context: Context, modelPath: String, tokensPath: String): Boolean {
        if (recCtx != 0L) return true
        if (!loadLibs(context)) return false
        val threads = context.getSharedPreferences("tcy", Context.MODE_PRIVATE)
            .getInt("asrThreads", 0).let { if (it in 2..8) it else 4 }
        recCtx = nativeInit(modelPath, tokensPath, threads)
        Log.i(TAG, "SenseVoice init=${recCtx != 0L} threads=$threads")
        return recCtx != 0L
    }

    /** 定段转写。hotwords 保留签名兼容（native 恒忽略）。""=失败/空段。 */
    fun transcribe(pcm: FloatArray, hotwords: String?): String {
        if (recCtx == 0L) return ""
        lock.acquire()
        return try {
            val bytes = nativeRun(recCtx, pcm, hotwords)
            if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
        } finally { lock.release() }
    }

    @Synchronized
    fun free() {
        if (recCtx == 0L) return
        if (lock.tryAcquire(200, TimeUnit.MILLISECONDS)) {
            try { nativeFree(recCtx); recCtx = 0L }
            finally { lock.release() }
        } else {
            Log.i(TAG, "SenseVoice free 跳过（推理进行中，模型留驻）")
        }
    }

    fun ready(): Boolean = recCtx != 0L
}

/**
 * StreamAsrEngine — 流式 ASR（v0.5.0 方案A 两段式）：streaming zipformer small
 * bilingual zh-en（sherpa-onnx OnlineRecognizer，transducer）。
 *
 * 用法纪律：
 *   - recognizer 常驻（init 一次/会话）；stream 每段一个（create→feed*→reset）。
 *   - feed 只在流式 worker 线程串行调用（OnlineStream 非线程安全）。
 *   - transducer 支持热词：词典中文侧偏置 partial（v0.4.0 Paraformer 禁不掉的能力
 *     在这层复活；sherpa 实证 "Only transducer models support contextual biasing"）。
 *   - 本引擎只产 partial 草稿喂 MT；终稿仍由 VAD 定段 + Paraformer/whisper 出。
 */
object StreamAsrEngine {

    private const val TAG = "tongchuanyi"

    @Volatile private var libsOk = false
    private external fun nativeInit(encoder: String, decoder: String, joiner: String,
                                    tokens: String, threads: Int, hotwords: String?): Long
    private external fun nativeCreateStream(rec: Long): Long
    private external fun nativeFeed(rec: Long, stream: Long, pcm: FloatArray): String
    private external fun nativeReset(rec: Long, stream: Long): Long
    private external fun nativeFreeStream(stream: Long)
    private external fun nativeFree(rec: Long)

    @Volatile private var recCtx = 0L
    private val lock = Semaphore(1)

    private fun loadLibs(context: Context): Boolean {
        if (libsOk) return true
        try {
            System.loadLibrary("stream_asr_simul")
            libsOk = true; return true
        } catch (_: UnsatisfiedLinkError) {
            Log.i(TAG, "StreamAsr loadLibrary 失败，走绝对路径")
        }
        val dir = context.applicationInfo.nativeLibraryDir
        return try {
            System.load("$dir/libonnxruntime.so")
            System.load("$dir/libsherpa-onnx-c-api.so")
            System.load("$dir/libstream_asr_simul.so")
            libsOk = true; true
        } catch (t: Throwable) {
            Log.i(TAG, "StreamAsr native 加载失败: $t"); false
        }
    }

    /** 一段的流式会话句柄（worker 线程独占）。 */
    class Stream internal constructor(internal var handle: Long)

    @Synchronized
    fun init(context: Context, encPath: String, decPath: String, joinerPath: String,
             tokensPath: String, hotwords: String?): Boolean {
        if (recCtx != 0L) return true
        if (!loadLibs(context)) return false
        // 流式解码每 0.1s 一步，2 线程足够（POCO 8 核：MT 4 + 终稿 ASR 4 已占满，
        // 流式给 2 是错峰；真机 measure 再调）。
        val threads = 2
        recCtx = nativeInit(encPath, decPath, joinerPath, tokensPath, threads, hotwords)
        Log.i(TAG, "StreamAsr init=${recCtx != 0L} threads=$threads hw=${hotwords?.length ?: 0}")
        return recCtx != 0L
    }

    fun openStream(): Stream? {
        if (recCtx == 0L) return null
        val h = nativeCreateStream(recCtx)
        return if (h == 0L) null else Stream(h)
    }

    /** 喂 PCM 并返回当前累计 partial 文本（""=还没出字）。worker 线程串行调用。 */
    fun feed(st: Stream, pcm: FloatArray): String {
        if (recCtx == 0L || st.handle == 0L) return ""
        lock.acquire()
        return try { nativeFeed(recCtx, st.handle, pcm) }
        finally { lock.release() }
    }

    /** 段结束：销毁旧 stream 建新的（下一段干净状态）。返回 false=流已死，调用方降级。 */
    fun reset(st: Stream): Boolean {
        if (recCtx == 0L) return false
        lock.acquire()
        return try {
            val h = nativeReset(recCtx, st.handle)
            st.handle = h; h != 0L
        } finally { lock.release() }
    }

    @Synchronized
    fun free() {
        if (recCtx == 0L) return
        if (lock.tryAcquire(200, TimeUnit.MILLISECONDS)) {
            try { nativeFree(recCtx); recCtx = 0L }
            finally { lock.release() }
        } else {
            Log.i(TAG, "StreamAsr free 跳过（解码进行中，模型留驻）")
        }
    }

    fun ready(): Boolean = recCtx != 0L
}

/**
 * ZipIdEngine — v0.5.5.16 印尼语流式 Zipformer2（spacewave/sherpa-onnx-
 * streaming-zipformer2-id，MIT，~71MB 四件套，桌面实测 RTF 0.050、
 * fleurs WER 10.1% ≈ maleo -ac 手机实际挡）。
 *
 * 与 StreamAsrEngine 同一份 native 实现（stream_asr_engine.cpp 里
 * Java_..._ZipIdEngine_* 别名转发），独立句柄 + 独立锁——zh2id 草稿实例
 * 与本实例永不同会话共存（方向决定），但跨方向切会话时两个 object 各自
 * init/free 互不干扰。
 *
 * 用法（v0.5.5.16 定案）：
 *   - 终稿：transcribe(seg) 整段重喂（RNN-T 无 whisper 复读环，重喂安全；
 *     8s 段 ≈ 0.4s@4 线程）。
 *   - 草稿：create→feed*→reset 与 StreamAsrEngine 同款纪律；id2zh 方向
 *     连续流不 reset（跨段 partial 靠终稿到达后 live 行覆盖，同 UI 机制），
 *     worker 线程串行。
 */
object ZipIdEngine {

    private const val TAG = "tongchuanyi"

    @Volatile private var libsOk = false
    private external fun nativeInit(encoder: String, decoder: String, joiner: String,
                                    tokens: String, threads: Int, hotwords: String?): Long
    private external fun nativeCreateStream(rec: Long): Long
    private external fun nativeFeed(rec: Long, stream: Long, pcm: FloatArray): String
    private external fun nativeReset(rec: Long, stream: Long): Long
    private external fun nativeFreeStream(stream: Long)
    private external fun nativeFree(rec: Long)
    private external fun nativeTranscribe(rec: Long, pcm: FloatArray): String

    @Volatile private var recCtx = 0L
    private val lock = Semaphore(1)

    class Stream internal constructor(internal var handle: Long)

    @Synchronized
    fun init(context: Context, encPath: String, decPath: String, joinerPath: String,
             tokensPath: String, hotwords: String?): Boolean {
        if (recCtx != 0L) return true
        if (!libsOk) {
            // 库与 StreamAsrEngine 同一份——可能已被加载过（loadLibrary 重复调用无害）
            try {
                System.loadLibrary("stream_asr_simul")
                libsOk = true
            } catch (_: UnsatisfiedLinkError) {
                val dir = context.applicationInfo.nativeLibraryDir
                try {
                    System.load("$dir/libonnxruntime.so")
                    System.load("$dir/libsherpa-onnx-c-api.so")
                    System.load("$dir/libstream_asr_simul.so")
                    libsOk = true
                } catch (t: Throwable) {
                    Log.i(TAG, "ZipId native 加载失败: $t"); return false
                }
            }
        }
        val threads = 4   // 主链路（终稿重喂在 ASR worker、草稿在 stream worker），
                          // 实测 4 线程 RTF 0.05 富余；2 线程留给 MT 错峰。
        recCtx = nativeInit(encPath, decPath, joinerPath, tokensPath, threads, hotwords)
        Log.i(TAG, "ZipId init=${recCtx != 0L} threads=$threads hw=${hotwords?.length ?: 0}")
        return recCtx != 0L
    }

    /** 终稿：整段一次转写（worker 线程调用，锁内串行）。""=失败/空。 */
    fun transcribe(pcm: FloatArray): String {
        if (recCtx == 0L) return ""
        lock.acquire()
        return try { nativeTranscribe(recCtx, pcm) }
        finally { lock.release() }
    }

    fun openStream(): Stream? {
        if (recCtx == 0L) return null
        val h = nativeCreateStream(recCtx)
        return if (h == 0L) null else Stream(h)
    }

    fun feed(st: Stream, pcm: FloatArray): String {
        if (recCtx == 0L || st.handle == 0L) return ""
        lock.acquire()
        return try { nativeFeed(recCtx, st.handle, pcm) }
        finally { lock.release() }
    }

    fun reset(st: Stream): Boolean {
        if (recCtx == 0L) return false
        lock.acquire()
        return try {
            val h = nativeReset(recCtx, st.handle)
            st.handle = h; h != 0L
        } finally { lock.release() }
    }

    @Synchronized
    fun free() {
        if (recCtx == 0L) return
        if (lock.tryAcquire(200, TimeUnit.MILLISECONDS)) {
            try { nativeFree(recCtx); recCtx = 0L }
            finally { lock.release() }
        } else {
            Log.i(TAG, "ZipId free 跳过（解码进行中，模型留驻）")
        }
    }

    fun ready(): Boolean = recCtx != 0L
}
