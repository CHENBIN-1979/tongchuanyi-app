package id.co.tongchuanyi

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * PCM→Opus(Ogg 容器) 上行压缩（v0.5.6.4）
 * 定罪：平板 Wi-Fi 上行实测 ~50KB/s，8s WAV=256KB 上传 4–5s（真机 ASR p50=5092ms，
 * 服务端只花 0.65s；Tailscale 直连无中继）。Opus 32kbps=1/8（8s→32KB），
 * 服务端 faster-whisper(av) 解码 ogg/opus 已实测逐字一致；whisper 训练数据
 * 本就是压缩音频，识别质量无感。
 * 为何手工 Ogg mux 而非 MediaMuxer：模拟器实测 MediaMuxer MP4 addTrack(opus)
 * 抛 "Failed to add the track"（AOSP 长期怪癖）；Ogg 结构简单（页+CRC），
 * 完全自控。纪律：任何失败返回 null=调用方回落 WAV（同 LAN 回落纪律，只 log 一次）。
 */
object OpusEnc {

    @Volatile private var codecName: String? = null
    @Volatile private var probed = false
    @Volatile private var loggedFail = false
    @Volatile private var cacheDir: File? = null

    fun init(dir: File) {
        if (cacheDir == null) cacheDir = dir
    }

    private fun findEncoder(): String? {
        if (!probed) {
            probed = true
            runCatching {
                for (ci in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                    if (ci.isEncoder &&
                        ci.supportedTypes.any { it.equals("audio/opus", true) }) {
                        codecName = ci.name
                        break
                    }
                }
            }
        }
        return codecName
    }

    // ---------- Ogg mux ----------
    private val CRC_TABLE = IntArray(256) { n ->
        var c = n shl 24
        repeat(8) {
            c = if (c and 0x80000000.toInt() != 0)
                (c shl 1) xor 0x04c11db7 else c shl 1
        }
        c
    }

    private fun oggCrc(data: ByteArray): Int {
        var crc = 0
        for (b in data) crc = (crc shl 8) xor
            CRC_TABLE[((crc ushr 24) and 0xFF) xor (b.toInt() and 0xFF)]
        return crc
    }

    private fun le32(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
    }

    private fun le64(out: ByteArrayOutputStream, v: Long) {
        le32(out, (v and 0xFFFFFFFFL).toInt())
        le32(out, ((v shr 32) and 0xFFFFFFFFL).toInt())
    }

    /** 一页装一组 ≤255 字节的包（语音 32kbps=80B/20ms 帧，恒满足）。 */
    private fun oggPage(out: ByteArrayOutputStream, serial: Int, seq: Int,
                        granule: Long, headerType: Int, packets: List<ByteArray>) {
        require(packets.isNotEmpty() && packets.size <= 255)
        require(packets.all { it.size <= 255 })
        val page = ByteArrayOutputStream(27 + packets.sumOf { it.size })
        page.write("OggS".toByteArray())
        page.write(0)                       // version
        page.write(headerType)
        le64(page, granule)
        le32(page, serial)
        le32(page, seq)
        le32(page, 0)                       // crc 占位
        page.write(packets.size)
        packets.forEach { page.write(it.size) }
        packets.forEach { page.write(it) }
        val bytes = page.toByteArray()
        val crc = oggCrc(bytes)
        bytes[22] = (crc and 0xFF).toByte()
        bytes[23] = ((crc shr 8) and 0xFF).toByte()
        bytes[24] = ((crc shr 16) and 0xFF).toByte()
        bytes[25] = ((crc shr 24) and 0xFF).toByte()
        out.write(bytes)
    }

    /** pcm=16k mono float[-1,1] → Ogg Opus 字节；null=编码失败（调用方回落 WAV）。 */
    fun encode(pcm: FloatArray, bitrate: Int = 32_000): ByteArray? {
        val name = findEncoder() ?: return null
        if (cacheDir == null) return null
        if (pcm.size < 160) return null   // <10ms 不值得编
        var codec: MediaCodec? = null
        return try {
            val pb = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                var v = (pcm[i] * 32767.0f).toInt()
                if (v > 32767) v = 32767
                if (v < -32768) v = -32768
                pb[i * 2] = (v and 0xFF).toByte()
                pb[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            val fmt = MediaFormat.createAudioFormat("audio/opus", 16000, 1)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
            codec = MediaCodec.createByCodecName(name)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val packets = ArrayList<ByteArray>()
            var inputDone = false
            var eosOut = false
            var off = 0
            val t0 = System.currentTimeMillis()
            while (!eosOut) {
                if (System.currentTimeMillis() - t0 > 15_000) error("encode timeout")
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = codec.getInputBuffer(ii)!!
                        val n = ib.capacity().coerceAtMost(pb.size - off)
                        ib.position(0)
                        ib.put(pb, off, n)
                        off += n
                        var flags = 0
                        if (off >= pb.size) flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        codec.queueInputBuffer(ii, 0, n,
                            off * 1_000_000L / 32000L, flags)
                        if (flags != 0) inputDone = true
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    if (info.size > 0 &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val ob = codec.getOutputBuffer(oi)!!
                        val one = ByteArray(info.size)
                        ob.position(info.offset)
                        ob.get(one, 0, info.size)
                        packets.add(one)
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                        eosOut = true
                }
            }
            if (packets.isEmpty()) error("no opus packets")
            if (packets.any { it.size > 255 }) error("packet>255 not supported")
            // Ogg 装配：OpusHead + OpusTags + 音频页（granule 按 48k 计，960/20ms 帧）
            val out = ByteArrayOutputStream(pcm.size / 4)
            val serial = ((pcm.size * 2654435761L) and 0x7FFFFFFFL).toInt()
            val head = ByteArrayOutputStream(19)
            head.write("OpusHead".toByteArray())
            head.write(1); head.write(1)               // version, channels
            // 布局：pre-skip LE16 @10、input_rate LE32 @12、gain LE16 @16、map @18
            head.write(312 and 0xFF); head.write((312 shr 8) and 0xFF)
            le32(head, 16000)
            head.write(0); head.write(0)
            head.write(0)
            oggPage(out, serial, 0, 0L, 0x02, listOf(head.toByteArray()))
            val tags = ByteArrayOutputStream()
            tags.write("OpusTags".toByteArray())
            le32(tags, 3); tags.write("tcy".toByteArray()); le32(tags, 0)
            oggPage(out, serial, 1, 0L, 0x00, listOf(tags.toByteArray()))
            var seq = 2
            var granule = 0L
            var i = 0
            while (i < packets.size) {
                val batch = packets.subList(i, minOf(i + 40, packets.size))
                granule += 960L * batch.size
                val last = i + batch.size >= packets.size
                oggPage(out, serial, seq++, granule,
                    if (last) 0x04 else 0x00, batch)
                i += batch.size
            }
            out.toByteArray()
        } catch (t: Throwable) {
            if (!loggedFail) {
                loggedFail = true
                LogBuf.log("Opus 编码失败→回落 WAV 上传: $t")
            }
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }
}
