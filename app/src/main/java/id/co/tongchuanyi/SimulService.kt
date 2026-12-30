package id.co.tongchuanyi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SimulService — 同传会话流水线（FGS microphone，工艺对齐 wa-translate v0.40 保活纪律）：
 *
 *   AudioRecord 16kHz mono ──512样本窗──► 环形缓冲(16s) + Silero VAD(1线程)
 *        VADSplit 定段（静音0.5s闭合/15s强制闭）
 *        ──段pcm──► 单消费队列 ──► SimulGate ──► Whisper ASR(4线程) ──► 转写
 *        ──► LocalPrompt(few-shot+按需词典) ──► MtEngine 流式草稿 ──► 闸门+采样重试 ──► 定稿
 *
 * 关键纪律（全部来自取证档案）：
 *   - 不用 whisper 滑动窗口流式（#3567 慢5×/延迟无界）——VAD 定段整段提交。
 *   - MT 每段无状态（KV 公共前缀自动复用 few-shot/词典块，native 已实现）。
 *   - 闸门链同 WA：parrot/指令回显/Echo/LangGate/Dict.enforce → 拒→官方采样重试一次。
 *   - 所有耗时操作在专属线程；UI 经 Handler(main)；unload 用 tryAcquire 思路不阻塞。
 */
class SimulService : Service() {

    companion object {
        const val TAG = "tongchuanyi"
        const val CH_ID = "tongchuanyi_fgs"
        const val SAMPLE_RATE = 16000
        const val WIN = 512                       // silero@16k 窗=32ms
        const val RING_SAMPLES = 20 * SAMPLE_RATE // 20s 环形（v0.2.3：15s 最长段+1.3s 段头回填 需 ≥16.3s，留量）
        const val MAX_SEG_SAMPLES = 15 * SAMPLE_RATE
        // v0.2.2：单段 ASR 最长等待（whisper 30s encoder 满跑 ≈ 8s@4 核 small / ≈ 3s@base），
        // 用来给 stopSession 的 worker.join 设上限——超过即判卡死、强杀不再无限等。
        const val MAX_ASR_MS = 12_000L
        // v0.5.0 两段式：live 草稿行专用 segId（终稿到达时 UI 删除该 live 行）。
        const val LIVE_SEG = -1L
        // v0.2.1 会话制生命周期：START=开会话（转前台），STOP=停会话（stopSelf）
        const val ACTION_START = "id.co.tongchuanyi.ACTION_START"
        const val ACTION_STOP = "id.co.tongchuanyi.ACTION_STOP"

        @Volatile var running: SimulService? = null   // Activity 便捷引用（同进程）
    }

    inner class LocalBinder : Binder() { val service get() = this@SimulService }
    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    // ---- UI 回调（Activity 注册） ----
    interface Ui {
        fun onDraft(segId: Long, src: String, draft: String)
        fun onSegment(segId: Long, src: String, trans: String, failed: Boolean)
        fun onEngineState(state: String)
        /** v0.5.6.5 非源语言段被忽略 → 撤掉 live 草稿卡（乱码草稿不留屏）。 */
        fun onLiveClear()
    }
    @Volatile var ui: Ui? = null

