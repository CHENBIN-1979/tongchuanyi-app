package id.co.tongchuanyi

import android.content.Context
import android.os.Build
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * LogBuf.kt — 运行日志环形缓冲（移植 wa-translate v0.1.6 工艺，计数词改同传链路）：
 *   内存 ArrayDeque 3000 条，平时零磁盘 IO；点「导出运行日志」才落文件到 Download/。
 *   同传链路计数：段闭合/转写拒收/闸门重试/翻译成功/失败/引擎装载耗时。
 *   真机取证 = 用户装 APK → 跑会话 → 导出 → 把 txt 发回来。
 */
object LogBuf {

    private const val MAX = 3000
    private val q = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    val startedAt = System.currentTimeMillis()

    // v0.5.6.2：逐行落盘 + 启动回灌。教训=下午真机测试日志随进程重启清零
    // （导出只剩 0/3000），onDestroy 紧急落盘兜不住被系统强杀的场景。
    private var fileOut: java.io.Writer? = null

    @Synchronized
    fun attach(context: Context) {
        if (fileOut != null) return
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            val f = java.io.File(dir, "tcy-log-ring.txt")
            if (f.exists() && f.length() > 0) {
                val tail = f.readLines().takeLast(MAX)
                if (tail.isNotEmpty()) {
                    q.addAll(tail)
                    while (q.size > MAX) q.removeFirst()
                    q.addLast(fmt.format(Date()) + "  —— 回灌上次进程日志 ${tail.size} 行（跨重启保留）——")
                }
                if (f.length() > 4_000_000) {
                    // 超 4MB：用环形内容重写文件（滚动截断）
                    java.io.FileWriter(f, false).use { w ->
                        q.forEach { w.write(it); w.write("\n") }
                    }
                }
            }
            fileOut = java.io.BufferedWriter(java.io.FileWriter(f, true))
        }
    }

    private val counters = LinkedHashMap<String, Int>()
    private fun bump(k: String) { counters[k] = (counters[k] ?: 0) + 1 }

    @Synchronized
    fun log(msg: String) {
        val line = fmt.format(Date()) + "  " + msg
        q.addLast(line)
        if (q.size > MAX) q.removeFirst()
        runCatching { fileOut?.apply { write(line); write("\n"); flush() } }
        when {
            msg.startsWith("段闭合") -> bump("语音段")
            msg.startsWith("段拒收") -> bump("转写拒收")
            msg.startsWith("measure: asr") -> bump("ASR完成")
            msg.startsWith("measure: mt") -> bump("MT完成")
            msg.startsWith("行结果") -> when {
                msg.contains("✘") -> bump("翻译失败")
                else -> bump("翻译成功")
            }
            msg.startsWith("本地闸门拒→采样重试") -> bump("闸门重试")
            msg.startsWith("采样重试成功") -> bump("重试成功")
            msg.startsWith("引擎装载") -> bump("引擎装载")
            msg.startsWith("模型就绪") -> bump("模型就绪")
        }
    }

    /**
     * v0.2.2：紧急落盘（onDestroy 走）——把当前内存日志写到 app 私有外部目录，
     * 即使进程被 LMK 强杀或闪退也能拿回（走 dumpsys 备份通道或 pull 走 adb）。
     * 真机取证双保险：用户正常导出走 Download/（走系统选择器），本通道是兜底。
     */
    @Synchronized
    fun dumpAndSave(context: Context, version: String) {
        val txt = dump(context, version)
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            val f = java.io.File(dir, "tcy-log-emergency.txt")
            f.writeText(txt)
            Log.i("tongchuanyi", "LogBuf emergency dump to ${f.absolutePath} (${txt.length} bytes)")
        }
    }

    @Synchronized
    fun dump(context: Context, version: String): String {
        val sb = StringBuilder()
        sb.append("=== 同传译 运行日志 v").append(version).append(" ===\n")
        sb.append("导出时间: ").append(fmt.format(Date(System.currentTimeMillis()))).append("\n")
        sb.append("会话开始: ").append(fmt.format(Date(startedAt))).append("\n")
        sb.append("系统: Android ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(") ")
            .append(Build.MODEL).append(" / ").append(Build.HARDWARE).append('\n')
        sb.append("CPU 核数: ").append(Runtime.getRuntime().availableProcessors()).append('\n')
        val sp = context.getSharedPreferences("tcy", Context.MODE_PRIVATE)
        sb.append("配置: 方向=").append(sp.getString("direction", "id2zh"))
            .append(" MT线程=").append(sp.getInt("mtThreads", 8))   // v0.5.5.17：与 Engines 装载默认一致（0=用户显式选自动时才走 auto）
            .append(" ASR线程=").append(sp.getInt("asrThreads", 0))
            .append(" 词典=").append(sp.getString("dictText", "")?.lines()?.count { it.contains('=') })
            .append("条\n")
        // v0.2.3：选中 base 时额外显示 base 就绪态（small 场景 SPECS 已含 wspsmall）
        val modelLine = StringBuilder(ModelManager.SPECS.joinToString(" ") {
            it.id + (if (ModelManager.isReady(context, it)) "✔" else "✘")
        })
        val wspSel = ModelManager.activeWsp(context)   // v0.5.5.12：id 源挡位=small-id（回退 small）
        if (wspSel.id != "wspsmall") {
            modelLine.append(" ").append(wspSel.id).append(if (ModelManager.isReady(context, wspSel)) "✔" else "✘")
        }
        // v0.5.5.17：日志头补 zid 四件套就绪态（v0.5.5.16 遗漏——正文"模型就绪
        // zidenc"有、头行没有，排查时误以为没装）。紧凑：单行"zid✔/zid✘"。
        modelLine.append(" zid").append(if (ModelManager.zidReady(context)) "✔" else "✘")
        modelLine.append(" sv").append(if (ModelManager.svReady(context)) "✔" else "✘")
        sb.append("模型: ").append(modelLine).append('\n')
        if (counters.isNotEmpty()) {
            sb.append("小结: ").append(counters.entries.joinToString(" / ") { "${it.key}=${it.value}" }).append('\n')
        }
        sb.append("--- 日志 (").append(q.size).append("/").append(MAX).append(" 环形) ---\n")
        q.forEach { sb.append(it).append('\n') }
        return sb.toString()
    }
}
