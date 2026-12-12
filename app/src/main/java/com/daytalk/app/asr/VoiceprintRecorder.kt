package com.daytalk.app.asr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 极简 5 秒本机声纹采集器（纯本地 WAV 临时文件，提取完 CAM++ 192 维向量后立即删除原始音频）：
 * 用于「人物记忆 → 我 → 录制声纹」一站式注册机主声音。
 */
object VoiceprintRecorder {
    private const val SAMPLE_RATE = 16_000

    @SuppressLint("MissingPermission")
    suspend fun recordSampleWav(
        context: Context,
        durationSeconds: Int = 5,
        onProgress: (Float) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val totalSamples = SAMPLE_RATE * durationSeconds.coerceIn(3, 8)
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(SAMPLE_RATE / 2)

        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf * 2)
            .build()

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("麦克风初始化失败（若正在录音请先暂停监听 5 秒）")
        }

        val captured = ShortArray(totalSamples)
        var offset = 0
        try {
            recorder.startRecording()
            while (offset < totalSamples) {
                val want = minOf(1_600, totalSamples - offset)
                val n = recorder.read(captured, offset, want, AudioRecord.READ_BLOCKING)
                if (n <= 0) break
                offset += n
                onProgress((offset.toFloat() / totalSamples.toFloat()).coerceIn(0f, 1f))
            }
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }

        require(offset >= SAMPLE_RATE * 2) { "有效录音不足 2 秒，请靠近手机清晰朗读" }

        val outFile = File(context.cacheDir, "vp_enroll_${System.currentTimeMillis()}.wav")
        writeWav16kMono(outFile, captured, offset)
        outFile
    }

    private fun writeWav16kMono(file: File, samples: ShortArray, count: Int) {
        val dataBytes = count * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

        val pcmBytes = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (i in 0 until count) putShort(samples[i])
        }.array()

        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(pcmBytes)
            out.flush()
        }
    }
}

