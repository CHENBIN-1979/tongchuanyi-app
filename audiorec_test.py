# -*- coding: utf-8 -*-
# AudioRec JVM 单测：桩掉 Context/LogBuf，验 WAV 头、PCM16 编码、偏移标注、封顶、close 回填
import subprocess, os, shutil, json, sys

D = os.path.dirname(os.path.abspath(__file__))
SRC = "/home/chenbin/.hermes/workspace/simul-translate/app/src/main/java/id/co/tongchuanyi"
OUT = os.path.join(D, "audiorec-test")
shutil.rmtree(OUT, ignore_errors=True)
os.makedirs(OUT)

stub = '''
package android.content
open class Context {
    open fun getExternalFilesDir(type: String?): java.io.File? = null
    open val filesDir: java.io.File get() = java.io.File("/tmp")
}
'''
logbuf_stub = '''
package id.co.tongchuanyi
object LogBuf {
    val lines = mutableListOf<String>()
    fun log(msg: String) { lines.add(msg) }
}
'''
main = '''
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
'''
open(os.path.join(OUT, "stub_ctx.kt"), "w").write(stub)
open(os.path.join(OUT, "stub_logbuf.kt"), "w").write(logbuf_stub)
shutil.copy(os.path.join(SRC, "AudioRec.kt"), OUT)
open(os.path.join(OUT, "main_test.kt"), "w").write(main)

KDIR = "/home/chenbin/.gradle/caches/modules-2/files-2.1"
def jar(pat):
    import glob
    return sorted(glob.glob(os.path.join(KDIR, pat)))[-1]
KC = jar("org.jetbrains.kotlin/kotlin-compiler-embeddable/1.9.24/*/kotlin-compiler-embeddable-1.9.24.jar")
STD = jar("org.jetbrains.kotlin/kotlin-stdlib/1.9.24/*/kotlin-stdlib-1.9.24.jar")
TROVE = jar("org.jetbrains.intellij.deps/trove4j/*/*/trove4j-*.jar")
ANN = jar("org.jetbrains/annotations/13.0/*/annotations-13.0.jar")

wd = os.path.join(OUT, "wd"); os.makedirs(wd)
r = subprocess.run(["java", "-cp", f"{KC}:{STD}:{TROVE}:{ANN}",
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-nowarn", "-no-reflect", "-no-stdlib", "-cp", f"{STD}:{ANN}",
                    "stub_ctx.kt", "stub_logbuf.kt",
                    "AudioRec.kt", "main_test.kt", "-d", "out"],
                   cwd=OUT, capture_output=True, text=True, timeout=600)
if r.returncode != 0:
    print(r.stderr[-3000:]); sys.exit(1)
r2 = subprocess.run(["java", "-cp", f"{os.path.join(OUT,'out')}:{STD}:{ANN}",
                     "id.co.tongchuanyi.Main_testKt", wd],
                    capture_output=True, text=True, timeout=120)
print(r2.stdout.strip() or r2.stderr[-2000:])
sys.exit(r2.returncode)
