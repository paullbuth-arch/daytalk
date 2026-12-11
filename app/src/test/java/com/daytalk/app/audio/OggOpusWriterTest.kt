package com.daytalk.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class OggOpusWriterTest {

    @Test
    fun writesValidRfc7845PagesWithCrcAndEosTrim() {
        val baos = ByteArrayOutputStream()
        // 构造模拟 Android MediaCodec AOPUSHDR 封装壳的 CSD-0
        val rawOpusHead = ByteArray(19).apply {
            "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
            this[8] = 1
            this[9] = 1
            this[10] = (312 and 0xFF).toByte()
            this[11] = ((312 ushr 8) and 0xFF).toByte()
            // 16000 LE
            this[12] = (16000 and 0xFF).toByte()
            this[13] = ((16000 ushr 8) and 0xFF).toByte()
        }
        val wrappedCsd = "AOPUSHDR".toByteArray(Charsets.US_ASCII) + ByteArray(8) + rawOpusHead

        OggOpusWriter(baos, inputSampleRate = 16_000, channels = 1, serialNumber = 0x12345678).use { writer ->
            writer.writeHeaders(wrappedCsd)
            // TOC 0x48 -> config=9 (SILK 20ms = 960 @ 48kHz), 1 frame
            val pkt20ms = byteArrayOf(0x48.toByte(), 0x11, 0x22, 0x33)
            repeat(60) { writer.writeOpusPacket(pkt20ms) } // 60 * 20ms = 1.2s (57,600 @ 48kHz)
            // 实际输入 18,400 samples @ 16kHz = 55,200 @ 48kHz -> EOS granule 应裁至 312 + 55,200 = 55,512
            writer.finish(totalInputSamples = 18_400L)
        }

        val data = baos.toByteArray()
        val pages = parseOggPages(data)
        assertTrue("Expected >= 4 Ogg pages (BOS, Tags, Audio, EOS), got ${pages.size}", pages.size >= 4)

        // 验证每页魔数、页序与 CRC32
        pages.forEachIndexed { idx, p ->
            assertEquals("OggS", p.magic)
            assertEquals(idx, p.seq)
            assertEquals(0x12345678, p.serial)
            assertEquals("Page $idx CRC mismatch", p.computedCrc, p.storedCrc)
        }

        // Page 0: BOS + OpusHead
        assertEquals(0x02, pages[0].headerType)
        assertEquals(0L, pages[0].granule)
        assertTrue(String(pages[0].payload, 0, 8, Charsets.US_ASCII) == "OpusHead")

        // Page 1: OpusTags
        assertEquals(0x00, pages[1].headerType)
        assertTrue(String(pages[1].payload, 0, 8, Charsets.US_ASCII) == "OpusTags")

        // Last page: EOS + 精确裁剪后的 granule = 312 + 55200 = 55512
        val last = pages.last()
        assertEquals(0x04, last.headerType)
        assertEquals(55_512L, last.granule)
    }

    @Test
    fun calculatesRfc6716PacketDurationsCorrectly() {
        // config=9 (SILK 20ms=960), c=0 (1 frame) -> 960
        assertEquals(960L, OggOpusWriter.opusPacketSamples48k(byteArrayOf((9 shl 3).toByte())))
        // config=10 (SILK 40ms=1920), c=1 (2 frames) -> 3840
        assertEquals(3840L, OggOpusWriter.opusPacketSamples48k(byteArrayOf(((10 shl 3) or 1).toByte())))
        // config=16 (CELT 2.5ms=120), c=3 (M=4 frames) -> 480
        assertEquals(480L, OggOpusWriter.opusPacketSamples48k(byteArrayOf(((16 shl 3) or 3).toByte(), 4)))
    }

    private data class ParsedPage(
        val magic: String,
        val headerType: Int,
        val granule: Long,
        val serial: Int,
        val seq: Int,
        val storedCrc: Int,
        val computedCrc: Int,
        val payload: ByteArray,
    )

    private fun parseOggPages(bytes: ByteArray): List<ParsedPage> {
        val out = mutableListOf<ParsedPage>()
        var offset = 0
        while (offset + 27 <= bytes.size) {
            val magic = String(bytes, offset, 4, Charsets.US_ASCII)
            val headerType = bytes[offset + 5].toInt() and 0xFF
            val bb = ByteBuffer.wrap(bytes, offset, bytes.size - offset).slice().order(ByteOrder.LITTLE_ENDIAN)
            val granule = bb.getLong(6)
            val serial = bb.getInt(14)
            val seq = bb.getInt(18)
            val storedCrc = bb.getInt(22)
            val segCount = bytes[offset + 26].toInt() and 0xFF
            var bodyLen = 0
            for (i in 0 until segCount) {
                bodyLen += bytes[offset + 27 + i].toInt() and 0xFF
            }
            val pageLen = 27 + segCount + bodyLen
            val pageCopy = bytes.copyOfRange(offset, offset + pageLen)
            pageCopy[22] = 0; pageCopy[23] = 0; pageCopy[24] = 0; pageCopy[25] = 0
            val computedCrc = OggOpusWriter.oggCrc32(pageCopy)
            val payload = bytes.copyOfRange(offset + 27 + segCount, offset + pageLen)
            out.add(ParsedPage(magic, headerType, granule, serial, seq, storedCrc, computedCrc, payload))
            offset += pageLen
        }
        return out
    }
}
