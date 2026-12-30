package id.co.tongchuanyi

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

/**
 * LanSmoke — debug-only 局域网客户端冒烟（v0.5.6.0，TcySmoke 同纪律）。
 * /data/local/tmp/tcy-lan-smoke 存在时后台执行；host 从
 * files/smoke-lan-host.txt 读（harness 写 10.0.2.2=模拟器看宿主机）。
 *   L-A/B /health 探测 8092/8093
 *   L-C transcribe(smoke-zid-f32.raw 印尼语音) → 非空且含拉丁字母
 *   L-D translate(id2zh 一句) → 含汉字（含 reasoning_effort=none 回归锚点）
 *   L-E 负向：不可达 host(192.0.2.1) transcribe → null 且快速返回（回落契约）
 * 收尾 SMOKE-LAN PASS/FAIL（logcat tag tongchuanyi）。
 */
object LanSmoke {
    private const val FLAG = "/data/local/tmp/tcy-lan-smoke"
    private const val TAG = "tongchuanyi"

    fun maybeRun(context: Context) {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable || !File(FLAG).exists()) return
        Executors.newSingleThreadExecutor().execute {
            var pass = true
            try {
                val host = File(context.filesDir, "smoke-lan-host.txt")
                    .readText().trim()
                Log.i(TAG, "LAN-SMOKE host=$host")
                LogBuf.log("LAN-SMOKE host=$host")
                LanEngine.configure(host)
                val asrOk = LanEngine.probe(LanEngine.ASR_PORT, 3000)
                val mtOk = LanEngine.probe(LanEngine.MT_PORT, 3000)
                Log.i(TAG, "L-A asr-health=$asrOk L-B mt-health=$mtOk")
                if (!asrOk || !mtOk) pass = false

                if (asrOk) {
                    val raw = File(context.filesDir, "smoke-zid-f32.raw").readBytes()
                    val pcm = FloatArray(raw.size / 4) {
                        java.nio.ByteBuffer.wrap(raw, it * 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).float
                    }
                    val t0 = System.currentTimeMillis()
                    val text = LanEngine.transcribe(pcm, "id", "", pcm.size * 1000L / 16000)
                    val ms = System.currentTimeMillis() - t0
                    val okC = text != null && text.isNotBlank() &&
                        text.any { it in 'a'..'z' || it in 'A'..'Z' }
                    Log.i(TAG, "L-C transcribe ${ms}ms ok=$okC text=\"${text?.take(80)}\"")
                    if (!okC) pass = false
                }

                if (mtOk) {
                    val t0 = System.currentTimeMillis()
                    val zh = LanEngine.translate(
                        "Terjemahkan kalimat bahasa Indonesia berikutnya ke bahasa Mandarin.\n\n" +
                        "Contoh: \"Bak limbah penuh\" -> \"废料池满了\"\n\n" +
                        "Selamat pagi semua, hari ini kita mulai shift jam tujuh.", 64)
                    val ms = System.currentTimeMillis() - t0
                    // !startsWith("null")=回归锚点：SSE 首帧 content:null 被 optString
                    // 转成字符串 "null" 的真机 bug（v0.5.6.0 68/68 行中招）
                    val okD = zh != null && zh.any { it.code in 0x4E00..0x9FFF } &&
                        !zh.startsWith("null")
                    Log.i(TAG, "L-D translate ${ms}ms ok=$okD text=\"$zh\"")
                    if (!okD) pass = false   // content 恒空=reasoning_effort 失效，必查
                }

                // L-E 回落契约：不可达 host → 快速 null（connect 超时 2s 内）
                LanEngine.configure("192.0.2.1")
                val t1 = System.currentTimeMillis()
                val neg = LanEngine.transcribe(ShortArray(1600).let { s ->
                    FloatArray(1600) { s[it] / 32768f } }, "id", "", 100)
                val negMs = System.currentTimeMillis() - t1
                val okE = neg == null && negMs < 6000
                Log.i(TAG, "L-E unreachable=${if (neg == null) "null" else "NOT-NULL"} ${negMs}ms ok=$okE")
                if (!okE) pass = false
                // L-F AudioRec 真机集成：外部存储开录→写测试音频→close→验头/尺寸
                val raw = File(context.filesDir, "smoke-zid-f32.raw")
                if (raw.exists()) {
                    AudioRec.open(context)
                    val fa = FloatArray(raw.length().toInt() / 4)
                    java.nio.ByteBuffer.wrap(raw.readBytes())
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .asFloatBuffer().get(fa)
                    AudioRec.appendSegment(fa)
                    AudioRec.close()
                    val bytes = AudioRec.latest(context)?.readBytes()
                    val okF = bytes != null && bytes.size == 44 + fa.size * 2 &&
                        String(bytes.copyOfRange(0, 4)) == "RIFF" &&
                        String(bytes.copyOfRange(8, 12)) == "WAVE" &&
                        String(bytes.copyOfRange(36, 40)) == "data" &&
                        (((bytes[40].toInt() and 0xFF) or
                                ((bytes[41].toInt() and 0xFF) shl 8) or
                                ((bytes[42].toInt() and 0xFF) shl 16) or
                                ((bytes[43].toInt() and 0xFF) shl 24)) == fa.size * 2)
                    Log.i(TAG, "L-F audiorec ok=$okF size=${bytes?.size} exp=${44 + fa.size * 2}")
                    if (!okF) pass = false
                } else Log.i(TAG, "L-F audiorec skip (no raw)")
                // L-G Opus 上行链路（v0.5.6.4）：编码 8.6s 噪声音频→POST /asr→应得印尼文
                if (raw.exists()) {
                    OpusEnc.init(context.cacheDir)
                    val fa2 = FloatArray(raw.length().toInt() / 4)
                    java.nio.ByteBuffer.wrap(raw.readBytes())
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .asFloatBuffer().get(fa2)
                    val te = System.currentTimeMillis()
                    val opus = OpusEnc.encode(fa2)
                    val encMs = System.currentTimeMillis() - te
                    val okG: Boolean
                    var gTxt = ""
                    if (opus == null) {
                        okG = false
                    } else {
                        val tf = java.io.File(context.cacheDir, "lg.ogg")
                        tf.writeBytes(opus)
                        val bnd = "lgsmoke"
                        val body = ("--$bnd\r\nContent-Disposition: form-data; " +
                            "name=\"file\"; filename=\"lg.ogg\"\r\n" +
                            "Content-Type: audio/ogg\r\n\r\n").toByteArray() + opus +
                            ("\r\n--$bnd\r\nContent-Disposition: form-data; " +
                            "name=\"language\"\r\n\r\nid\r\n--$bnd--\r\n").toByteArray()
                        val conn = java.net.URL("http://$host:${LanEngine.ASR_PORT}/asr")
                            .openConnection() as java.net.HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.connectTimeout = 3000
                        conn.readTimeout = 30000
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type",
                            "multipart/form-data; boundary=$bnd")
                        conn.outputStream.use { it.write(body) }
                        val code = conn.responseCode
                        val rj = if (code == 200)
                            org.json.JSONObject(conn.inputStream.bufferedReader().readText())
                        else null
                        gTxt = rj?.optString("text", "")?.take(40) ?: "http$code"
                        okG = rj != null && gTxt.any { it in 'a'..'z' }
                        conn.disconnect()
                        tf.delete()
                    }
                    Log.i(TAG, "L-G opus ok=$okG enc=${encMs}ms bytes=${opus?.size} " +
                        "wav等价=${raw.length()} text=\"$gTxt\"")
                    if (!okG) pass = false
                }
                // L-H 语言探针（v0.5.6.5，zh2id 忽略印尼段的判据链路）：
                // 中文音频应判 zh、印尼音频应判 id。缺 smoke-zh-f32.raw 时跳过。
                // L-E 把 host 改去了不可达地址，先恢复（L-G 用的是裸 URL 不受影响）。
                LanEngine.configure(host)
                val zhRaw = File(context.filesDir, "smoke-zh-f32.raw")
                if (zhRaw.exists() && raw.exists()) {
                    val fz = zhRaw.readBytes()
                    val fzp = FloatArray(fz.size / 4) {
                        java.nio.ByteBuffer.wrap(fz, it * 4, 4)
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN).float
                    }
                    val idBytes = raw.readBytes()
                    val idp = FloatArray(idBytes.size / 4) {
                        java.nio.ByteBuffer.wrap(idBytes, it * 4, 4)
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN).float
                    }
                    val tp = System.currentTimeMillis()
                    val detZh = LanEngine.detectLanguage(fzp)
                    val detId = LanEngine.detectLanguage(idp)
                    val okH = detZh == "zh" && detId == "id"
                    Log.i(TAG, "L-H lid ok=$okH zh->$detZh id->$detId " +
                        "${System.currentTimeMillis() - tp}ms")
                    if (!okH) pass = false
                    // L-I 语言字段（v0.5.6.7 间隙幻听白名单闸判据链路）：
                    // transcribeOut(auto) 应带出 zh/id 的 language+prob。
                    val oZ = LanEngine.transcribeOut(fzp, "auto", null, fzp.size * 1000L / 16000)
                    val oI = LanEngine.transcribeOut(idp, "auto", null, idp.size * 1000L / 16000)
                    val okI = oZ?.lang == "zh" && oI?.lang == "id"
                    Log.i(TAG, "L-I asr-lang ok=$okI zh->${oZ?.lang}(${oZ?.prob}) " +
                        "id->${oI?.lang}(${oI?.prob})")
                    if (!okI) pass = false
                } else Log.i(TAG, "L-H lid skip (no zh raw)")
            } catch (t: Throwable) {
                Log.i(TAG, "LAN-SMOKE exception: $t"); pass = false
            }
            Log.i(TAG, if (pass) "SMOKE-LAN PASS" else "SMOKE-LAN FAIL")
            LogBuf.log(if (pass) "SMOKE-LAN PASS" else "SMOKE-LAN FAIL")
        }
    }
}
