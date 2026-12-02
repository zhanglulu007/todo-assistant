package com.todoassistant.data.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * Pure JVM helper building the standard 44-byte RIFF/WAVE header for
 * 16,000 Hz, 1-channel (mono), 16-bit signed little-endian PCM audio.
 */
object WavHeaderWriter {
    const val HEADER_SIZE_BYTES = 44
    const val SAMPLE_RATE_HZ = 16_000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val BYTE_RATE = SAMPLE_RATE_HZ * CHANNELS * (BITS_PER_SAMPLE / 8)
    const val BLOCK_ALIGN = CHANNELS * (BITS_PER_SAMPLE / 8)

    fun buildHeader(pcmDataSizeBytes: Int): ByteArray {
        val safeDataSize = pcmDataSizeBytes.coerceAtLeast(0)
        val riffChunkSize = 36 + safeDataSize
        val buf = ByteBuffer.allocate(HEADER_SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('R'.code.toByte())
        buf.put('I'.code.toByte())
        buf.put('F'.code.toByte())
        buf.put('F'.code.toByte())
        buf.putInt(riffChunkSize)
        buf.put('W'.code.toByte())
        buf.put('A'.code.toByte())
        buf.put('V'.code.toByte())
        buf.put('E'.code.toByte())
        buf.put('f'.code.toByte())
        buf.put('m'.code.toByte())
        buf.put('t'.code.toByte())
        buf.put(' '.code.toByte())
        buf.putInt(16) // PCM fmt subchunk size
        buf.putShort(1.toShort()) // AudioFormat = 1 (PCM)
        buf.putShort(CHANNELS.toShort())
        buf.putInt(SAMPLE_RATE_HZ)
        buf.putInt(BYTE_RATE)
        buf.putShort(BLOCK_ALIGN.toShort())
        buf.putShort(BITS_PER_SAMPLE.toShort())
        buf.put('d'.code.toByte())
        buf.put('a'.code.toByte())
        buf.put('t'.code.toByte())
        buf.put('a'.code.toByte())
        buf.putInt(safeDataSize)
        return buf.array()
    }
}

/**
 * Records 16kHz 16-bit Mono PCM directly into a temp `.wav` file under `context.cacheDir`
 * with valid 44-byte RIFF/WAVE header, live amplitude metering, and 120s / 8 MiB guard.
 */
@Singleton
class WavVoiceRecorder @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _elapsedSeconds = MutableStateFlow(0)
    val elapsedSeconds: StateFlow<Int> = _elapsedSeconds.asStateFlow()

    private val activeFlag = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private var currentFile: File? = null
    private var totalPcmBytesWritten: Int = 0
    private var lastStartedAtMs: Long = 0L

    fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        onAutoStop: ((File) -> Unit)? = null,
    ): Result<File> {
        if (!hasRecordAudioPermission()) {
            return Result.failure(SecurityException("未授予麦克风录音权限"))
        }
        if (!activeFlag.compareAndSet(false, true)) {
            val existing = currentFile
            return if (existing != null) Result.success(existing) else Result.failure(IllegalStateException("正在录音中"))
        }

        val minBuf = AudioRecord.getMinBufferSize(
            WavHeaderWriter.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            activeFlag.set(false)
            return Result.failure(IllegalStateException("设备不支持 16kHz 单声道 PCM 录音"))
        }
        val bufferBytes = maxOf(minBuf * 2, 4096)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                WavHeaderWriter.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            )
        } catch (t: Throwable) {
            activeFlag.set(false)
            return Result.failure(t)
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            activeFlag.set(false)
            return Result.failure(IllegalStateException("麦克风初始化失败"))
        }

        val outFile = File(context.cacheDir, "ai_voice_${System.currentTimeMillis()}.wav")
        currentFile = outFile
        audioRecord = record
        totalPcmBytesWritten = 0
        _elapsedSeconds.value = 0
        _amplitude.value = 0f
        _isRecording.value = true

        try {
            record.startRecording()
        } catch (t: Throwable) {
            runCatching { record.release() }
            audioRecord = null
            currentFile = null
            activeFlag.set(false)
            _isRecording.value = false
            return Result.failure(t)
        }

        val startMs = System.currentTimeMillis()
        lastStartedAtMs = startMs
        recordingJob = scope.launch(Dispatchers.IO) {
            var hitAutoLimit = false
            var heardSpeech = false
            var silenceStartMs = 0L
            try {
                BufferedOutputStream(FileOutputStream(outFile)).use { bos ->
                    bos.write(WavHeaderWriter.buildHeader(0))
                    val shortBuf = ShortArray(bufferBytes / 2)
                    val byteBuf = ByteArray(bufferBytes)

                    while (isActive && activeFlag.get()) {
                        val readSamples = record.read(shortBuf, 0, shortBuf.size)
                        if (readSamples > 0) {
                            var sumSq = 0.0
                            var byteIdx = 0
                            for (i in 0 until readSamples) {
                                val sample = shortBuf[i].toInt()
                                sumSq += sample.toDouble() * sample.toDouble()
                                byteBuf[byteIdx++] = (sample and 0xFF).toByte()
                                byteBuf[byteIdx++] = ((sample shr 8) and 0xFF).toByte()
                            }
                            val remainingCap = MAX_PCM_BYTES - totalPcmBytesWritten
                            val toWrite = minOf(byteIdx, remainingCap)
                            if (toWrite > 0) {
                                bos.write(byteBuf, 0, toWrite)
                                totalPcmBytesWritten += toWrite
                            }

                            val rms = sqrt(sumSq / readSamples.toDouble())
                            val normalized = ((rms / 12_000.0).toFloat()).coerceIn(0f, 1f)
                            _amplitude.value = normalized

                            val nowMs = System.currentTimeMillis()
                            val elapsedMs = nowMs - startMs
                            val elapsedSec = (elapsedMs / 1_000L).toInt()
                            _elapsedSeconds.value = elapsedSec.coerceAtMost(MAX_DURATION_SECONDS)

                            // 02 §10: VAD silence auto-stop after 1.5s continuous silence following speech
                            if (normalized >= VAD_SPEECH_THRESHOLD) {
                                heardSpeech = true
                                silenceStartMs = 0L
                            } else if (heardSpeech && normalized < VAD_SILENCE_THRESHOLD) {
                                if (silenceStartMs == 0L) {
                                    silenceStartMs = nowMs
                                } else if (elapsedMs >= MIN_DURATION_MS && (nowMs - silenceStartMs) >= VAD_SILENCE_STOP_MS) {
                                    hitAutoLimit = true
                                    activeFlag.set(false)
                                    break
                                }
                            }

                            if (elapsedSec >= MAX_DURATION_SECONDS || totalPcmBytesWritten >= MAX_PCM_BYTES) {
                                hitAutoLimit = true
                                activeFlag.set(false)
                                break
                            }
                        } else if (readSamples < 0) {
                            break
                        }
                    }
                    bos.flush()
                }
            } finally {
                runCatching {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                }
                runCatching { record.release() }
                if (audioRecord === record) {
                    audioRecord = null
                }
                if (outFile.exists()) {
                    finalizeWavHeader(outFile, totalPcmBytesWritten)
                }
                activeFlag.set(false)
                _isRecording.value = false
                _amplitude.value = 0f
            }

            if (hitAutoLimit && outFile.exists()) {
                withContext(Dispatchers.Main) {
                    onAutoStop?.invoke(outFile)
                }
            }
        }

        return Result.success(outFile)
    }

    suspend fun stop(): File? {
        activeFlag.set(false)
        val job = recordingJob
        recordingJob = null
        if (job != null) {
            job.join()
        }
        val file = currentFile
        currentFile = null
        _isRecording.value = false
        _amplitude.value = 0f
        val durationMs = System.currentTimeMillis() - lastStartedAtMs
        if (durationMs < MIN_DURATION_MS) {
            runCatching { file?.delete() }
            return null
        }
        return file?.takeIf { it.isFile && it.length() > WavHeaderWriter.HEADER_SIZE_BYTES }
    }

    fun cancel() {
        activeFlag.set(false)
        recordingJob?.cancel()
        recordingJob = null
        val rec = audioRecord
        audioRecord = null
        runCatching {
            if (rec != null && rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
            }
        }
        runCatching { rec?.release() }
        val file = currentFile
        currentFile = null
        if (file != null) {
            runCatching { file.delete() }
        }
        _isRecording.value = false
        _amplitude.value = 0f
        _elapsedSeconds.value = 0
    }

    private fun finalizeWavHeader(file: File, pcmBytes: Int) {
        runCatching {
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(0L)
                raf.write(WavHeaderWriter.buildHeader(pcmBytes))
            }
        }
    }

    companion object {
        const val MAX_DURATION_SECONDS = 120
        const val MIN_DURATION_MS = 600L
        const val VAD_SILENCE_STOP_MS = 1_500L
        const val VAD_SPEECH_THRESHOLD = 0.045f
        const val VAD_SILENCE_THRESHOLD = 0.025f
        // 120s * 16,000 Hz * 2 bytes/sample = 3,840,000 bytes (< 8 MiB limit)
        const val MAX_PCM_BYTES = MAX_DURATION_SECONDS * WavHeaderWriter.BYTE_RATE
    }
}
