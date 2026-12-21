package id.co.tongchuanyi

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话录音取证（v0.5.6.3）
 * 目的 = 录音与日志一起回传：每条 measure: asr 行带 wav=<起始秒> 标注，
 * 任何一行译文都能从 WAV 里切出原始音频来听 → 音频↔识别↔译文↔耗时四方对照，
 * 「听不准还是译不准」不再靠猜。
 * 纪律：VAD 段 PCM 本就在内存（就是发识别的那份），本类只顺手写盘，零额外采集。
 * WAV=PCM16LE 16k 单声道；头部 size 先写 0xFFFFFFFF（流式惯例，播放器可播），
 * close 时回填；超 30 分钟（57.6MB）自动停录并记日志。
 */
object AudioRec {

    private const val MAX_BYTES = 30L * 60 * 32000   // 30min PCM16 mono 16k
    @Volatile private var raf: RandomAccessFile? = null
    private var pcmBytes = 0L
    private var capLogged = false
    private var name = ""

    private fun lep(v: Long): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())

    private fun le16(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    @Synchronized
    fun open(context: Context) {
        close()
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            // 总数含当前=最多 4 份：先删到 3 再新建（drop(4) 会留 5 份——单测定罪）
            dir.listFiles { f: File ->
                f.name.startsWith("tcy-audio-") && f.name.endsWith(".wav")
            }?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach {
                runCatching { it.delete() }
            }
            name = "tcy-audio-" +
                SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".wav"
            val f = File(dir, name)
            val r = RandomAccessFile(f, "rw")
            r.setLength(0)
            // WAV 头严格 44 字节：fmt 字段宽度 2/2/4/4/2/2（JVM 单测曾定罪全写 4 字节=52）
            r.writeBytes("RIFF"); r.write(lep(-1L))
            r.writeBytes("WAVE")
            r.writeBytes("fmt "); r.write(lep(16))
            r.write(le16(1)); r.write(le16(1))
            r.write(lep(16000)); r.write(lep(32000))
            r.write(le16(2)); r.write(le16(16))
            r.writeBytes("data"); r.write(lep(-1L))
            r.seek(44)
            raf = r; pcmBytes = 0; capLogged = false
            LogBuf.log("REC 录音开始 $name")
        }
    }

    /** 返回 " wav=<起始秒>" 标注（拼进 measure 行）；未开录/封顶返回带原因串。 */
    @Synchronized
    fun appendSegment(pcm: FloatArray): String {
        val r = raf ?: return ""
        if (pcmBytes >= MAX_BYTES) {
            if (!capLogged) { capLogged = true; LogBuf.log("REC 达 30min 上限，停止录音") }
            return " wav=cap"
        }
        val offSec = pcmBytes / 32000.0
        runCatching {
            val buf = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                var v = (pcm[i] * 32767.0f).toInt()
                if (v > 32767) v = 32767
                if (v < -32768) v = -32768
                buf[i * 2] = (v and 0xFF).toByte()
                buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            r.write(buf)
            pcmBytes += buf.size
        }
        return String.format(Locale.US, " wav=%.1fs", offSec)
    }

    @Synchronized
    fun close() {
        val r = raf ?: return
        raf = null
        runCatching {
            // WAV 规范：RIFF size=整文件-8=36+PCM；data size=PCM（JVM 单测定罪曾写反）
            r.seek(4); r.write(lep(36 + pcmBytes))
            r.seek(40); r.write(lep(pcmBytes))
            r.close()
        }
        LogBuf.log("REC 录音结束 ${(pcmBytes / 32000)}s $name")
        pcmBytes = 0
    }

    /** 导出通道用：当前/最近一份录音文件。 */
    fun latest(context: Context): File? {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return dir.listFiles { f: File ->
            f.name.startsWith("tcy-audio-") && f.name.endsWith(".wav") && f.length() > 44
        }?.maxByOrNull { it.lastModified() }
    }
}
