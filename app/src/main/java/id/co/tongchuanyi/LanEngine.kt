package id.co.tongchuanyi

import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * LanEngine — v0.5.6.0 局域网模式客户端（PC/RTX3060 上的 tcy-asr/tcy-mt）。
 *
 * 服务端（同一台 PC，经 Tailscale/LAN 可达）：
 *   ASR  http://<host>:8092  POST /asr multipart(file=16k mono WAV, language, prompt)
 *                              → {"text","language","took_ms",...}
 *   MT   http://<host>:8093  POST /v1/chat/completions（OpenAI 兼容，SSE 流式）
 *
 * 纪律：
 *   - 零第三方依赖（HttpURLConnection + org.json，同工程 HTTP 纪律）。
 *   - 熔断器：连续 2 次失败 → 该服务冷却 30s（期间直接走本地引擎），冷却到期
 *     下一段自然半开重试。失败判定=连接/超时/非 200/解析失败；服务端正常返回
 *     空文本 ≠ 失败（真静音）。
 *   - 会话级开关由 SimulService 在 startSession 探测后固化（sessionLanAsr/
 *     sessionLanMt），worker 内不读 SP——同 sessionUsePf 跨会话污染纪律。
 */
object LanEngine {

    private const val TAG = "tongchuanyi"
    const val ASR_PORT = 8092
    const val MT_PORT = 8093
    private const val FAIL_LIMIT = 2
    private const val COOL_MS = 30_000L

    @Volatile var host: String = ""
    @Volatile private var asrFails = 0
    @Volatile private var asrCoolUntil = 0L
    @Volatile private var mtFails = 0
    @Volatile private var mtCoolUntil = 0L

    fun configure(host: String) {
        this.host = host.trim()
        asrFails = 0; asrCoolUntil = 0L; mtFails = 0; mtCoolUntil = 0L
    }

    fun asrAvailable(): Boolean =
        host.isNotEmpty() && System.currentTimeMillis() >= asrCoolUntil
    fun mtAvailable(): Boolean =
        host.isNotEmpty() && System.currentTimeMillis() >= mtCoolUntil

    /** 会话开始探测：GET /health。失败=该服务本会话不启用（不影响本地链路）。 */
    fun probe(port: Int, timeoutMs: Int = 1500): Boolean {
        if (host.isEmpty()) return false
        return try {
            val c = URL("http://$host:$port/health").openConnection() as HttpURLConnection
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            val ok = c.responseCode == 200
            c.disconnect()
            ok
        } catch (t: Throwable) {
            Log.i(TAG, "LAN probe :$port 失败: $t"); false
        }
    }

