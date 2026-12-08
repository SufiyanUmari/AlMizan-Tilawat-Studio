package com.almizan.tilawatstudio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import kotlin.math.*

data class StudioParams(
    var eqEnabled: Boolean = true,
    var eqGains: FloatArray = floatArrayOf(-4f, 2.5f, -2f, 0f, 3.5f, -1.5f, 3f),
    var revEnabled: Boolean = true,
    var revDecay: Float = 4.8f,
    var revPreDelayMs: Float = 62f,
    var revWidth: Float = 1.45f,
    var revDampHz: Float = 4500f,
    var revMix: Float = 0.52f,
    var echoEnabled: Boolean = true,
    var echoDelayMs: Float = 380f,
    var echoFeedback: Float = 0.28f,
    var echoMix: Float = 0.16f,
    var masterGain: Float = 1.05f,
    var bypassAll: Boolean = false
)

class TilawatDspEngine {
    val sampleRate = 44100
    private var pcmLeft = FloatArray(0)
    private var pcmRight = FloatArray(0)
    @Volatile var totalFrames = 0
    @Volatile var currentFrame = 0
    @Volatile var isPlaying = false
    @Volatile var isLooping = false

    val params = StudioParams()
    private var playbackThread: Thread? = null
    private var audioTrack: AudioTrack? = null

    private val eqFreqs = floatArrayOf(60f, 150f, 400f, 1000f, 2500f, 6000f, 12000f)
    private val b0 = FloatArray(7); private val b1 = FloatArray(7); private val b2 = FloatArray(7)
    private val a1 = FloatArray(7); private val a2 = FloatArray(7)
    private val z1L = FloatArray(7); private val z2L = FloatArray(7)
    private val z1R = FloatArray(7); private val z2R = FloatArray(7)

    // Upgraded 12-Comb (6 Left + 6 Right) Grand Masjid Dome Reverb Tank
    private val combDelaysL = intArrayOf(1557, 1817, 2099, 2357, 2683, 3011)
    private val combDelaysR = intArrayOf(1613, 1879, 2153, 2417, 2749, 3083)
    private val combBufL = Array(6) { FloatArray(combDelaysL[it]) }
    private val combBufR = Array(6) { FloatArray(combDelaysR[it]) }
    private val combIdxL = IntArray(6); private val combIdxR = IntArray(6)
    private val combLpL = FloatArray(6); private val combLpR = FloatArray(6)

    // 3-Stage Schroeder Allpass Diffusers for Silky Smooth Tail
    private val apDelays = intArrayOf(347, 179, 89)
    private val apBufL = Array(3) { FloatArray(apDelays[it]) }
    private val apBufR = Array(3) { FloatArray(apDelays[it]) }
    private val apIdxL = IntArray(3); private val apIdxR = IntArray(3)

    private val preDelayBuf = FloatArray(sampleRate)
    private var preDelayIdx = 0

    // Stereo Ping-Pong Echo Buffers
    private val echoBufL = FloatArray((sampleRate * 1.5f).toInt())
    private val echoBufR = FloatArray((sampleRate * 1.5f).toInt())
    private var echoIdx = 0

    init {
        updateEqCoefficients()
    }

    fun loadStereoPcm(left: FloatArray, right: FloatArray) {
        stop()
        pcmLeft = left
        pcmRight = right
        totalFrames = min(left.size, right.size)
        currentFrame = 0
        clearDspBuffers()
    }

