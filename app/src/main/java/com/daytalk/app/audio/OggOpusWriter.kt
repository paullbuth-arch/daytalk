package com.daytalk.app.audio

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import kotlin.random.Random

/**
 * 纯 Kotlin 实现 RFC 7845 OggOpus 封装器，彻底绕开 Android 原生 MediaMuxer(MUXER_OUTPUT_OGG)
 * 在部分机型上的 Native SIGSEGV 崩溃问题。
 *
 * 规范要点：
 * - 页 0 (BOS): 19 字节 OpusHead（支持自动剥离 Android MediaCodec 的 AOPUSHDR 封装壳）
 * - 页 1: OpusTags（Vendor = "DayTalk"）
 * - 音频页：按 RFC 6716 TOC 字节精确计算 48 kHz granule position，每 ~1s（48,000 samples）刷盘一次
 * - 末页 (EOS): 精确写入 preSkip + totalInputSamples48k 以裁掉编码器尾部填充
 */
class OggOpusWriter(
    private val out: OutputStream,
    private val inputSampleRate: Int = 16_000,
    private val channels: Int = 1,
    private val preSkip48k: Int = DEFAULT_PRE_SKIP_48K,
    private val serialNumber: Int = Random.nextInt(),
    private val vendor: String = "DayTalk",
) : Closeable {

    private var pageSequence = 0
    private var headersWritten = false
    private var closed = false
    private var granulePos48k: Long = 0L
    private var pageSamples48k: Long = 0L
    private var effectivePreSkip48k: Int = preSkip48k

    private val pendingPackets = ArrayList<ByteArray>(64)
    private var pendingLacingCount = 0

    /**
     * 可选：传入 MediaCodec 输出的 CSD-0，自动提取标准 19 字节 OpusHead 与 preSkip。
     */
    fun writeHeaders(csd0: ByteArray? = null) {
        if (headersWritten) return
        val opusHead = parseOrBuildOpusHead(csd0)
        effectivePreSkip48k = ((opusHead[10].toInt() and 0xFF) or ((opusHead[11].toInt() and 0xFF) shl 8))
        writeSinglePacketPage(
            packet = opusHead,
            headerType = FLAG_BOS,
            granulePosition = 0L,
        )
        writeSinglePacketPage(
            packet = buildOpusTags(vendor),
            headerType = 0,
            granulePosition = 0L,
        )
        headersWritten = true
    }

    fun writeOpusPacket(packet: ByteArray) {
        check(!closed) { "OggOpusWriter already closed" }
        if (!headersWritten) writeHeaders(null)
        if (packet.isEmpty()) return

        val lacingNeeded = (packet.size / 255) + 1
        // 单页最多 255 个 lacing segment；若即将超限先刷出当前页
        if (pendingPackets.isNotEmpty() && pendingLacingCount + lacingNeeded > MAX_SEGMENTS_PER_PAGE) {
            flushAudioPage(isEos = false, overrideGranule = null)
        }

        val packetSamples48k = opusPacketSamples48k(packet)
        pendingPackets.add(packet)
        pendingLacingCount += lacingNeeded
        granulePos48k += packetSamples48k
        pageSamples48k += packetSamples48k

        if (pageSamples48k >= FLUSH_INTERVAL_SAMPLES_48K) {
            flushAudioPage(isEos = false, overrideGranule = null)
        }
    }

    /**
     * 结束流并写出 EOS 页。
     * @param totalInputSamples 实际喂给编码器的原始输入采样数（按 inputSampleRate 计），用于精确裁剪末尾填充。
     */
    fun finish(totalInputSamples: Long = -1L) {
        if (closed) return
        if (!headersWritten) writeHeaders(null)
        val eosGranule = if (totalInputSamples >= 0L) {
            val scaled48k = (totalInputSamples * 48_000L) / inputSampleRate
            val target = effectivePreSkip48k.toLong() + scaled48k
            if (granulePos48k > 0L) minOf(granulePos48k, target) else target
        } else {
            granulePos48k
        }
        flushAudioPage(isEos = true, overrideGranule = eosGranule)
        out.flush()
        closed = true
    }

    override fun close() {
        if (!closed) {
            finish(-1L)
        }
    }

    private fun flushAudioPage(isEos: Boolean, overrideGranule: Long?) {
        if (pendingPackets.isEmpty() && !isEos) return
        val headerType = if (isEos) FLAG_EOS else 0
        val granule = overrideGranule ?: granulePos48k
        writePage(
            packets = pendingPackets,
            headerType = headerType,
            granulePosition = granule,
        )
        pendingPackets.clear()
        pendingLacingCount = 0
        pageSamples48k = 0L
    }

    private fun writeSinglePacketPage(packet: ByteArray, headerType: Int, granulePosition: Long) {
        writePage(listOf(packet), headerType, granulePosition)
    }

    private fun writePage(packets: List<ByteArray>, headerType: Int, granulePosition: Long) {
        val lacing = ByteArrayOutputStream(64)
        var bodyLen = 0
        for (pkt in packets) {
            var rem = pkt.size
            while (rem >= 255) {
                lacing.write(255)
                rem -= 255
            }
            lacing.write(rem)
            bodyLen += pkt.size
        }
        val lacingBytes = lacing.toByteArray()
        check(lacingBytes.size <= MAX_SEGMENTS_PER_PAGE) {
            "Ogg page segment count ${lacingBytes.size} exceeds 255"
        }

        val totalSize = 27 + lacingBytes.size + bodyLen
        val page = ByteArray(totalSize)
        page[0] = 'O'.code.toByte()
        page[1] = 'g'.code.toByte()
        page[2] = 'g'.code.toByte()
        page[3] = 'S'.code.toByte()
        page[4] = 0 // stream_structure_version
        page[5] = headerType.toByte()
        writeLe64(page, 6, granulePosition)
        writeLe32(page, 14, serialNumber)
        writeLe32(page, 18, pageSequence++)
        // 22..25 CRC 占位为 0
        page[26] = lacingBytes.size.toByte()
        System.arraycopy(lacingBytes, 0, page, 27, lacingBytes.size)

        var cursor = 27 + lacingBytes.size
        for (pkt in packets) {
            System.arraycopy(pkt, 0, page, cursor, pkt.size)
            cursor += pkt.size
        }

        val crc = oggCrc32(page)
        writeLe32(page, 22, crc)
        out.write(page)
    }

    private fun parseOrBuildOpusHead(csd0: ByteArray?): ByteArray {
        if (csd0 != null) {
            // 直接是标准 19B OpusHead
            if (csd0.size >= 19 && matchesAscii(csd0, 0, "OpusHead")) {
                return csd0.copyOfRange(0, 19)
            }
            // Android MediaCodec 常见壳：AOPUSHDR(8B) + size(8B LE) + OpusHead(19B)
            val idx = indexOfAscii(csd0, "OpusHead")
            if (idx >= 0 && idx + 19 <= csd0.size) {
                return csd0.copyOfRange(idx, idx + 19)
            }
        }
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1 // Opus version
        head[9] = channels.toByte()
        writeLe16(head, 10, preSkip48k)
        writeLe32(head, 12, inputSampleRate)
        writeLe16(head, 16, 0) // output gain 0 dB
        head[18] = 0 // channel mapping family 0 (mono/stereo)
        return head
    }

    private fun buildOpusTags(vendorName: String): ByteArray {
        val vBytes = vendorName.toByteArray(Charsets.UTF_8)
        val tags = ByteArray(8 + 4 + vBytes.size + 4)
        "OpusTags".toByteArray(Charsets.US_ASCII).copyInto(tags, 0)
        writeLe32(tags, 8, vBytes.size)
        vBytes.copyInto(tags, 12)
        writeLe32(tags, 12 + vBytes.size, 0) // 0 user comments
        return tags
    }

    companion object {
        const val DEFAULT_PRE_SKIP_48K = 312 // 6.5ms @ 48 kHz
        private const val FLAG_BOS = 0x02
        private const val FLAG_EOS = 0x04
        private const val MAX_SEGMENTS_PER_PAGE = 255
        private const val FLUSH_INTERVAL_SAMPLES_48K = 48_000L // ~1s 一页

        /**
         * 按 RFC 6716 §3.1/§3.2 从 Opus TOC 字节计算单包 48 kHz 采样数。
         */
        fun opusPacketSamples48k(packet: ByteArray): Long {
            if (packet.isEmpty()) return 0L
            val toc = packet[0].toInt() and 0xFF
            val config = toc ushr 3
            val samplesPerFrame = when {
                config < 12 -> when (config and 0x03) {
                    0 -> 480L   // 10 ms
                    1 -> 960L   // 20 ms
                    2 -> 1920L  // 40 ms
                    else -> 2880L // 60 ms
                }
                config < 16 -> if ((config and 0x01) == 0) 480L else 960L
                else -> when (config and 0x03) {
                    0 -> 120L   // 2.5 ms
                    1 -> 240L   // 5 ms
                    2 -> 480L   // 10 ms
                    else -> 960L // 20 ms
                }
            }
            val frameCount = when (toc and 0x03) {
                0 -> 1
                1, 2 -> 2
                else -> if (packet.size >= 2) (packet[1].toInt() and 0x3F).coerceAtLeast(1) else 1
            }
            return samplesPerFrame * frameCount
        }

        private val CRC_TABLE: IntArray = IntArray(256).apply {
            for (i in 0 until 256) {
                var r = i shl 24
                for (bit in 0 until 8) {
                    r = if ((r and Int.MIN_VALUE) != 0) {
                        (r shl 1) xor 0x04C11DB7
                    } else {
                        r shl 1
                    }
                }
                this[i] = r
            }
        }

        /**
         * Ogg 标准非反转 CRC32（多项式 0x04C11DB7，初值 0，无末异或）。
         */
        fun oggCrc32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
            var crc = 0
            for (i in offset until offset + length) {
                val idx = ((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF
                crc = (crc shl 8) xor CRC_TABLE[idx]
            }
            return crc
        }

        private fun matchesAscii(buf: ByteArray, offset: Int, ascii: String): Boolean {
            if (offset + ascii.length > buf.size) return false
            for (i in ascii.indices) {
                if ((buf[offset + i].toInt() and 0xFF) != ascii[i].code) return false
            }
            return true
        }

        private fun indexOfAscii(buf: ByteArray, ascii: String): Int {
            val limit = buf.size - ascii.length
            for (i in 0..limit) {
                if (matchesAscii(buf, i, ascii)) return i
            }
            return -1
        }

        private fun writeLe16(buf: ByteArray, pos: Int, value: Int) {
            buf[pos] = (value and 0xFF).toByte()
            buf[pos + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        private fun writeLe32(buf: ByteArray, pos: Int, value: Int) {
            buf[pos] = (value and 0xFF).toByte()
            buf[pos + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[pos + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[pos + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        private fun writeLe64(buf: ByteArray, pos: Int, value: Long) {
            for (i in 0 until 8) {
                buf[pos + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
            }
        }
    }
}
