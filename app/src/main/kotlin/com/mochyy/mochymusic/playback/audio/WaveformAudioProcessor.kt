package com.mochyy.mochymusic.playback.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

@UnstableApi
class WaveformAudioProcessor(
    private val scope: CoroutineScope,
    private val barCount: Int = 16,
    private val updateIntervalMs: Long = 50,
) : AudioProcessor {

    private var sampleRate = 0
    private var channelCount = 0
    private var encoding = C.ENCODING_INVALID
    private var pendingFormat = AudioProcessor.AudioFormat.NOT_SET

    private var outputBuffer: ByteBuffer = EMPTY_BUFFER
    private var buffer: ByteBuffer = EMPTY_BUFFER
    private var inputEnded = false

    @Volatile
    var enabled: Boolean = false

    // FFT-like frequency bands using simple IIR filters
    private val bandFilters = DoubleArray(barCount * 2) // real + imag for simple DFT bins
    private val bandLevels = FloatArray(barCount)
    private var lastUpdateMs: Long = 0

    // smoothing
    private val attack = 0.3f
    private val decay = 0.7f

    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        pendingFormat = inputAudioFormat
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) {
            outputBuffer = EMPTY_BUFFER
            return
        }

        if (enabled && sampleRate > 0 && channelCount > 0) {
            processWaveform(inputBuffer)
        }

        val out = replaceOutputBuffer(inputBuffer.remaining())
        out.put(inputBuffer)
        out.flip()
    }

    private fun processWaveform(inputBuffer: ByteBuffer) {
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)

        val frameCount = inputBuffer.remaining() / 2 / channelCount
        val basePosition = inputBuffer.position()

        // Compute energy in frequency bands using simple Goertzel-like filters
        // We'll use a set of bandpass filters at different center frequencies
        val bandEnergies = DoubleArray(barCount)
        val freqResolution = sampleRate.toDouble() / 2 / barCount

        repeat(frameCount) { frameIndex ->
            repeat(channelCount) { channelIndex ->
                val sampleIndex = basePosition + (frameIndex * channelCount + channelIndex) * 2
                val sampleValue = inputBuffer.getShort(sampleIndex).toDouble() / 32768.0 // normalize to [-1, 1]

                // Apply bandpass filters for each band
                for (band in 0 until barCount) {
                    val centerFreq = (band + 0.5) * freqResolution
                    val omega = 2.0 * Math.PI * centerFreq / sampleRate
                    val cosOmega = Math.cos(omega)
                    val coeff = 2.0 * cosOmega

                    val realIdx = band * 2
                    val imagIdx = band * 2 + 1

                    // Goertzel algorithm step
                    val s = sampleValue + coeff * bandFilters[realIdx] - bandFilters[imagIdx]
                    bandFilters[imagIdx] = bandFilters[realIdx]
                    bandFilters[realIdx] = s

                    val power = bandFilters[realIdx] * bandFilters[realIdx] + bandFilters[imagIdx] * bandFilters[imagIdx]
                    bandEnergies[band] += power
                }
            }
        }

        val totalFrames = (frameCount * channelCount).toDouble()
        if (totalFrames > 0) {
            val now = System.currentTimeMillis()
            if (now - lastUpdateMs >= updateIntervalMs) {
                lastUpdateMs = now

                for (band in 0 until barCount) {
                    val rms = sqrt(bandEnergies[band] / totalFrames).toFloat()
                    val targetLevel = (rms * 2.5f).coerceIn(0f, 1f) // scale factor

                    // Smoothing
                    bandLevels[band] = if (targetLevel > bandLevels[band]) {
                        bandLevels[band] * attack + targetLevel * (1f - attack)
                    } else {
                        bandLevels[band] * decay + targetLevel * (1f - decay)
                    }
                }

                // Emit to channel (non-blocking)
                scope.launch {
                    waveformChannel.trySend(bandLevels.copyOf())
                }
            }
        }
    }

    private val waveformChannel = Channel<FloatArray>(1)

    /** Observe the latest waveform levels (0..1 per bar) */
    fun observeWaveform() = waveformChannel.receiveAsFlow()

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val output = outputBuffer
        outputBuffer = EMPTY_BUFFER
        return output
    }

    override fun isEnded(): Boolean = inputEnded && outputBuffer === EMPTY_BUFFER

    @Deprecated("Deprecated in AudioProcessor")
    override fun flush() {
        outputBuffer = EMPTY_BUFFER
        inputEnded = false
        if (pendingFormat != AudioProcessor.AudioFormat.NOT_SET) {
            sampleRate = pendingFormat.sampleRate
            channelCount = pendingFormat.channelCount
            encoding = pendingFormat.encoding
            // Reset filters
            bandFilters.fill(0.0)
        }
    }

    @Deprecated("Deprecated in AudioProcessor")
    override fun reset() {
        pendingFormat = AudioProcessor.AudioFormat.NOT_SET
        flush()
        sampleRate = 0
        channelCount = 0
        encoding = C.ENCODING_INVALID
        bandFilters.fill(0.0)
        bandLevels.fill(0f)
    }

    private fun replaceOutputBuffer(size: Int): ByteBuffer {
        if (buffer.capacity() < size) {
            buffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        } else {
            buffer.clear()
        }
        outputBuffer = buffer
        return buffer
    }

    companion object {
        private val EMPTY_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    }
}