    fun updateEqCoefficients() {
        for (i in 0 until 7) {
            val f0 = eqFreqs[i]
            val gainDb = if (params.eqEnabled) params.eqGains[i] else 0f
            val A = 10.0.pow(gainDb / 40.0).toFloat()
            val w0 = (2.0 * PI * f0 / sampleRate).toFloat()
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val q = if (i == 0 || i == 6) 0.75f else 1.4f
            val alpha = sinW0 / (2f * q)

            val b0Raw: Float; val b1Raw: Float; val b2Raw: Float
            val a0Raw: Float; val a1Raw: Float; val a2Raw: Float

            if (i == 0) {
                val sqA = 2f * sqrt(A) * alpha
                b0Raw = A * ((A + 1f) - (A - 1f) * cosW0 + sqA)
                b1Raw = 2f * A * ((A - 1f) - (A + 1f) * cosW0)
                b2Raw = A * ((A + 1f) - (A - 1f) * cosW0 - sqA)
                a0Raw = (A + 1f) + (A - 1f) * cosW0 + sqA
                a1Raw = -2f * ((A - 1f) + (A + 1f) * cosW0)
                a2Raw = (A + 1f) + (A - 1f) * cosW0 - sqA
            } else if (i == 6) {
                val sqA = 2f * sqrt(A) * alpha
                b0Raw = A * ((A + 1f) + (A - 1f) * cosW0 + sqA)
                b1Raw = -2f * A * ((A - 1f) + (A + 1f) * cosW0)
                b2Raw = A * ((A + 1f) + (A - 1f) * cosW0 - sqA)
                a0Raw = (A + 1f) - (A - 1f) * cosW0 + sqA
                a1Raw = 2f * ((A - 1f) - (A + 1f) * cosW0)
                a2Raw = (A + 1f) - (A - 1f) * cosW0 - sqA
            } else {
                b0Raw = 1f + alpha * A
                b1Raw = -2f * cosW0
                b2Raw = 1f - alpha * A
                a0Raw = 1f + alpha / A
                a1Raw = -2f * cosW0
                a2Raw = 1f - alpha / A
            }

            b0[i] = b0Raw / a0Raw; b1[i] = b1Raw / a0Raw; b2[i] = b2Raw / a0Raw
            a1[i] = a1Raw / a0Raw; a2[i] = a2Raw / a0Raw
        }
    }

