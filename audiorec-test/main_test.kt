
package id.co.tongchuanyi
import java.io.File
class TmpCtx(private val dir: File) : android.content.Context() {
    override fun getExternalFilesDir(type: String?): java.io.File = dir
}
fun main(args: Array<String>) {
    val dir = File(args[0])
    // 1. open 写头
    AudioRec.open(TmpCtx(dir))
    val f = dir.listFiles { x: File -> x.name.startsWith("tcy-audio-") }!!.first()
    check(f.length() == 44L) { "open 后应只有 44 字节头，实际 ${'$'}{f.length()}" }
    check(String(f.readBytes().copyOfRange(0, 4)) == "RIFF")
    // 2. 追加两段：偏移标注
    val seg1 = FloatArray(16000) { 0.5f }          // 1s
    val seg2 = FloatArray(8000) { -0.25f }         // 0.5s
    val t1 = AudioRec.appendSegment(seg1)
    val t2 = AudioRec.appendSegment(seg2)
    check(t1 == " wav=0.0s") { "t1=${'$'}t1" }
    check(t2 == " wav=1.0s") { "t2=${'$'}t2" }
    check(f.length() == 44L + 32000 + 16000) { "PCM 字节数错 ${'$'}{f.length()}" }
    // 3. PCM16 编码抽查（0.5f -> 16383 LE, -0.25f -> -8191 LE）
    val b = f.readBytes()
    val s0 = (b[44].toInt() and 0xFF) or ((b[45].toInt() and 0xFF) shl 8)
    check(s0 == 16383) { "seg1 首样本=${'$'}s0 应为 16383" }
    val p = 44 + 32000
    val s1 = ((b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)).toShort()
    check(s1.toInt() == -8192 || s1.toInt() == -8191) { "seg2 首样本=${'$'}s1" }
    // 4. close 回填头部 size
    AudioRec.close()
    val h = f.readBytes()
    val riff = (h[4].toInt() and 0xFF) or ((h[5].toInt() and 0xFF) shl 8) or
        ((h[6].toInt() and 0xFF) shl 16) or ((h[7].toInt() and 0xFF) shl 24)
    val data = (h[40].toInt() and 0xFF) or ((h[41].toInt() and 0xFF) shl 8) or
        ((h[42].toInt() and 0xFF) shl 16) or ((h[43].toInt() and 0xFF) shl 24)
    check(data == 48000) { "data size=${'$'}data 应为 48000" }
    check(riff == 44 + 48000 - 8) { "RIFF size=${'$'}riff" }
    // 5. latest 可取
    check(AudioRec.latest(TmpCtx(dir)) != null)
    // 6. 旧录音轮换：开 6 次只剩 4 份
    repeat(5) { Thread.sleep(1100); AudioRec.open(TmpCtx(dir)); AudioRec.close() }
    val n = dir.listFiles { x: File -> x.name.startsWith("tcy-audio-") }!!.size
    println("rotation n=" + n); check(n == 4) { "轮换后应剩 4 份，实际 " + n }
    println("AUDIOREC TESTS PASSED")
}