    private fun FloatArray.toWavBytes(): ByteArray {
        val n = size
        val out = ByteArrayOutputStream(44 + n * 2)
        fun str(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun u32(v: Int) { out.write(v and 0xFF); out.write(v shr 8 and 0xFF); out.write(v shr 16 and 0xFF); out.write(v shr 24 and 0xFF) }
        fun u16(v: Int) { out.write(v and 0xFF); out.write(v shr 8 and 0xFF) }
        str("RIFF"); u32(36 + n * 2); str("WAVEfmt "); u32(16)
        u16(1); u16(1); u32(16000); u32(32000); u16(2); u16(16)
        str("data"); u32(n * 2)
        for (f in this) {
            val v = (if (f > 1f) 1f else if (f < -1f) -1f else f)
            u16((v * 32767f).toInt())
        }
        return out.toByteArray()
    }

    // ---------------- ASR ----------------
    /** 返回 null=传输失败（调用方回退本地）；""=服务端判无内容。 */
    // v0.5.6.7：/asr 响应里 language/language_prob 一并带出（间隙幻听语言白名单闸用）。
    // 单独建类型而不是塞全局 volatile：asr worker 有多个，volatile 会串台。
    data class AsrOut(val text: String, val lang: String, val prob: Double)

    fun transcribeOut(pcm: FloatArray, lang: String, prompt: String?, audioMs: Long): AsrOut? {
        if (!asrAvailable()) return null
        var conn: HttpURLConnection? = null
        return try {
            // v0.5.6.4：Opus 压缩优先（1/8 上行），编码失败回落 WAV
            val opus = OpusEnc.encode(pcm)
            val audio = opus ?: pcm.toWavBytes()
            val fname = if (opus != null) "seg.ogg" else "seg.wav"
            val ctype = if (opus != null) "audio/ogg" else "audio/wav"
            val boundary = "tcy-" + System.nanoTime()
            conn = URL("http://$host:$ASR_PORT/asr").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 2000
            conn.readTimeout = (4000 + audioMs).toInt().coerceIn(5000, 30_000)
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.outputStream.use { os: OutputStream ->
                wform(os, boundary, "language", if (lang == "auto") "" else lang)
                wform(os, boundary, "prompt", prompt ?: "")
                os.write(("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; " +
                        "filename=\"$fname\"\r\nContent-Type: $ctype\r\n\r\n").toByteArray())
                os.write(audio)
                os.write("\r\n".toByteArray())
                os.write(("--$boundary--\r\n").toByteArray())
            }
            if (conn.responseCode != 200) throw java.io.IOException("http ${conn.responseCode}")
            val body = conn.bodyText()
            val jo = JSONObject(body)
            asrFails = 0
            AsrOut(jo.optString("text", ""), jo.optString("language", ""),
                jo.optDouble("language_prob", 0.0))
        } catch (t: Throwable) {
            asrFails++
            if (asrFails >= FAIL_LIMIT && asrCoolUntil < System.currentTimeMillis()) {
                asrCoolUntil = System.currentTimeMillis() + COOL_MS
                LogBuf.log("LAN-ASR 连续${asrFails}次失败→本地兜底 ${COOL_MS / 1000}s（半开自动重试）")
            }
            Log.i(TAG, "LAN-ASR 失败 #$asrFails: $t")
            null
        } finally { runCatching { conn?.disconnect() } }
    }

    /** 兼容旧签名（冒烟/不关心语言的调用方）。 */
    fun transcribe(pcm: FloatArray, lang: String, prompt: String?, audioMs: Long): String? =
        transcribeOut(pcm, lang, prompt, audioMs)?.text

    /** v0.5.6.5 语言探针（zh2id 忽略印尼语段）：返回服务器 auto 判定的 ISO 语言码；
     *  null=失败（fail-open，调用方不丢段）。辅助链路：不计熔断计数，失败绝不拖累主 ASR。 */
    fun detectLanguage(pcm: FloatArray): String? {
        if (!asrAvailable()) return null
        var conn: HttpURLConnection? = null
        return try {
            val opus = OpusEnc.encode(pcm)
            val audio = opus ?: pcm.toWavBytes()
            val fname = if (opus != null) "lid.ogg" else "lid.wav"
            val ctype = if (opus != null) "audio/ogg" else "audio/wav"
            val boundary = "tcy-l" + System.nanoTime()
            conn = URL("http://$host:$ASR_PORT/asr").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 1500
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.outputStream.use { os: OutputStream ->
                wform(os, boundary, "language", "")
                wform(os, boundary, "prompt", "")
                os.write(("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; " +
                        "filename=\"$fname\"\r\nContent-Type: $ctype\r\n\r\n").toByteArray())
                os.write(audio)
                os.write("\r\n".toByteArray())
                os.write(("--$boundary--\r\n").toByteArray())
            }
            if (conn.responseCode != 200) null
            else JSONObject(conn.bodyText()).optString("language", "").ifEmpty { null }
        } catch (t: Throwable) {
            Log.i(TAG, "LID 探针失败: $t")
            null
        } finally { runCatching { conn?.disconnect() } }
    }

    // ---------------- MT ----------------
    /** 返回 null=传输失败（调用方回退 MtEngine）；piece 语义同 MtEngine.PieceListener。 */
    fun translate(prompt: String, maxTokens: Int, temp: Float = 0f,
                  piece: MtEngine.PieceListener? = null): String? {
        if (!mtAvailable()) return null
        var conn: HttpURLConnection? = null
        return try {
            val reqBody = JSONObject()
                .put("model", "tcy-mt")
                .put("messages", org.json.JSONArray().put(
                    JSONObject().put("role", "user").put("content", prompt)))
                .put("max_tokens", maxTokens)
                .put("temperature", temp.toDouble())
                // Index-Translate-2B 是推理模型：不禁思考则 reasoning_content 吃满
                // 预算、content 恒空（实测 2026-12-21）。手机端 native 会剥思考 token，
                // llama-server 不剥——思考必须在请求侧关。
                .put("reasoning_effort", "none")
                .put("stream", true)
                .toString().toByteArray()
            conn = URL("http://$host:$MT_PORT/v1/chat/completions").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 2000
            conn.readTimeout = 15_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(reqBody) }
            if (conn.responseCode != 200) throw java.io.IOException("http ${conn.responseCode}")
            val sb = StringBuilder()
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { rd ->
                while (true) {
                    val line = rd.readLine() ?: break
                    if (!line.startsWith("data: ")) continue
                    val payload = line.substring(6).trim()
                    if (payload == "[DONE]") break
                    // llama-server 流式首帧 delta={"role":"assistant","content":null}，
                    // 而 Android org.json optString 会把 JSONNULL 转成字符串 "null"
                    // ——真机 68/68 行译文带 "null" 前缀的根因（2026-12-21）。
                    val d = JSONObject(payload)
                        .optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("delta")
                    val delta = if (d == null || d.isNull("content")) ""
                        else d.optString("content", "")
                    if (delta.isNotEmpty()) { sb.append(delta); piece?.onPiece(delta, false) }
                }
            }
            piece?.onPiece("", true)
            mtFails = 0
            sb.toString()
        } catch (t: Throwable) {
            mtFails++
            if (mtFails >= FAIL_LIMIT && mtCoolUntil < System.currentTimeMillis()) {
                mtCoolUntil = System.currentTimeMillis() + COOL_MS
                LogBuf.log("LAN-MT 连续${mtFails}次失败→本地兜底 ${COOL_MS / 1000}s（半开自动重试）")
            }
            Log.i(TAG, "LAN-MT 失败 #$mtFails: $t")
            null
        } finally { runCatching { conn?.disconnect() } }
    }

    // ---------------- 小工具 ----------------
    private fun wform(os: OutputStream, boundary: String, name: String, value: String) {
        os.write(("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n" +
                "$value\r\n").toByteArray(Charsets.UTF_8))
    }

    private fun HttpURLConnection.bodyText(): String =
        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { it.readText() }
}