    fun play(onProgress: (Int, Int) -> Unit, onComplete: () -> Unit) {
        if (totalFrames == 0 || isPlaying) return
        isPlaying = true

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = max(minBuf * 2, 8192)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()

        playbackThread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val chunkFrames = 1024
            val outShorts = ShortArray(chunkFrames * 2)
            var frameCounter = 0

            while (isPlaying) {
                if (currentFrame >= totalFrames) {
                    if (isLooping) {
                        currentFrame = 0
                    } else {
                        isPlaying = false
                        onComplete()
                        break
                    }
                }

                val framesToProcess = min(chunkFrames, totalFrames - currentFrame)
                processBlockToShorts(currentFrame, framesToProcess, outShorts)
                audioTrack?.write(outShorts, 0, framesToProcess * 2)
                currentFrame += framesToProcess

                frameCounter += framesToProcess
                if (frameCounter >= 4410) {
                    frameCounter = 0
                    onProgress(currentFrame, totalFrames)
                }
            }
        }.apply { start() }
    }

    fun processBlockToShorts(startFrame: Int, count: Int, outShorts: ShortArray) {
        val p = params
        val preDelaySamples = ((p.revPreDelayMs / 1000f) * sampleRate).toInt().coerceIn(1, preDelayBuf.size - 1)
        // Richer feedback curve for authentic Masjid dome sustain
        val combFeedback = (0.74f + (p.revDecay / 8.0f) * 0.20f).coerceIn(0.68f, 0.94f)
        val dampAlpha = (1f - exp(-2.0 * PI * p.revDampHz / sampleRate)).toFloat().coerceIn(0.08f, 0.98f)
        val echoDelaySamples = ((p.echoDelayMs / 1000f) * sampleRate).toInt().coerceIn(100, echoBufL.size - 1)

        for (n in 0 until count) {
            val dryL = pcmLeft[startFrame + n]
            val dryR = pcmRight[startFrame + n]

            if (p.bypassAll) {
                outShorts[n * 2] = (dryL.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                outShorts[n * 2 + 1] = (dryR.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                continue
            }

            // 1. 7-Band Vocal EQ
            var eqL = dryL
            var eqR = dryR
            if (p.eqEnabled) {
                for (b in 0 until 7) {
                    val outL = b0[b] * eqL + z1L[b]
                    z1L[b] = b1[b] * eqL - a1[b] * outL + z2L[b]
                    z2L[b] = b2[b] * eqL - a2[b] * outL
                    eqL = outL

                    val outR = b0[b] * eqR + z1R[b]
                    z1R[b] = b1[b] * eqR - a1[b] * outR + z2R[b]
                    z2R[b] = b2[b] * eqR - a2[b] * outR
                    eqR = outR
                }
            }

            // 2. Lush 12-Comb + 3-Allpass Grand Masjid Dome Reverb
            var revOutL = 0f
            var revOutR = 0f
            if (p.revEnabled && p.revMix > 0.001f) {
                val monoIn = (eqL + eqR) * 0.36f
                preDelayBuf[preDelayIdx] = monoIn
                val readPreIdx = (preDelayIdx - preDelaySamples + preDelayBuf.size) % preDelayBuf.size
                val tankIn = preDelayBuf[readPreIdx]
                preDelayIdx = (preDelayIdx + 1) % preDelayBuf.size

                var sumL = 0f; var sumR = 0f
                for (c in 0 until 6) {
                    val cOutL = combBufL[c][combIdxL[c]]
                    combLpL[c] += dampAlpha * (cOutL - combLpL[c])
                    combBufL[c][combIdxL[c]] = tankIn + combLpL[c] * combFeedback
                    combIdxL[c] = (combIdxL[c] + 1) % combDelaysL[c]
                    sumL += cOutL

                    val cOutR = combBufR[c][combIdxR[c]]
                    combLpR[c] += dampAlpha * (cOutR - combLpR[c])
                    combBufR[c][combIdxR[c]] = tankIn + combLpR[c] * combFeedback
                    combIdxR[c] = (combIdxR[c] + 1) % combDelaysR[c]
                    sumR += cOutR
                }

                // 3-Stage Allpass Diffusers
                var apL = sumL * 0.32f; var apR = sumR * 0.32f
                for (a in 0 until 3) {
                    val bufOutL = apBufL[a][apIdxL[a]]
                    val vnL = apL + 0.55f * bufOutL
                    apBufL[a][apIdxL[a]] = vnL
                    apL = bufOutL - 0.55f * vnL
                    apIdxL[a] = (apIdxL[a] + 1) % apDelays[a]

                    val bufOutR = apBufR[a][apIdxR[a]]
                    val vnR = apR + 0.55f * bufOutR
                    apBufR[a][apIdxR[a]] = vnR
                    apR = bufOutR - 0.55f * vnR
                    apIdxR[a] = (apIdxR[a] + 1) % apDelays[a]
                }

                val mid = (apL + apR) * 0.5f
                val side = (apL - apR) * 0.5f * p.revWidth
                val wetGain = p.revMix * 1.85f
                revOutL = (mid + side) * wetGain
                revOutR = (mid - side) * wetGain
            }

            // 3. Stereo Ping-Pong Echo
            var echoOutL = 0f
            var echoOutR = 0f
            if (p.echoEnabled && p.echoMix > 0.001f) {
                val readEchoIdx = (echoIdx - echoDelaySamples + echoBufL.size) % echoBufL.size
                val delayedL = echoBufL[readEchoIdx]
                val delayedR = echoBufR[readEchoIdx]

                echoBufL[echoIdx] = eqL + delayedR * p.echoFeedback
                echoBufR[echoIdx] = eqR * 0.7f + delayedL * p.echoFeedback
                echoIdx = (echoIdx + 1) % echoBufL.size

                echoOutL = delayedL * p.echoMix * 1.2f
                echoOutR = delayedR * p.echoMix * 1.2f
            }

            // Keep dry clarity strong while blending lush reverb + echo
            val dryBalance = 1.0f - (p.revMix * 0.25f)
            val finalL = tanh((eqL * dryBalance + revOutL + echoOutL) * p.masterGain)
            val finalR = tanh((eqR * dryBalance + revOutR + echoOutR) * p.masterGain)

            outShorts[n * 2] = (finalL * 32767f).toInt().toShort()
            outShorts[n * 2 + 1] = (finalR * 32767f).toInt().toShort()
        }
    }

    fun pause() {
        isPlaying = false
        playbackThread?.join(150)
        audioTrack?.pause()
        audioTrack?.flush()
        audioTrack?.release()
        audioTrack = null
    }

    fun stop() {
        pause()
        currentFrame = 0
        clearDspBuffers()
    }

    fun seekTo(frame: Int) {
        currentFrame = frame.coerceIn(0, max(0, totalFrames - 1))
    }

    private fun clearDspBuffers() {
        for (i in 0 until 6) { combBufL[i].fill(0f); combBufR[i].fill(0f); combLpL[i] = 0f; combLpR[i] = 0f }
        for (i in 0 until 3) { apBufL[i].fill(0f); apBufR[i].fill(0f) }
        preDelayBuf.fill(0f); echoBufL.fill(0f); echoBufR.fill(0f)
        z1L.fill(0f); z2L.fill(0f); z1R.fill(0f); z2R.fill(0f)
    }
}
w