    private val mainH = Handler(Looper.getMainLooper())
    private val stopFlag = AtomicBoolean(false)
    // v0.2.6 会话代际：startSession/stopSession 各自 ++。所有 worker 循环持创建时的 gen，
    // 循环条件 `gen == sessionGen` 判活——stopFlag 被下一次 startSession 翻回 false 时，
    // 旧 worker 仍会因 gen 不等退出，不会"复活"往新会话队列里塞旧段（真机 14:34 日志后
    // 两段 20s+ 不返回 + 停止即 ANR 强杀，是这版要根治的场景）。
    @Volatile private var sessionGen = 0L
    private var captureThread: Thread? = null
    // v0.2.2：2 个 ASR worker（双 Whisper 上下文，2×~250MB 内存；POCO 12GB 机器无压力）——
    // 单 worker 下"段 N 识别时段 N+1 必积压→队列满丢段"是真机日志里 '队列满丢段' 的根因。
    // 2 worker 后 mtQueue 之前的 ASR 吞吐翻倍。2 worker → 1 MT worker，MT 等待从端到端里消掉。
    @Volatile private var asrWorkers: List<Thread> = emptyList()
    @Volatile private var mtWorker: Thread? = null
    @Volatile private var streamThread: Thread? = null   // v0.5.0 流式 ASR worker
    // v0.2.2：释放后台线程——避免推理中点停止→onDestroy 立即 freeAsr 撞 worker→SIGSEGV。
    // 与 MT unload 同款 tryAcquire 思路；抢不到锁就跳过释放，模型留驻 264MB（POCO 12GB 机器无压力，
    // 下次会话直接复用，0 冷启动）。停止流程：①stopSession 置 stopFlag→interrupt→join 收齐
    // ②onDestroy 排队 releaseAsr/releaseVad/unload 任务到 disposeExec→返回→进程退出
    //   若 disposeExec 还没跑完，进程被 LMK 杀也无闪退（use-after-free 已闭环）。
    private val disposeExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tcy-dispose").apply { isDaemon = true }
    }

    @Volatile var sessionActive = false
        private set
    // v0.2.6：UI 感知装载态/取消态（装载中 sessionActive 还是 false，
    // 旧版 toggleSession 只看 sessionActive → 装载中点停止会再发一次 START，停不掉）。
    val booting: Boolean get() = bootThread != null
    val bootCancelPending: Boolean get() = bootCancelled

    // 环形缓冲与 VAD 状态只在采集线程访问（除 lastTranscripts 消费线程读）
    private val ring = FloatArray(RING_SAMPLES)
    private var ringHead = 0                      // 下一写入位（%RING）
    private var totalSamples = 0L                 // 绝对样本坐标
    private val recentTranscripts = ArrayDeque<String>()   // 复读判定（≤2 条）

    // v0.2.6：队列每会话新建，worker 以参数持有——旧字段（跨会话易污染）已删。
    private data class MtJob(val segId: Long, val src: String, val tgt: String = "")
    @Volatile private var sessionWasForeground = false
    // v0.2.6：引擎装载挪后台（bootThread）、join/释放挪后台（cleanupThread）——
    // 主线程做这两件事就是 v0.2.5「点停止→ANR→系统强杀=自动退出」的根因。
    @Volatile private var bootThread: Thread? = null
    @Volatile private var cleanupThread: Thread? = null
    // v0.2.6：装载中用户点了停止 → boot 完成后不开 worker，直接退前台。
    @Volatile private var bootCancelled = false

    @Volatile var direction = "id2zh"            // SP 驱动，startSession 时刷新；v0.5.5 起可为 "auto"
    // v0.5.5 双向自动：whisper lang="auto" 按段检测 + 转写文字路由 MT 方向（AutoDir）。
    @Volatile private var sessionAutoDir = false
    // v0.5.5 核簇绑定：null=不绑（单簇机/关闭开关/规划失败）。
    @Volatile private var cpuBigMask = 0L
    @Volatile private var cpuSmallMask = 0L
    // v0.5.5.11 A：按方向定 ASR/MT 各绑哪簇（id2zh 互换，见 startSession 注释）。
    @Volatile private var cpuAsrMask = 0L
    @Volatile private var cpuMtMask = 0L
    private var dict: List<Term> = emptyList()

    /** v0.5.5：读每核 cpuinfo_max_freq（kHz）。缺 sysfs 节点（容器/受限）→ 空表 → 不绑。 */
    private fun readClusterFreqs(): List<Int> {
        val out = ArrayList<Int>()
        for (c in 0 until Runtime.getRuntime().availableProcessors()) {
            val f = java.io.File("/sys/devices/system/cpu/cpu$c/cpufreq/cpuinfo_max_freq")
            val v = runCatching { f.readText().trim().toIntOrNull() }.getOrNull()
            if (v == null || v <= 0) return emptyList()
            out.add(v)
        }
        return out
    }
    // v0.4.0：会话级 Paraformer 判定 + 热词串（词典中文侧，空格分隔，sherpa per-stream 热词）。
    // ⚠ 不能用 ParaformerEngine.ready() 判——引擎模型跨会话留驻，id2zh 会话会误吃到
    // 上一 zh2id 会话留驻的 Paraformer 句柄（Paraformer 不认印尼语）。
    @Volatile private var sessionUsePf = false
    // v0.5.1：sessionAsrEngine = "paraformer" | "sensevoice" | "whisper"（会话级，
    // 跨会话刷新纪律同 sessionUsePf——引擎模型跨会话留驻，不能拿 ready() 判方向）。
    @Volatile private var sessionAsrEngine = "whisper"
    @Volatile private var pfHotwords: String? = null
    // v0.5.0 方案A 两段式：流式 zipformer partial → 草稿译文先上屏；定段终稿重译替换。
    // 仅 zh 源启用（streaming zipformer small bilingual zh-en 不认印尼语；id 源维持
    // v0.4.0 单段行为）。partial 上屏节流见 streamWorkerLoop。
    @Volatile private var sessionUseStream = false
    // v0.5.5.16：sessionZid=id 源（id2zh/auto）终稿走 ZipIdEngine；sessionStreamId=
    // id2zh 草稿链路也走 ZipIdEngine（连续流）。纪律同 sessionUsePf：跨会话刷新，
    // worker 不得用 ZipIdEngine.ready() 判方向。
    @Volatile private var sessionZid = false
    @Volatile private var sessionStreamId = false
    // v0.5.6.0 局域网模式：boot 线程探测成功后固化（跨会话污染纪律同 sessionUsePf——
    // worker 内不读 SP/LanEngine.host，一律用这两个会话级快照）。
    @Volatile private var sessionLanAsr = false
    // v0.5.6.6 LAN 实时草稿开关（设置项 lanDraft，默认关）：关=LAN 会话只出终稿
    // （不起 stream worker，手机最省电、屏幕最干净）；开=草稿链路在且草稿 MT 走
    // 服务器（实测 260~400ms，对比本地 Q4 的 p50≈1s）。离线会话不受影响。
    @Volatile private var sessionLanDraft = false
    @Volatile private var sessionLanMt = false
    // v0.5.6.6 最近一次终稿上屏时刻（LAN 草稿防顶替闸门基准，见 translateDraft）。
    @Volatile private var lastFinalAt = 0L

    private var segCounter = 0L

    // v0.5.0 两段式：live 草稿行专用 segId（UI 复用 rows 机制，终稿到达时删除）。
    // 流式 partial 最新值（stream worker 写，mt worker 空闲时读→草稿译文）。
    // 无队列设计：mt worker 只在 mtQ 空时才译草稿，天然"最新覆盖旧"，无积压。
    @Volatile private var livePartial: String? = null
    @Volatile private var livePartialSeq = 0L      // partial 更新计数（mt 判"有新词"）
    private var mtDraftSeq = -1L                   // mt worker 已译到的 seq
    // 采集线程定段时置位 → 流式 worker 下次喂块前 reset stream（跨段 partial 不串）。
    @Volatile private var streamResetReq = false

    override fun onCreate() {
        super.onCreate()
        running = this
        // v0.2.1：空闲期不挂前台通知（进程可被系统/划掉正常回收）；
        // 只有 ACTION_START 才转前台，停止会话即解除并 stopSelf —— 修「无法完全退出」。
    }

    // v0.2.1 会话制生命周期（修「无法完全退出」三处根因）：
    //   - START_NOT_STICKY：划掉 App 后系统不再自动重启服务（原 START_STICKY 是死循环根因）
    //   - ACTION_START 在 onStartCommand 同步 startForeground：满足 O+ 的 5s 契约
    //   - 停止（ACTION_STOP / stopSession 收尾）：解除前台 + stopSelf → 通知消失、可真退出
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession()
                return START_NOT_STICKY
            }
            else -> {   // ACTION_START 或空 intent（兜底）
                startForegroundCompat()
                sessionWasForeground = true
                val ok = startSession()
                if (!ok) { sessionWasForeground = false; stopForegroundCompat(); stopSelf() }   // 装载失败不留幽灵前台
                return START_NOT_STICKY
            }
        }
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(
            CH_ID, "同传会话", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // 通知栏「停止」按钮：不进气泡页也能一键停掉退出（stopService 兜底走 onDestroy）
        val stopPi = PendingIntent.getService(this, 1,
            Intent(this, SimulService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notif: Notification = Notification.Builder(this, CH_ID)
            .setContentTitle("同传译")
            .setContentText("同声传译会话进行中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_media_pause, "停止", stopPi).build())
            .setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(2, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(2, notif)
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }

    fun startSession(): Boolean {
        if (sessionActive || bootThread != null) return true   // 已在会话 或 正在装载
        ++sessionGen              // v0.2.6：作废在途 cleanup 的收尾（stop→立刻开始场景）
        bootCancelled = false       // v0.2.6：装载中「停止→又立刻开始」→ 撤销取消，装载完直接开会话
        val sp = getSharedPreferences("tcy", Context.MODE_PRIVATE)
        direction = sp.getString("direction", "id2zh") ?: "id2zh"
        sessionAutoDir = direction == "auto"
        dict = Dict.parse(sp.getString("dictText", "") ?: "")
        val hy = ModelManager.spec("idxq4")!!   // v0.5.2：MT 换 Index-Translate-2B
        val sv = ModelManager.spec("silero")!!
        // v0.5.5.12：固定最优配置（无选档）。id 源（id2zh/auto）=small-id，
        // 未装回退 generic small（activeWsp）。zh 源引擎=activeAsrZh
        // （SenseVoice 优先 → legacy Paraformer → legacy whisper）；
        // zh 源的 legacy whisper 兜底恒用 generic small——small-id 是印尼语
        // 微调模型，不能拿来转写中文。
        // v0.5.5.16：id 源首选 zipformer2-id（zid 四件套，RTF 0.05、终稿整段
        // 重喂 ~0.4s）；未装 zid 回退 whisper small-id → generic small 旧链。
        // sessionZid 纪律同 sessionUsePf：引擎句柄跨会话留驻，必须会话级刷新，
        // worker 里不能用 ZipIdEngine.ready() 判方向（zh2id 会话残留会误导）。
        sessionZid = (direction == "id2zh" || direction == "auto") &&
            ModelManager.zidReady(this)
        val wsp = if (direction == "zh2id") ModelManager.WSP_SMALL
                  else ModelManager.activeWsp(this)
        // sessionUsePf 语义="NAR 路径"（无 prompt/无分桶窗/tokenCap），
        // paraformer 与 sensevoice 共用。
        val zhEngine = ModelManager.activeAsrZh(this)
        val useSv = direction == "zh2id" && zhEngine == "sensevoice"
        val usePf = direction == "zh2id" && zhEngine == "paraformer"
        // v0.5.5 双向自动：主 ASR=whisper lang="auto"（按段检测）；SenseVoice 就绪时
        // 额外装载，检测为中文的段用 SenseVoice 重转写（whisper 中文弱一档，SenseVoice
        // 只要 0.1~0.3s，重转写成本几乎白送）。
        val autoSv = sessionAutoDir && ModelManager.svReady(this)
        sessionUsePf = usePf || useSv
        // v0.5.5.16：zid 就绪时 id 源终稿走 ZipIdEngine（"zip-id"/"zip-id+sv"），
        // whisper 不再装载（省 6s 装载 + 264MB 常驻）。auto 方向 SV 必就绪
        // （sessionGateReady 已强制），所以 auto+zid 恒为 "zip-id+sv"。
        sessionAsrEngine = when {
            useSv -> "sensevoice"; usePf -> "paraformer"
            sessionZid && sessionAutoDir -> "zip-id+sv"
            sessionZid -> "zip-id"
            autoSv -> "whisper+sv"       // v0.5.5：auto 主 whisper，中文段 SenseVoice 重转写
            else -> "whisper"
        }
        // v0.5.5 核簇绑定：读 sysfs 频率规划 big/small 簇（v0.5.5.14 起 MT、ASR 均→大核）。
        // 单簇机/核数<4/开关关闭 → mask=0（pinCallingThread 直接成功=行为同旧版）。
        cpuBigMask = 0L; cpuSmallMask = 0L; cpuAsrMask = 0L; cpuMtMask = 0L
        if (sp.getBoolean("cpuPin", true)) {
            val plan = CpuPin.plan(readClusterFreqs())
            if (plan != null) {
                cpuBigMask = plan.bigMask; cpuSmallMask = plan.smallMask
                // v0.5.5.11 A（id2zh 互换）已被 v0.5.5.12 真机日志证伪，v0.5.5.13 回退；
                // v0.5.5.13「ASR→小核」又被 v0.5.5.13 真机日志证伪，v0.5.5.14 再回退：
                // ASR 绑小核后 3s 音频 encoder 3.9–4.5s（RTF≈1.5）、8s 音频 16.7–20.5s
                // （RTF 2.1–2.6），比大核慢 7 倍（非预估的 2 倍），asr_q 17/25 次=4、
                // 12 次队列满丢段（46 段只处理 25）。小核 A510 跑 whisper encoder 实测
                // 走不通。MT 绑大核已达标（3.0s 均值、mt_q 全程 0）保留。
                // v0.5.5.8 真机证明 ASR+MT 同挤 4 大核可共存（ASR 681ms + MT 1840ms，
                // asr_q 最高 1）。→ 三方向统一：ASR→大核，MT→大核。
                // v0.5.5.17 A/B：zip-id 时代 ASR 每段仅 0.5s（duty≈6%），大核几乎
                // MT 独占；v0.5.5.16 真机 MT 成唯一瓶颈（8s/段、mt_q 4、15 段仅译完
                // 8）。MT→全簇+8 线程，ASR 保持大核 4 线程。「MT 4 核最佳」旧结论
                // 的 CPU 竞争前提（whisper 常驻占满）已不存在，值得真机重测。
                cpuAsrMask = plan.bigMask; cpuMtMask = plan.bigMask or plan.smallMask
                LogBuf.log("核簇绑定 big=${plan.bigCount}核 small=${plan.smallCount}核 " +
                    "bigMask=0x${java.lang.Long.toHexString(plan.bigMask)} smallMask=0x${java.lang.Long.toHexString(plan.smallMask)} " +
                    "asr=${if (cpuAsrMask == cpuBigMask) "大核" else "小核"} mt=${if (cpuMtMask == 0L) "off" else if (cpuMtMask == cpuBigMask) "大核" else if (cpuMtMask == (cpuBigMask or cpuSmallMask)) "全簇" else "小核"}")
            } else LogBuf.log("核簇绑定：单簇/核数不足，不绑")
        } else LogBuf.log("核簇绑定：设置页已关闭")
        // v0.5.0 两段式：zh 源 + 流式模型就绪 → 开 partial 草稿链路（终稿链路不变）。
        // v0.5.5：auto 方向不开流式——bilingual zh-en zipformer 对印尼语音频出垃圾 partial。
        // v0.5.5.4 改回开：真机 v0.5.5.3 用户反馈「过一会像卡住」——auto 挡段闭合前
        // 屏幕零输出。垃圾 partial 用 CJK 闸门治（见 streamWorkerLoop）：zipformer
        // 是中英双语模型，印尼语音频出的垃圾 partial 不含汉字，cjk≥1 判据天然滤掉；
        // 中文语音的 partial 正常上屏 live 草稿卡。
        // v0.5.5.16：id2zh + zid 就绪 → 草稿链路开，且 stream worker 走 ZipIdEngine
        // （sessionStreamId）——id2zh 方向第一次有段闭合前实时草稿（同传核心收益）。
        sessionStreamId = sessionZid && direction == "id2zh"
        sessionUseStream = (direction == "zh2id" || direction == "auto" ||
                sessionStreamId) &&
            (if (sessionStreamId) true else ModelManager.streamReady(this))
        // v0.4.0 冒烟实证：sherpa-onnx 热词（contextual biasing）只支持 transducer，
        // Paraformer 传热词 → sherpa exit(-1) 杀进程。native 已恒忽略 hotwords；
        // 这里保留拼装仅为签名兼容（词典偏置实际由 MT 层 LocalPrompt 兜）。
        pfHotwords = null
        val asrReadyCheck = when (sessionAsrEngine) {
            "sensevoice" -> ModelManager.svReady(this)
            "paraformer" -> ModelManager.pfReady(this)
            "whisper+sv" -> ModelManager.isReady(this, wsp) && ModelManager.svReady(this)
            "zip-id" -> ModelManager.zidReady(this)
            "zip-id+sv" -> ModelManager.zidReady(this) && ModelManager.svReady(this)
            else -> ModelManager.isReady(this, wsp)
        }
        if (!(ModelManager.isReady(this, hy) && ModelManager.isReady(this, sv) && asrReadyCheck)) {
            uiMsg { it.onEngineState("模型未就绪：设置页下载 ASR($sessionAsrEngine) + MT + VAD") }
            return false
        }
        // v0.2.6：vad 每会话新建（便宜 ~50ms）；旧实例由本会话 stopSession 的 cleanup
        // 在 join 采集线程后释放——capture 是 vad 唯一使用者，join 后即安全。
        bootThread = Thread {
            val t0 = System.currentTimeMillis()
            // v0.5.6.0 局域网模式探测（boot 最前，引擎装载之前）：探测失败不判死
            // 会话——sessionLan* 保持 false=行为完全同 v0.5.5.23 纯本地链路。
            val lanOn = sp.getBoolean("lanMode", false)
            val lanHost = (sp.getString("lanHost", "") ?: "").trim()
            if (lanOn && lanHost.isNotEmpty()) {
                LanEngine.configure(lanHost)
                sessionLanAsr = LanEngine.probe(LanEngine.ASR_PORT)
                sessionLanMt = LanEngine.probe(LanEngine.MT_PORT)
                LogBuf.log("LAN模式 host=$lanHost asr=$sessionLanAsr mt=$sessionLanMt" +
                    if (!sessionLanAsr && !sessionLanMt) "（不可达→本地链路）" else "")
            } else {
                LanEngine.configure("")
                sessionLanAsr = false; sessionLanMt = false
            }
            // v0.5.6.6 LAN 草稿开关：只有「LAN 可达 + 开关开」草稿 MT 才走服务器；
            // 「LAN 可达 + 开关关」直接关草稿链路（sessionUseStream=false，stream
            // worker 不起，草稿 MT 无从触发）；LAN 不可达时开关无意义，草稿照旧本地。
            val lanDraftPref = sp.getBoolean("lanDraft", false)
            sessionLanDraft = sessionLanMt && lanDraftPref
            if (sessionLanMt && !lanDraftPref && sessionUseStream) {
                sessionUseStream = false
                LogBuf.log("LAN草稿=关 → 草稿链路停（只出终稿）")
            }
            // v0.5.6.3 取证录音 + 路由摘要（路由规则落日志，导出即见装的是哪个版本逻辑）
            AudioRec.open(applicationContext)
            OpusEnc.init(applicationContext.cacheDir)
            LogBuf.log("路由: LAN-asr=" + (if (sessionLanAsr) "id-only" else "off") +
                " LAN-mt=" + (if (sessionLanMt) "终稿+重试" else "off") +
                " 草稿=" + (if (!sessionUseStream) "off"
                    else if (sessionLanDraft) "LAN" else "本地") +
                " sv-first=" +
                (if (sessionAsrEngine == "zip-id+sv" ||
                        (sessionAutoDir && SenseVoiceEngine.ready())) "on" else "off"))
            // v0.5.5 核簇绑定（时机=引擎 init 之前）：llama.cpp 的推理线程在
            // MtEngine.load 时于本线程派生并继承本线程亲和性 → 先绑 MT 簇再装 MT；
            // whisper 的计算线程在 whisper_full 时于 ASR worker 派生 → ASR worker
            // 自身绑 ASR 簇（见 asrWorkerLoop）。VAD 极轻，跟 boot 线程绑无害。
            // v0.5.5.11：boot 绑 cpuMtMask（id2zh=小核）——MT 簇按方向定。
            WhisperEngine.pinCallingThread(this, cpuMtMask)
            val vad = WhisperEngine.initVad(this, ModelManager.modelFile(this, sv).path)
            val okLoad = runCatching {
                vad != null &&
                MtEngine.load(this, ModelManager.modelFile(this, hy).path) &&
                if (sessionAsrEngine == "paraformer") ParaformerEngine.init(this,
                        ModelManager.modelFile(this, ModelManager.PF_MODEL).path,
                        ModelManager.modelFile(this, ModelManager.PF_TOKENS).path)
                else if (sessionAsrEngine == "sensevoice") SenseVoiceEngine.init(this,
                        ModelManager.modelFile(this, ModelManager.SV_MODEL).path,
                        ModelManager.modelFile(this, ModelManager.SV_TOKENS).path)
                else if (sessionAsrEngine == "whisper+sv") {   // v0.5.5 auto：双引擎都装
                    WhisperEngine.initAsr(this, ModelManager.modelFile(this, wsp).path) &&
                    SenseVoiceEngine.init(this,
                        ModelManager.modelFile(this, ModelManager.SV_MODEL).path,
                        ModelManager.modelFile(this, ModelManager.SV_TOKENS).path)
                }
                else if (sessionAsrEngine == "zip-id") {       // v0.5.5.16：id 源 zid 终稿
                    ZipIdEngine.init(this,
                        ModelManager.modelFile(this, ModelManager.ZID_ENC).path,
                        ModelManager.modelFile(this, ModelManager.ZID_DEC).path,
                        ModelManager.modelFile(this, ModelManager.ZID_JOINER).path,
                        ModelManager.modelFile(this, ModelManager.ZID_TOKENS).path, null)
                }
                else if (sessionAsrEngine == "zip-id+sv") {    // v0.5.5.16 auto：zid+SV
                    ZipIdEngine.init(this,
                        ModelManager.modelFile(this, ModelManager.ZID_ENC).path,
                        ModelManager.modelFile(this, ModelManager.ZID_DEC).path,
                        ModelManager.modelFile(this, ModelManager.ZID_JOINER).path,
                        ModelManager.modelFile(this, ModelManager.ZID_TOKENS).path, null) &&
                    SenseVoiceEngine.init(this,
                        ModelManager.modelFile(this, ModelManager.SV_MODEL).path,
                        ModelManager.modelFile(this, ModelManager.SV_TOKENS).path)
                }
                else WhisperEngine.initAsr(this, ModelManager.modelFile(this, wsp).path)
            }.getOrDefault(false) && (!sessionUseStream || runCatching {
                // v0.5.0：流式引擎装载失败不判死整个会话——sessionUseStream 关掉降级
                // 回 v0.4.0 单段行为（终稿链路完整）。
                // v0.5.5.16：id2zh 草稿走 ZipIdEngine（句柄已由上面的 init 建好，
                // 无需再装 StreamAsrEngine）；zh 源仍走 bilingual zipformer。
                val ok = if (sessionStreamId) ZipIdEngine.ready()
                         else StreamAsrEngine.init(this,
                    ModelManager.modelFile(this, ModelManager.ST_ENC).path,
                    ModelManager.modelFile(this, ModelManager.ST_DEC).path,
                    ModelManager.modelFile(this, ModelManager.ST_JOINER).path,
                    ModelManager.modelFile(this, ModelManager.ST_TOKENS).path,
                    dictZhHotwords())
                if (!ok) sessionUseStream = false
                ok
            }.getOrDefault(false))
            if (!okLoad) {
                runCatching { vad?.free() }
                bootThread = null
                uiMsg { it.onEngineState("引擎加载失败（重启app再试）") }
                if (sessionWasForeground) { sessionWasForeground = false
                    stopForegroundCompat() }
                stopSelf()
                return@Thread
            }
            vadHandle = vad
            // v0.5.5.3 A：whisper 首调冷启动（真机 v0.5.5.2 日志：每会话首段
            // asr=10.6~18.9s，后续段仅 2~3.5s —— 计算图构建/内存池分配全在第一次
            // whisper_full 里）。装载完用 0.5s 静音 dummy 转写一次把冷启动挪到
            // 装载阶段；结果丢弃，只计预热耗时。
            if (sessionAsrEngine == "whisper" || sessionAsrEngine == "whisper+sv") {
                val tWarm = System.currentTimeMillis()
                val warmThreads = getSharedPreferences("tcy", Context.MODE_PRIVATE)
                    .getInt("asrThreads", 0).let { if (it in 2..8) it else 4 }
                runCatching {
                    WhisperEngine.transcribe(FloatArray(SAMPLE_RATE / 2), "id", warmThreads, -1, null)
                }
                LogBuf.log("whisper 预热 ms=${System.currentTimeMillis() - tWarm}")
            }
            // v0.5.5.16：zid 首调同款冷启动（onnxruntime 图构建在第一次推理里），
            // 0.5s 静音 dummy 转写预热；结果丢弃。
            if (sessionAsrEngine == "zip-id" || sessionAsrEngine == "zip-id+sv") {
                val tWarm = System.currentTimeMillis()
                runCatching { ZipIdEngine.transcribe(FloatArray(SAMPLE_RATE / 2)) }
                LogBuf.log("zipid 预热 ms=${System.currentTimeMillis() - tWarm}")
            }
            LogBuf.log("引擎装载 ms=${System.currentTimeMillis() - t0} dir=$direction asr_model=$sessionAsrEngine")
            bootThread = null
            if (bootCancelled) {           // 装载中点了停止：不开 worker，走收尾退出
                bootCancelled = false
                if (sessionWasForeground) { sessionWasForeground = false
                    stopForegroundCompat() }
                uiMsg { it.onEngineState("会话已停止") }
                stopSelf()
                return@Thread
            }
            openWorkers(vad!!)
        }.apply { name = "tcy-boot"; start() }
        return true
    }

    /** v0.5.0：词典中文侧热词（空格分隔，transducer contextual biasing 合法）。
     *  词典格式 "印尼文 = 中文"：Term.key=印尼侧、val_=中文侧——zh 源热词取 val_。
     *  上限 ~40 条防解码变慢。 */
    private fun dictZhHotwords(): String? {
        val hw = dict.map { it.val_.trim() }.filter { it.isNotEmpty() && it.length in 2..12 }
            .distinct().take(40)
        return hw.ifEmpty { null }?.joinToString(" ")
    }

    /** 装载成功后开会话线程组（后台调用；v0.2.6 代际保护）。 */
    private fun openWorkers(vad: WhisperEngine.Vad) {
        val gen = ++sessionGen
        stopFlag.set(false); sessionActive = true
        ringHead = 0; totalSamples = 0L
        recentTranscripts.clear()
        runCatching { vad.reset() }
        segCounter = 0L
        probsConsumed = 0L
        vadState = VadSplit.State()
        agcState = SlowAgc.State()   // v0.5.5.5：每会话重置 AGC（增益/噪声底不跨会话）
        agcWinN = 0; agcSumProb = 0f; agcSumRmsAcc = 0.0
        // v0.2.6：每会话新建队列（旧会话残留段随旧队列被 GC，不污染新会话）
        val newSeg = ArrayBlockingQueue<FloatArray>(4)
        val newMt = ArrayBlockingQueue<MtJob>(8)
        // v0.5.0：流式 PCM 队列（仅 inSpeech 时喂；满丢最旧——partial 天然可跳）。
        val newStream = if (sessionUseStream) ArrayBlockingQueue<FloatArray>(64) else null
        livePartial = null; livePartialSeq = 0L; mtDraftSeq = -1L; streamResetReq = false
        val vst = vadState
        val cth = Thread { captureLoop(newSeg, vst, vad, gen, newStream) }.apply {
            priority = Thread.MAX_PRIORITY; name = "tcy-capture"
        }
        captureThread = cth
        // v0.3.0：ASR 工人 2→1。8 核机器上 2×4 ASR + 4 MT = 12 线程抢 8 核，日志 asr_q
        // 长期=0（v0.2.9 真机复测两个日志均证实），双工人纯属线程战制造机。释放 4 核给
        // MT，速度从 5.8s/段 → 实测水平。1 个工人跑 ASR 不变（asrLock 仍串行化底层
        // whisper_full，2 worker 本质就是排队）。
        val w0 = Thread { asrWorkerLoop("tcy-asr0", newSeg, newMt, gen) }
            .apply { name = "tcy-asr0" }
        val mt = Thread { mtWorkerLoop(newMt, gen) }.apply { name = "tcy-mt" }
        asrWorkers = listOf(w0); mtWorker = mt
        cth.start(); w0.start(); mt.start()
        if (newStream != null) {
            val st = Thread { streamWorkerLoop(newStream, gen) }.apply { name = "tcy-stream" }
            streamThread = st; st.start()
        }
        val lanTag = when {
            sessionLanAsr && sessionLanMt -> "·LAN全速"
            sessionLanAsr -> "·LAN:ASR"
            sessionLanMt -> "·LAN:MT"
            else -> ""
        }
        uiMsg { it.onEngineState("会话中（方向：${when (direction) {
            "id2zh" -> "印尼语→中文"; "zh2id" -> "中文→印尼语"; else -> "双向自动" }}$lanTag）") }
    }

    /**
     * v0.2.6：stopSession 只置标志+打断，**不再 join**（旧版在主线程 join 最坏 42s，
     * 真机 ASR 卡死时必 ANR→系统强杀 app =「点停止自动退出」）。收尾（join+释放）
     * 挪到 cleanup 线程；做完 stopSelf 让 onDestroy 走正常释放链。
     */
    fun stopSession() {
        if (bootThread != null) {          // 装载中点停止：置 flag，boot 出口检测后自行退
            bootCancelled = true
            uiMsg { it.onEngineState("停止中…（引擎装载中）") }
            return
        }
        if (!sessionActive) return
        sessionActive = false
        stopFlag.set(true)
        AudioRec.close()
        val gen = ++sessionGen
        val cth = captureThread
        val ws = asrWorkers
        val mt = mtWorker
        val sth = streamThread          // v0.5.0
        val vdh = vadHandle            // v0.2.6：本会话 vad 快照，cleanup join 后释放
        cleanupThread = Thread {
            runCatching { cth?.interrupt() }
            ws.forEach { runCatching { it.interrupt() } }
            runCatching { mt?.interrupt() }
            runCatching { sth?.interrupt() }
            runCatching { cth?.join(2000) }
            // vad 唯一使用者=采集线程；join 成功(线程已回)才 free，超时则留驻（几 MB，
            // 下次会话 boot 新建实例覆盖 vadHandle，旧的随进程回收——宁泄漏不野指针）。
            if (cth == null || !cth.isAlive) runCatching { vdh?.free() }
            else LogBuf.log("vad free 跳过（采集线程未回）")
            ws.forEach { runCatching { it.join(MAX_ASR_MS + 1500L) } }
            runCatching { mt?.join(MAX_ASR_MS + 1500L) }
            runCatching { sth?.join(2000) }   // v0.5.0：流式 worker join（feed 单步 <100ms，2s 够）
            // 只有「本次 stop 之后没人再开新会话」才清引用（防竞态：用户已点开始）
            if (sessionGen == gen && !sessionActive) {
                if (captureThread === cth) captureThread = null
                if (asrWorkers === ws) asrWorkers = emptyList()
                if (mtWorker === mt) mtWorker = null
                if (streamThread === sth) streamThread = null
                if (vadHandle === vdh) vadHandle = null
                if (sessionWasForeground) {
                    sessionWasForeground = false
                    stopForegroundCompat()
                }
                uiMsg { it.onEngineState("会话已停止") }
                stopSelf()
            }
        }.apply { name = "tcy-cleanup"; start() }
    }

    private var vadState = VadSplit.State()   // 每次 startSession 新建
    // v0.5.5.5：采集级慢速 AGC 状态（captureLoop 独占）+ C 取证累加器
    private var agcState = SlowAgc.State()
    private var agcWinN = 0
    private var agcSumProb = 0f
    private var agcSumRmsAcc = 0.0
    private var probsConsumed = 0L            // 已消费的 VAD 概率窗数（分段状态机时钟，=样本坐标/512）
    @Volatile private var vadHandle: WhisperEngine.Vad? = null   // v0.2.6：boot 线程写、capture 线程读

    // ---------------- 采集线程：AudioRecord → 环 + VAD → 定段入队 ----------------
    // v0.2.6：队列/gen/vad 由参数传入（本会话快照）——vad 唯一使用者即本线程，
    // cleanup 在本线程 join 之后才 free，杜绝 use-after-free。
    private fun captureLoop(segQ: ArrayBlockingQueue<FloatArray>, vst: VadSplit.State,
                            vad: WhisperEngine.Vad, gen: Long,
                            streamQ: ArrayBlockingQueue<FloatArray>?) {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var rec: AudioRecord? = null
        // v0.3.0：读 SP 选采集输入源。MIC=系统不处理，VOICE_RECOGNITION=AGC+NS+AEC。
        // 远场/外放=必选 MIC（系统预处理把平板声当噪声消掉一半）。
        val srcPref = ModelManager.readAudioSourcePref(this@SimulService)
        val audioSource = if (srcPref == "VOICE_RECOGNITION")
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        else MediaRecorder.AudioSource.MIC
        try {
            // minSdk29 统一走构造函数（Builder.setBufferSizeInSamples 仅 API31+，且旧构造
            // 在 29/30 上行为一致——少一个 API 面分支）
            rec = AudioRecord(audioSource, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 4, WIN * 8))
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                LogBuf.log("麦克风初始化失败 state=${rec.state}")
                uiMsg { it.onEngineState("麦克风不可用（检查录音权限）") }
                mainH.post { stopSession() }; return   // v0.2.1：走完整停止（解除前台+stopSelf），不留幽灵通知
            }
            val buf = ShortArray(WIN)
            val fbuf = FloatArray(WIN)
            rec.startRecording()
            LogBuf.log("采集启动 source=$srcPref")
            var errN = 0   // v0.2.6：连续 read 非正值计数（无音频设备时=立即返回负值，
                           // MAX_PRIORITY 忙等会拖垮整机；200 连败=麦克风真不可用，退出并提示）
            while (!stopFlag.get() && gen == sessionGen) {
                val n = rec.read(buf, 0, WIN)
                if (n <= 0) {
                    if (++errN == 1 || errN % 50 == 0) LogBuf.log("read rc=$n err=$errN")
                    if (errN > 200) {
                        LogBuf.log("采集持续失败(${errN})，会话中止")
                        uiMsg { it.onEngineState("麦克风不可用（录音设备无数据）") }
                        mainH.post { stopSession() }
                        break
                    }
                    continue
                }
                errN = 0
                for (i in 0 until n) fbuf[i] = buf[i] / 32768.0f
                // v0.5.5.5 A：采集级慢速 AGC——真机外放台词 peak 仅 0.05~0.10，
                // Silero 概率压不过 0.5 导致整段漏检（18s 空窗）。预增益后
                // 写环/VAD/流式喂的全是增益后信号；事后逐段增益保留作兜底。
                var winPeak = 0f
                for (i in 0 until n) { val a = if (fbuf[i] < 0) -fbuf[i] else fbuf[i]; if (a > winPeak) winPeak = a }
                val agc = SlowAgc.feed(agcState, winPeak)
                if (agc != 1f) for (i in 0 until n) {
                    val v = fbuf[i] * agc
                    fbuf[i] = if (v > 1f) 1f else if (v < -1f) -1f else v
                }
                // 写环
                for (i in 0 until n) { ring[(ringHead + i) % RING_SAMPLES] = fbuf[i] }
                ringHead = (ringHead + n) % RING_SAMPLES
                totalSamples += n
                // VAD（probs 与样本窗一一对应）
                val probs = vad.feed(fbuf.copyOfRange(0, n))
                // C 取证（v0.5.5.5）：每 ~5s 一条 VAD 环境摘要——概率均值/增益后窗 rms/
                // 噪声底/当前 AGC 增益。漏检窗口可直接从日志读出 prob 是否压在阈值下。
                if (probs.isNotEmpty()) {
                    agcWinN++
                    for (p in probs) agcSumProb += p
                    var sq = 0.0
                    for (i in 0 until n) { val v = fbuf[i].toDouble(); sq += v * v }
                    agcSumRmsAcc += Math.sqrt(sq / n)
                    if (agcWinN >= 150) {   // 150*32ms ≈ 4.8s
                        LogBuf.log(String.format(java.util.Locale.US,
                            "vad环境 prob_avg=%.2f rms=%.4f floor=%.4f agc=x%.1f",
                            agcSumProb / agcWinN, agcSumRmsAcc / agcWinN, agcState.floor, agc))
                        agcWinN = 0; agcSumProb = 0f; agcSumRmsAcc = 0.0
                    }
                }
                if (probs.isEmpty()) continue
                // 坐标对齐：whisper 的 VAD 每次推理 [t, t+probs) 窗并把内部时钟推进，
                // 本线程按同样规则推进状态机时钟（与 feed 调用严格配对，采集线程独占）。
                for (k in 0 until probs.size) vst.curSample = (probsConsumed + k + 1) * WIN.toLong()
                probsConsumed += probs.size
                val closed = VadSplit.feed(vst, probs)
                for (s0 in closed) {
                    val s = s0.startSample.toInt()
                    val e = s0.endSample.toInt().coerceAtLeast(s + WIN)
                    val pcm = ringSlice(s, e)
                    LogBuf.log("段闭合 dur=${(e - s) * 1000 / SAMPLE_RATE}ms")
                    if (streamQ != null) streamResetReq = true   // v0.5.0：跨段 partial 不串
                    if (!segQ.offer(pcm)) LogBuf.log("队列满丢段")
                }
                // v0.5.0 两段式：活跃语音期的每个 512 样本窗同时喂流式 ASR
                // （仅 inSpeech——静音期不喂，partial 不积累噪声）。队列满丢当前窗
                // （partial 可跳，终稿不受影响）。
                if (streamQ != null && vst.inSpeech) streamQ.offer(fbuf.copyOfRange(0, n))
            }
            // 停止时 tail flush（v0.2.6：仅本代会话还作废旧段才有意义；gen 变了直接弃）
            if (gen == sessionGen && !stopFlag.get()) {
                for (s0 in VadSplit.flush(vst)) {
                    val pcm = ringSlice(s0.startSample.toInt(), s0.endSample.toInt())
                    LogBuf.log("段闭合(tail) dur=${(s0.endSample - s0.startSample) * 1000 / SAMPLE_RATE}ms")
                    segQ.offer(pcm)
                }
            }
        } catch (t: Throwable) {
            LogBuf.log("采集线程异常: $t")
        } finally {
            runCatching { rec?.release() }
        }
    }

    private fun ringSlice(startAbs: Int, endAbs: Int): FloatArray {
        val len = (endAbs - startAbs).coerceIn(0, MAX_SEG_SAMPLES)
        val out = FloatArray(len)
        for (i in 0 until len) {
            val abs = startAbs + i
            val back = (totalSamples - abs).toInt()   // 距写位的样本数
            out[i] = if (back in 1..RING_SAMPLES) ring[(ringHead - back + RING_SAMPLES) % RING_SAMPLES] else 0f
        }
        return out
    }

    // ---------------- ASR worker：取段 → 转写 → 闸门 → 入 MT 队列（v0.2.2 拆分） ----------------
    // 与之前的 workerLoop 同源，差别是：① 不再做 MT ② 不再持 MtEngine 锁（MT 已独立线程），
    // ③ 写 measure 时带上 asr_q / mt_q 队列深度——下次真机日志可一眼看出是否还积压。
    // 2 worker 共用一段 segQueue，并行识别（asrLock 串行化底层 whisper_full）。注意：asrLock
    // 是为 freeAsr 准备的双保险，对 ASR 之间也天然互斥（同一时刻只能一段 whisper_full 在跑），
    // 所以 2 worker 不会把 whisper SIMD 抢爆——其实就是排队，但比之前多一个等待槽。
    private fun asrWorkerLoop(name: String, segQ: ArrayBlockingQueue<FloatArray>,
                              mtQ: ArrayBlockingQueue<MtJob>, gen: Long) {
        val srcLang = when (direction) { "id2zh" -> "id"; "zh2id" -> "zh"; else -> "auto" }
        // v0.5.6.5 非源语言忽略（用户：id2zh 说中文别翻）：LAN 侧 id2zh 改发 auto，
        // 中文语音→服务器返回中文文本（实测 zh 置信 0.999，比强制 id 的幻觉快 4 倍），
        // 客户端见汉字整段丢弃。本地兜底仍用 srcLang（small-id 锁 id，行为不变）。
        val lanLang = if (direction == "id2zh") "auto" else srcLang
        // v0.5.5.18 碎段合并缓冲（单 worker 循环内私有状态，无锁）：
        // segId/文本/入缓冲时刻。终稿队列为空时才可能攒；flush=出卡+入队。
        var pendId = 0L
        var pendText = ""
        var pendSince = 0L
        val asrSp = getSharedPreferences("tcy", Context.MODE_PRIVATE)
        val asrThreads = asrSp.getInt("asrThreads", 0).let { if (it in 2..8) it else 4 }
        // v0.5.5 核簇绑定：whisper_full 的计算线程在本线程内派生并继承亲和性 →
        // worker 开头绑 ASR 簇。v0.5.5.11：id2zh 方向 ASR 簇=大核（真机定罪 decoder
        // 算力不足，见 startSession），其余方向仍小核。
        val pinned = WhisperEngine.pinCallingThread(this, cpuAsrMask)
        LogBuf.log("asr worker $name 启动 threads=$asrThreads pin=${if (cpuAsrMask == 0L) "off" else if (!pinned) "绑失败" else if (cpuAsrMask == cpuBigMask) "大核" else "小核"}")
        while (!stopFlag.get() && gen == sessionGen) {
            // v0.5.5.18：take→poll(FLUSH_MS)。缓冲里有碎段时最多等 FLUSH_MS 就要放行
            // （说话人停顿超过 2.5s → 没有新段可合并，旧缓冲自己走）。
            val pcm = try {
                if (pendText.isEmpty()) segQ.take()
                else segQ.poll(SegMerge.FLUSH_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) { return }
            if (gen != sessionGen) return   // v0.2.6：stop 与本段之间的窗口期拿到的旧段直接弃
            // v0.5.5.18：缓冲超时且无新段到达 → 先放行旧碎段
            if (pendText.isNotEmpty() && pcm == null &&
                System.currentTimeMillis() - pendSince >= SegMerge.FLUSH_MS) {
                LogBuf.log("碎段合并flush(超时${System.currentTimeMillis() - pendSince}ms): ${pendText.take(30)}")
                emitMt(pendId, pendText, mtQ)
                pendText = ""
                continue
            }
            if (pcm == null) continue
            // 0.5s 以下基本只剩语气词，ASR 必出幻觉（真机日志教训：1s 阈值吞正常短句）
            if (pcm.size < SAMPLE_RATE / 2) {
                LogBuf.log("段拒收: <0.5s asr_q=${segQ.size} mt_q=${mtQ.size}")
                continue
            }
            val audioMs = pcm.size * 1000L / SAMPLE_RATE
            val audioRms = SimulGate.rms(pcm)
            // v0.5.5 ①逐段峰值归一化：真机远场日志 rms=0.003~0.009（峰值更低），
            // whisper 低电平下转写崩+复读环加重。峰值<0.10 时线性增益到 0.25（上限
            // 8×防底噪段放大噪声）。纯增益不改波形内容，对 VAD 无影响（VAD 在采集
            // 线程已跑完）。
            val peak = AudioNorm.peak(pcm)
            val gain = AudioNorm.gainFor(peak)
            val seg = if (gain > 1.001f) FloatArray(pcm.size) { i -> pcm[i] * gain } else pcm
            if (gain > 1.001f) LogBuf.log("段增益 peak=${String.format(java.util.Locale.US, "%.4f", peak)} x${String.format(java.util.Locale.US, "%.1f", gain)}")
            // v0.3.0 段间上下文：取最近一次折叠后文本（复读残段/过短都被 SimulPrompt 拒）
            // v0.3.1：上一段若经过复读折叠 → 整段不喂 prompt（whisper 官方警告：
            // initial_prompt 含重复内容时解码器照抄 prompt——真机 v0.3.0 实证
            // #3"晚上好晚上"→#4"晚上你要吃些什么东西"×13 的反馈环）。
            val prev = synchronized(recentTranscripts) { recentTranscripts.lastOrNull() }
            val usePf = sessionUsePf
            val prompt = if (!usePf && prev != null && AsrRepeat.wasFolded(prev)) null else SimulPrompt.build(prev)
            LogBuf.log("段间上下文 " + (prompt?.let { "prompt=" + it } ?: "skip prev=${prev?.take(12) ?: "none"}"))
            val tAsr = System.currentTimeMillis()
            // v0.4.0：Paraformer（NAR）路径——无 initial_prompt（结构性不需要，热词走
            // hotwords=词典中文侧），无分桶窗/tokenCap（NAR 无复读环；collapse 仍留作保险）。
            // v0.5.5.3 B：auto 挡 SV 优先。真机 v0.5.5.2 日志：中文段 whisper
            // 2.2~3.6s 后又被 SV +0.25s 覆盖——whisper 那趟白跑。SV 0.3~1.0s
            // 先跑：输出 CJK≥2 = 中文段直采（zh2id 挡实证 SV 中文 0.3~1.0s）；
            // CJK<2 = 非中文段（SV 印尼语弱），再交给 whisper auto 转写。
            var svDirect = false
            // v0.5.5.16：zip-id 路径整段重喂（无 prompt/无分桶——NAR 类纪律同
            // sessionUsePf 但不复用该 flag：zid 仍走 measure 的 engine= 标注）。
            // 输出恒全大写（zipformer 词表特性），lowercase 归一后喂 MT——与
            // maleo whisper（恒小写）分布一致，few-shot prompt 无需改。
            // v0.5.6.0：LAN ASR 优先（服务端 large-v3，10dB 噪声 WER 14.4%→7.4% 实测）。
            // null=传输失败→本地链路兜底；""=服务端判无内容（合法结果，不回落）。
            // prompt=whisper initial_prompt（SimulPrompt 段间上下文），服务端同参消费。
            // v0.5.6.2 LAN 路由修正（下午真机测试定罪）：
            // ① zh 专属引擎（sensevoice/paraformer）不走 LAN——whisper large-v3
            //   中文不如本地调校过的 SenseVoice，且 SimulPrompt 的 CJK 尾巴作
            //   initial_prompt 喂 large-v3 = 回声污染（zh2id「中文听不准」根因）。
            // ② 混合会话 SV 先行判中文（v0.5.5.3 B 纪律：whisper 都别白跑，LAN 更别）。
            // ③ LAN 调用 prompt 恒 null：large-v3 不需要风格上下文，CJK 尾巴纯污染。
            val lanEligible = sessionLanAsr && sessionAsrEngine != "sensevoice" &&
                sessionAsrEngine != "paraformer"
            val svGate = lanEligible && (sessionAsrEngine == "zip-id+sv" ||
                (sessionAutoDir && SenseVoiceEngine.ready()))
            var lanText: String? = null
            var lanLangDet: String? = null   // v0.5.6.7 服务器 auto 语言判定（白名单闸）
            var lanProb = 0.0
            var lanAsrPath = false
            var zhProbeId = false   // v0.5.6.5 zh2id 印尼语忽略探针结果
            val transcript: String = if (svGate) {
                val svFirst = SenseVoiceEngine.transcribe(seg, pfHotwords)
                if (LangGate.cjkCount(svFirst) >= 2) { svDirect = true; svFirst }
                else {
                    val out = LanEngine.transcribeOut(seg, lanLang, null, audioMs)
                    lanText = out?.text
                    lanLangDet = out?.lang; lanProb = out?.prob ?: 0.0
                    if (lanText == null) LogBuf.log("LAN-ASR 段失败→本段本地兜底")
                    lanAsrPath = lanText != null
                    lanText ?: if (sessionAsrEngine == "zip-id+sv")
                        ZipIdEngine.transcribe(seg).lowercase()
                    else WhisperEngine.transcribe(seg, srcLang, asrThreads, -1, prompt)
                }
            } else if (lanEligible) {
                val out = LanEngine.transcribeOut(seg, lanLang, null, audioMs)
                lanText = out?.text
                lanLangDet = out?.lang; lanProb = out?.prob ?: 0.0
                if (lanText == null) LogBuf.log("LAN-ASR 段失败→本段本地兜底")
                lanAsrPath = lanText != null
                lanText ?: when (sessionAsrEngine) {
                    "zip-id" -> ZipIdEngine.transcribe(seg).lowercase()
                    else -> WhisperEngine.transcribe(seg, srcLang, asrThreads, -1, prompt)
                }
            } else when (sessionAsrEngine) {
                "paraformer" -> ParaformerEngine.transcribe(seg, pfHotwords)
                "sensevoice" -> {
                    // v0.5.6.5 zh2id 印尼语忽略：SenseVoice 锁 language=zh，说印尼文
                    // 同样硬编出流利中文乱码，文本判据无效 → 拿段头 3s 让服务器 auto
                    // 判语言（opus ~12KB，~0.5s）。判 id=忽略；失败 fail-open 不丢。
                    if (direction == "zh2id" && sessionLanAsr) {
                        val head = if (seg.size > 48000) seg.copyOfRange(0, 48000) else seg
                        zhProbeId = LanEngine.detectLanguage(head) == "id"
                    }
                    SenseVoiceEngine.transcribe(seg, pfHotwords)
                }
                "zip-id" -> ZipIdEngine.transcribe(seg).lowercase()
                "zip-id+sv" -> {
                    val svFirst = SenseVoiceEngine.transcribe(seg, pfHotwords)
                    if (LangGate.cjkCount(svFirst) >= 2) {
                        svDirect = true; svFirst
                    } else ZipIdEngine.transcribe(seg).lowercase()
                }
                else -> if (sessionAutoDir && SenseVoiceEngine.ready()) {
                    val svFirst = SenseVoiceEngine.transcribe(seg, pfHotwords)
                    if (LangGate.cjkCount(svFirst) >= 2) {
                        svDirect = true; svFirst
                    } else WhisperEngine.transcribe(seg, srcLang, asrThreads, -1, prompt)
                } else WhisperEngine.transcribe(seg, srcLang, asrThreads, -1, prompt)
            }
            var asrMs = System.currentTimeMillis() - tAsr
            // v0.5.5 双向自动：whisper 检测/文字判据为中文的段 → SenseVoice 重转写。
            // whisper small 中文一档弱（口音/语气词），SenseVoiceSmall NAR 0.1~0.3s
            // 几乎白送；重转写失败（空）保留 whisper 结果兜底。
            // v0.5.5.3 B：svDirect（SV 优先直采的中文段）跳过重转写——结果本来就是
            // SV 出的；此处只兜底 SV 判非中文但 whisper 转写出中文的段。
            var finalTranscript = transcript
            if (sessionAutoDir && !svDirect && LangGate.cjkCount(transcript) >= 2 &&
                SenseVoiceEngine.ready()) {
                val tSv = System.currentTimeMillis()
                val sv = SenseVoiceEngine.transcribe(seg, pfHotwords)
                asrMs += System.currentTimeMillis() - tSv
                if (sv.isNotBlank()) finalTranscript = sv
                LogBuf.log("auto: 中文段 SenseVoice 重转写 ${if (sv.isNotBlank()) "✓" else "空,保留whisper"} +${System.currentTimeMillis() - tSv}ms")
            }
            val transcriptOut = finalTranscript
            // v0.2.7：分桶窗桶号（与 transcribe 内同一决策，纯算术无副作用）
            // v0.5.5.16：zip-id 无分桶/无 whisper 统计（engine≠whisper 全跳过）。
            val zipPath = sessionAsrEngine == "zip-id" || sessionAsrEngine == "zip-id+sv"
            val bucket = if (!usePf && !zipPath && !lanAsrPath && WhisperEngine.windowFrames > 0)
                AsrBucket.pick(pcm.size, WhisperEngine.windowFrames) else 0
            // v0.5.5.11 B：native enc/dec/samp 拆分 + early-stop 次数进导出日志
            // （logcat-only 的 measure/WHISPER_LOG 真机取证拿不到——教训同 WA）。
            val st = if (!usePf && !svDirect && !zipPath && !lanAsrPath)
                WhisperEngine.lastStats() else null
            val statStr = if (st != null && st.size >= 4 && st[0] >= 0)
                " enc=${st[0]}ms dec=${st[1]}ms samp=${st[2]}ms" +
                if (st[3] > 0) " early_stop=${st[3]}" else "" else ""
            val wavTag = AudioRec.appendSegment(seg)
            LogBuf.log("measure: asr audio=${audioMs}ms rms=" +
                String.format(java.util.Locale.US, "%.4f", audioRms) +
                " threads=$asrThreads asr=${asrMs}ms asr_q=${segQ.size} mt_q=${mtQ.size} w=$name bucket=$bucket$statStr$wavTag" +
                if (lanAsrPath) " engine=lan-asr" else
                if (svDirect) " engine=sv-direct" else
                if (sessionAsrEngine != "whisper") " engine=$sessionAsrEngine" else "")
            if (gen != sessionGen) return   // 推理回来发现会话已停：不再上屏/入队
            // v0.5.6.7 间隙幻听语言白名单闸（用户选A：非 id/ms 一律不译）：会议
            // 说话人换气的间隙，VAD 误切 1~2s 底噪段，whisper auto 随机幻听成
            // 俄/日/德/西语"感谢收看"（实测置信 0.13~0.86 均可为幻听，置信度
            // 分不开，语言是唯一可靠判据）。仅 LAN auto 路径生效；本地兜底 whisper
            // 锁 id 无此现象；服务器没回语言码则 fail-open 不丢段。
            if (direction == "id2zh" && lanAsrPath && !lanLangDet.isNullOrEmpty() &&
                lanLangDet != "id" && lanLangDet != "ms") {
                val tag = if (lanLangDet == "zh") "中文段忽略" else "间隙段忽略"
                LogBuf.log("$tag(id2zh:${lanLangDet}" +
                    String.format(java.util.Locale.US, "%.2f", lanProb) +
                    "): ${transcriptOut.take(20)}")
                uiMsg { it.onLiveClear() }
                continue
            }
            // v0.5.6.5 非源语言忽略（用户：id2zh 说中文别翻，zh2id 说印尼文别翻）：
            // id2zh=LAN auto 返回的文本含汉字即丢（本地兜底路径仍靠它）；zh2id=服务器探针判 id 即丢。
            // 两条路都清掉 live 草稿卡（中文/印尼语音期间闪现的乱码草稿不留屏）。
            if (direction == "id2zh" && LangGate.cjkCount(transcriptOut) >= 2) {
                LogBuf.log("中文段忽略(id2zh): ${transcriptOut.take(20)}")
                uiMsg { it.onLiveClear() }
                continue
            }
            if (zhProbeId) {
                LogBuf.log("印尼段忽略(zh2id): ${transcriptOut.take(20)}")
                uiMsg { it.onLiveClear() }
                continue
            }
            val rej = SimulGate.reject(transcriptOut, audioMs, audioRms, recentTranscripts.toList())
            if (rej != null) {
                LogBuf.log("段拒收($rej): ${transcriptOut.take(30)}")
                continue
            }
            // v0.5.5.20 ③低密度噪声段：真机 v0.5.5.18 实证 2.6s 音频只转写出
            // "selama"（Zipformer 对噪声幻听），喂 MT 出 "期间" 类无意义译。
            // 字符密度 <2.5/秒 且文本短 → 整段丢弃（不进碎段缓冲，不喂 MT）。
            if (SegMerge.lowDensity(transcriptOut.trim(), audioMs)) {
                LogBuf.log("段拒收(低密度${transcriptOut.trim().length}字/${audioMs}ms): ${transcriptOut.take(20)}")
                continue
            }
            // v0.5.5.8 A：上一行=本段入队前的队尾（必须在 addLast 之前捕获）。
            val prevLine = synchronized(recentTranscripts) { recentTranscripts.lastOrNull() }
            recentTranscripts.addLast(transcriptOut.trim())
            while (recentTranscripts.size > 2) recentTranscripts.removeFirst()
            val segId = ++segCounter
            // v0.2.9：复读折叠（B 系列断言；max_tokens 引擎截断后的出文侧兜底）
            val raw = transcriptOut.trim()
            val collapsed = AsrRepeat.collapse(raw)
            if (collapsed != raw) {
                LogBuf.log("复读折叠 raw=${raw.length}→${collapsed.length}: ${collapsed.take(20)}")
            }
            // v0.5.5 ③垃圾输入闸门：折叠后残段（"。"/"那。"/raw=207→"ini,"）不出卡片。
            val garb = GarbageGate.reject(collapsed, raw.length)
            if (garb != null) {
                LogBuf.log("段拒收(垃圾:$garb): ${collapsed.take(20)}")
                continue
            }
            val trimmed0 = collapsed
            // v0.5.5.8 A：相邻行首尾回声去重兜底（B′ 已在 VAD 侧钳制重叠，此处
            // 消掉残留：新行开头与上一行结尾 ≥2 字重叠 → 裁前缀）。在 MT 队列前
            // 裁=源文显示与译文同时受益，回声也不再喂给 MT 带偏译文。
            val trimmed = EchoTrim.trim(prevLine, trimmed0)
            if (trimmed != trimmed0)
                LogBuf.log("回声去重 -${trimmed0.length - trimmed.length}字: ${trimmed.take(20)}")
            // v0.5.5.18 碎段合并：词级碎段（<8 拉丁字符 / <4 汉字）且缓冲空 →
            // 扣住不译，与后续段合并。真机 v0.5.5.17 实证：慢语速把 "selama"
            // "siang" 切成孤立段各自付一遍 MT 固定开销，且 "si→员工" 类碎段幻觉译
            // 全部源于半词输入。合并卡=整句出卡（原文与译文同步出现，不半屏）。
            val buffered = pendText.isNotEmpty() || SegMerge.isFragment(trimmed)
            if (!buffered) {
                uiMsg { ui -> ui.onDraft(segId, trimmed, "") }   // 源文先上屏
            }
            if (buffered) {
                val base = if (pendText.isEmpty()) "" else pendText
                val merged = if (base.isEmpty()) trimmed else SegMerge.join(base, trimmed)
                if (pendText.isEmpty()) {
                    pendId = segId; pendSince = System.currentTimeMillis()
                } else {
                    // 合并进缓冲：源文行同步刷新（同一张卡渐进成形）
                    uiMsg { ui -> ui.onDraft(pendId, merged, "") }
                }
                pendText = merged
                // 够长/够老立即放行（不等下一段——下一段可能 3s 后才来）
                if (SegMerge.shouldFlush(pendText, System.currentTimeMillis() - pendSince)) {
                    LogBuf.log("碎段合并flush(${pendText.length}字): ${pendText.take(30)}")
                    emitMt(pendId, pendText, mtQ)
                    pendText = ""
                }
                continue
            }
            // 非碎段且缓冲里有旧碎段 → 已在上一步 continue 处理；走到这里=缓冲空。
            emitMt(segId, trimmed, mtQ)
        }
        // v0.5.5.18：worker 退出前放行缓冲残余（会话停止时不吞碎段——虽然 UI 多半
        // 已撤卡，纪律上不留孤儿状态）
        if (pendText.isNotEmpty()) {
            LogBuf.log("碎段合并flush(退出前): ${pendText.take(30)}")
            emitMt(pendId, pendText, mtQ)
        }
        LogBuf.log("asr worker $name 退出")
    }

    /** v0.5.5.18：终稿入 MT 队列（方向路由 + 队列满降级直出），供正常段与合并放行共用。 */
    private fun emitMt(segId: Long, text: String, mtQ: ArrayBlockingQueue<MtJob>) {
        val jobTgt = if (sessionAutoDir) AutoDir.tgtOf(text) else ""
        if (!mtQ.offer(MtJob(segId, text, jobTgt))) {
            LogBuf.log("mtQueue 满→降级直出: $text")
            lastFinalAt = System.currentTimeMillis()   // v0.5.6.6 草稿防顶替基准
            uiMsg { it.onSegment(segId, text, "（未译出）$text", true) }
        }
    }
    // ---------------- 流式 worker（v0.5.0 两段式）：PCM 窗 → partial → livePartial ----------------
    // 只写 livePartial/livePartialSeq（无锁 volatile），MT worker 空闲时取最新译草稿。
    // 段闭合时 reset stream（streamResetReq），跨段 partial 不串。
    private fun streamWorkerLoop(streamQ: ArrayBlockingQueue<FloatArray>, gen: Long) {
        // v0.5.5.16：sessionStreamId=id2zh 草稿走 ZipIdEngine（印尼语流式），
        // 否则走 bilingual zh-en StreamAsrEngine。两引擎 API 同形，选一次定终身
        //（会话级，worker 线程与会话同生命周期）。
        val useId = sessionStreamId
        var st: Any? = if (useId) ZipIdEngine.openStream() else StreamAsrEngine.openStream()
        if (st == null) { LogBuf.log("stream worker 开流失败，草稿链路关闭"); return }
        LogBuf.log("stream worker 启动 engine=${if (useId) "zip-id" else "zip-zh"}")
        var acc = FloatArray(0)
        val chunk = 1600   // 0.1s 喂一块（zipformer chunk 对齐，减少 JNI 次数）
        while (!stopFlag.get() && gen == sessionGen) {
            val win = try { streamQ.take() } catch (_: InterruptedException) { break }
            if (gen != sessionGen) break
            if (streamResetReq) {
                streamResetReq = false
                val ok = if (useId) ZipIdEngine.reset(st as ZipIdEngine.Stream)
                         else StreamAsrEngine.reset(st as StreamAsrEngine.Stream)
                if (!ok) break   // 流死→草稿链路关闭
                acc = FloatArray(0)
                livePartial = null
            }
            acc = acc + win
            var consumed = false
            while (acc.size >= chunk) {
                val part = if (useId) ZipIdEngine.feed(st as ZipIdEngine.Stream,
                        acc.copyOfRange(0, chunk)).lowercase()
                     else StreamAsrEngine.feed(st as StreamAsrEngine.Stream,
                        acc.copyOfRange(0, chunk))
                acc = acc.copyOfRange(chunk, acc.size)
                consumed = true
                // v0.5.5.4：auto 挡 CJK 闸门——zipformer(中英双语)对印尼语音频出
                // 垃圾 partial（英/乱码，无汉字），不上屏也不译；中文语音 partial
                // 含汉字正常走草稿链路。zh2id 挡行为不变（源恒中文无需滤）。
                // v0.5.5.16：id2zh 走 ZipId（源恒印尼语）同样无需滤。
                if (part.isNotBlank() && part != livePartial &&
                    (!sessionAutoDir || LangGate.cjkCount(part) >= 1)) {
                    livePartial = part
                    livePartialSeq++
                }
            }
            if (!consumed && acc.size > 0 && streamQ.isEmpty()) {
                // 语音尾巴不足一块且队列已空：把余量喂出去（partial 更及时）
                val part = if (useId) ZipIdEngine.feed(st as ZipIdEngine.Stream, acc).lowercase()
                     else StreamAsrEngine.feed(st as StreamAsrEngine.Stream, acc)
                acc = FloatArray(0)
                if (part.isNotBlank() && part != livePartial &&
                    (!sessionAutoDir || LangGate.cjkCount(part) >= 1)) {
                    livePartial = part
                    livePartialSeq++
                }
            }
        }
        LogBuf.log("stream worker 退出")
    }

    // ---------------- MT worker：取 ASR 转写 → 翻译 → 终稿上屏（v0.2.2 独立线程） ----------------
    // 独立线程后，段 N 译时段 N+1 在 ASR worker 已并行启动，MT 等待时间从端到端里消除。
    private fun mtWorkerLoop(mtQ: ArrayBlockingQueue<MtJob>, gen: Long) {
        val tgtDefault = when (direction) { "id2zh" -> "zh-CN"; "zh2id" -> "id"; else -> "zh-CN" }
        // v0.5.5 核簇绑定：boot 线程绑 MT 簇后 MtEngine.load 派生的 llama 线程已继承
        // 亲和性；这里再绑一次兜底（load 与 worker 之间线程迁移不保留 affinity，
        // 但 ggml 工作线程在 load 时创建——双保险成本 0）。v0.5.5.11：MT 簇按方向定。
        val pinned = WhisperEngine.pinCallingThread(this, cpuMtMask)
        // v0.5.5.18：pin 文案补全簇分支（v0.5.5.17 漏——全簇被误报"小核"）。
        LogBuf.log("mt worker 启动 tgt=$tgtDefault pin=${if (cpuMtMask == 0L) "off" else if (!pinned) "绑失败" else if (cpuMtMask == cpuBigMask) "大核" else if (cpuMtMask == (cpuBigMask or cpuSmallMask)) "全簇" else "小核"}")
        while (!stopFlag.get() && gen == sessionGen) {
            // v0.5.0：take→poll(200ms)。poll 空且有两段式 partial 待译 → 先译草稿
            // （终稿永远优先：只要 mtQ 有活，草稿让路）。
            val job = try { mtQ.poll(200, TimeUnit.MILLISECONDS) }
                      catch (_: InterruptedException) { return }
            if (gen != sessionGen) return
            if (job == null) {
                if (sessionUseStream && livePartialSeq > mtDraftSeq)
                    translateDraft(
                        if (sessionAutoDir) AutoDir.tgtOf(livePartial ?: "") else tgtDefault,
                        mtQ, gen)
                continue
            }
            val segId = job.segId; val trimmed = job.src
            // v0.5.5 双向自动：job 自带目标语言（AutoDir 路由）；固定方向 tgt=""→默认。
            val tgt = job.tgt.ifEmpty { tgtDefault }
            val sp = getSharedPreferences("tcy", Context.MODE_PRIVATE)
            // v0.5.1：终稿默认改按需注入（与草稿链路一致）。WMT25 术语任务+WA v0.3.1
            // 实证：只注入本段命中的术语=术语命中率最高且无干扰词条带偏；全量词典在
            // 大词典时反而污染译文。zh→id 无 few-shot，按需后 prompt 更短，
            // KV 前缀复用退化为指令前缀（c≈11）但 prefill 总量更小，净亏≈0。
            val useDict = if (sp.getBoolean("dictFull", false)) dict
                          else LocalPrompt.matchedDict(trimmed, tgt, dict)
            val prompt = LocalPrompt.withDict(trimmed, tgt, useDict)
            // 流式草稿：native piece → 缓冲 → 节流上屏（80ms）
            val draftSb = StringBuilder()
            var lastPush = 0L
            // 回调线程=mt worker 线程本身（translatePrompt 阻塞期间 native 直调），无并发，
            // 仅对 UI 推送做 80ms 节流；append 永不跳（跳了草稿就缺字）。
            // v0.2.6：改 per-call 传参——旧会话收尾时的"清 listener"不会误杀新会话的流式回调。
            val listener = MtEngine.PieceListener { piece, _ ->
                if (piece.isEmpty()) return@PieceListener
                draftSb.append(piece)
                val now = System.currentTimeMillis()
                if (now - lastPush >= 80) {
                    lastPush = now
                    val snap = draftSb.toString()
                    uiMsg { it.onDraft(segId, "", snap) }
                }
            }
            val tMt = System.currentTimeMillis()
            // v0.5.5.17：终稿按输入长度封顶 decode 预算（扩写/复读环烧不掉 20s+）
            val budget = LocalPrompt.mtTokenBudget(trimmed.length, tgt == "id")
            // v0.5.6.0：LAN MT 优先（服务端 Q8_0，decode 数倍于手机；null=本地兜底）。
            // 半路失败时 listener 已推过部分草稿，本地重跑会整段覆盖——草稿语义可接受。
            val lanOut = if (sessionLanMt)
                LanEngine.translate(prompt, budget, piece = listener) else null
            if (sessionLanMt && lanOut == null) LogBuf.log("LAN-MT 段失败→本段本地兜底")
            val lanMtPath = lanOut != null
            val out = lanOut ?: MtEngine.translatePrompt(prompt, maxTokens = budget, piece = listener)
            // v0.5.5.18 插桩：native 拆分 pre/dec=decode 前缀复用与逐token耗时，
            // skip/prompt=KV 复用命中度（skip≈prompt 全长=前缀全复用；skip=0=每段
            // 全量重灌）。真机 2.4s 固定开销定位靠这一行裁决。LAN 路径无 native 统计。
            val st = if (lanMtPath) longArrayOf(-1, -1, -1, -1, -1) else MtEngine.lastStats
            LogBuf.log("measure: mt chars=${trimmed.length} mt=${System.currentTimeMillis() - tMt}ms mt_q=${mtQ.size}" +
                " pre=${st[0]}ms dec=${st[1]}ms tok=${st[2]} skip=${st[3]}/${st[4]}" +
                if (lanMtPath) " engine=lan-mt" else "")
            if (gen != sessionGen) return
            val final_ = gateAndRetry(trimmed, out, tgt, useDict, prompt)
            if (final_ == null) {
                LogBuf.log("行结果✘ ${trimmed.take(24)}")
                val snap = synchronized(draftSb) { draftSb.toString() }
                val fb = snap.takeIf { it.isNotBlank() && LangGate.ok(trimmed, it, tgt) }
                    ?: "（未译出）$trimmed"
                lastFinalAt = System.currentTimeMillis()   // v0.5.6.6 草稿防顶替基准
                uiMsg { it.onSegment(segId, trimmed, fb, true) }
            } else {
                LogBuf.log("行结果✓ ${trimmed.take(20)}→${final_.take(20)}")
                lastFinalAt = System.currentTimeMillis()   // v0.5.6.6 草稿防顶替基准
                uiMsg { it.onSegment(segId, trimmed, final_, false) }
            }
        }
        LogBuf.log("mt worker 退出")
    }

    /**
     * v0.5.0 两段式草稿译文：译当前最新 partial（无流式回调——partial 本身短，
     * 一次性出即可，省一次节流逻辑）。闸门只做轻量 LangGate/Echo（草稿是临时的，
     * 终稿走完整 gateAndRetry）。上屏到固定 live 行（LIVE_SEG），终稿到达时 UI 移除。
     */
    private fun translateDraft(tgt: String, mtQ: ArrayBlockingQueue<MtJob>, gen: Long) {
        val partial = livePartial ?: return
        val seq = livePartialSeq
        // v0.5.5.18：草稿门槛 2→12 字符。真机 v0.5.5.17 实证：12 次草稿全部是
        // 4-12 字符碎词（每次 ~2.5s MT 固定开销全浪费，对终稿零帮助——终稿到达
        // 时 live 卡即撤）。碎词草稿还闪出"员工/所以"类误导性半译。12 字符以下
        // partial 不译（记账后退出，避免 200ms 轮询重入）；partial 增长时 seq
        // 自然递增，长过门槛后下一轮照常译。终稿侧由 SegMerge 保证输入完整。
        if (partial.isBlank() || partial.length < 12) { mtDraftSeq = seq; return }
        mtDraftSeq = seq          // 先记账：译中途来新 partial 也不回头译旧草稿
        val useDict = LocalPrompt.matchedDict(partial, tgt, dict)
        val prompt = LocalPrompt.withDict(partial, tgt, useDict)
        val t0 = System.currentTimeMillis()
        // v0.5.5.18：草稿 maxTokens 128→48（草稿=被终稿覆盖的过渡显示，够刷出
        // 一句短译文即可；扩写环烧预算的空间砍掉 2/3）。
        // v0.5.6.0：LAN 优先（草稿短，服务端一次 RTT 即出）。
        // v0.5.6.2：草稿回本地引擎——LAN 草稿与终稿共抢服务端串行队列，
        // 慢草稿晚终稿 1s 上屏覆盖（真机 mt=9597ms 草稿 +「掺杂早期翻译」定罪）。
        // 草稿只是过渡显示，本地 Q4 48 token 够快；终稿/重试仍 LAN 优先。
        // v0.5.6.6：lanDraft 开关开时草稿回 LAN（服务器 p50≈260ms vs 本地≈1s）。
        // 防顶替闸门：草稿发起时间早于最近一次终稿上屏 → 完成后丢弃（旧草稿不许
        // 再占屏）；mtWorker 单线程串行草稿/终稿，天然「同时只有一条草稿在途」。
        val tStart = System.currentTimeMillis()
        val lanDraftOut = if (sessionLanDraft) LanEngine.translate(prompt, maxTokens = 48) else null
        if (sessionLanDraft && lanDraftOut == null) LogBuf.log("LAN草稿失败→本段本地")
        val out = lanDraftOut ?: MtEngine.translatePrompt(prompt, maxTokens = 48)
        if (gen != sessionGen) return   // 译完会话已停：草稿不上屏
        if (sessionLanDraft && lastFinalAt > tStart) {
            LogBuf.log("draft 丢弃(早于最近终稿): ${partial.take(16)}")
            return
        }
        if (out.isBlank() || Echo.isEcho(partial, out) || !LangGate.ok(partial, out, tgt)) {
            LogBuf.log("draft 闸门跳过: ${partial.take(16)}→${out.take(16)}")
            return
        }
        LogBuf.log("measure: draft chars=${partial.length} mt=${System.currentTimeMillis() - t0}ms" +
            " mt_q=${mtQ.size} engine=${if (lanDraftOut != null) "lan-mt" else "local-mt"}")
        // 期间若有新 partial（seq 已超前），上屏的仍是这份旧草稿——下一轮 poll 空会
        // 立刻译新的覆盖，可接受（草稿行本来就是滚动刷新）。
        uiMsg { it.onDraft(LIVE_SEG, partial, out) }
    }

    /** 闸门链 + 一次官方采样重试（同 WA translateLocalOne）。 */
    private fun gateAndRetry(src: String, out: String, target: String,
                             dictUsed: List<Term>, prompt: String): String? {
        gateOne(src, out, target, dictUsed)?.let { return it }
        if (out.isNotBlank()) {
            LogBuf.log("本地闸门拒→采样重试: ${src.take(24)}")
            // v0.5.6.0：重试同走 LAN 优先（temp=官方采样参数）
            val retryBudget = LocalPrompt.mtTokenBudget(src.length, target == "id")
            val retry = (if (sessionLanMt)
                    LanEngine.translate(prompt, retryBudget, MtEngine.OFFICIAL_TEMP) else null)
                ?: MtEngine.translatePrompt(prompt, MtEngine.OFFICIAL_TEMP, 0L,
                    maxTokens = retryBudget)
            gateOne(src, retry, target, dictUsed)?.let {
                LogBuf.log("采样重试成功: ${src.take(24)}"); return it
            }
        }
        return null
    }

    private fun gateOne(src: String, out: String, target: String,
                        dictUsed: List<Term>): String? {
        if (out.isBlank()) return null
        if (target != "id" && LocalPrompt.parrotExamples(src, out)) {
            LogBuf.log("ECHO_REJECT(示例复读): ${out.take(40)}"); return null
        }
        InstructionEcho.hit(out)?.let {
            LogBuf.log("ECHO_REJECT(指令回显「$it」): ${out.take(40)}"); return null
        }
        val t = Dict.enforce(out, dictUsed, src, target == "id")
        if (t.isBlank() || Echo.isEcho(src, t) || !LangGate.ok(src, t, target)) return null
        return t
    }

    private inline fun uiMsg(crossinline f: (Ui) -> Unit) {
        mainH.post { ui?.let(f) }
    }

    /**
     * v0.5.5.19：用户从最近任务滑掉 app = 明确退出意图。Android 默认 task 移除后
     * service 继续存活 → AudioRecord 不释放 → 麦克风被占（录音绿点不灭、别的录音
     * app 开不了麦）。这里复用 stopSession()（置 flag → cleanup join → finally
     * rec.release() → stopSelf），与 v0.2.6 防 ANR 纪律一致，不新增释放路径。
     * 注意：仅滑掉任务触发；界面按返回键不在此列（保留后台同传设计意图）。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        LogBuf.log("onTaskRemoved：滑掉任务→停会话释放麦克风")
        if (sessionActive || bootThread != null) stopSession()
        else if (sessionWasForeground) { sessionWasForeground = false
            stopForegroundCompat(); stopSelf() }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // v0.2.2：stopSession 已经在调用前 join 了 worker；这里只做：
        //   ① 关停采集（join 兜底，理论上 stopSession 走 ACTION_STOP 路径已 join 过；走 onDestroy
        //      是 LMK 强杀或进程级异常，无 join 必要）
        //   ② 后台线程释放 VAD/ASR/MT（避免 use-after-free → 进程闪退 → LogBuf 内存日志全失）
        // 紧急落盘：进程可能随时挂，把 LogBuf 落文件留给取证（即使闪退也能拿回 measure 证据）。
        runCatching { LogBuf.dumpAndSave(this, BuildConfig.APP_VERSION) }
        runCatching { vadHandle?.free() }; vadHandle = null
        disposeExec.submit {
            runCatching { WhisperEngine.freeAsr() }   // 内部 tryAcquire 抢不到会跳过、模型留驻
            runCatching { ParaformerEngine.free() }   // v0.4.0：同款锁纪律
            runCatching { SenseVoiceEngine.free() }   // v0.5.1：同款锁纪律
            runCatching { StreamAsrEngine.free() }    // v0.5.0：同款锁纪律
            runCatching { ZipIdEngine.free() }       // v0.5.5.16：同款锁纪律
            runCatching { MtEngine.unload() }
        }
        // 给 disposeExec 1s 跑完释放，run 完即自动退出；超时就不等了，反正 worker 已 join 完。
        runCatching { disposeExec.shutdown(); disposeExec.awaitTermination(1, TimeUnit.SECONDS) }
        running = null
        super.onDestroy()
    }
}
