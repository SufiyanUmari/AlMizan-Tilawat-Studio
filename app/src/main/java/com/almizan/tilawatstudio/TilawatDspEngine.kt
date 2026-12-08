package com.almizan.tilawatstudio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import kotlin.math.*

data class StudioParams(
    var eqEnabled: Boolean = true,
    var eqGains: FloatArray = floatArrayOf(-4f, 3.0f, -2.5f, 0.5f, 4.0f, -1.5f, 3.5f),
    var revEnabled: Boolean = true,
    var revDecay: Float = 5.2f,
    var revPreDelayMs: Float = 65f,
    var revWidth: Float = 1.50f,
    var revDampHz: Float = 4800f,
    var revMix: Float = 0.55f,
    var echoEnabled: Boolean = true,
    var echoDelayMs: Float = 410f,
    var echoPingPong: Float = 0.85f,
    var echoToneHz: Float = 3600f,
    var echoFeedback: Float = 0.32f,
    var echoMix: Float = 0.22f,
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

    // 7-Band EQ Biquad States
    private val eqFreqs = floatArrayOf(60f, 150f, 400f, 1000f, 2500f, 6000f, 12000f)
    private val b0 = FloatArray(7); private val b1 = FloatArray(7); private val b2 = FloatArray(7)
    private val a1 = FloatArray(7); private val a2 = FloatArray(7)
    private val z1L = FloatArray(7); private val z2L = FloatArray(7)
    private val z1R = FloatArray(7); private val z2R = FloatArray(7)

    // Pre-Delay + Early Reflections Buffer (up to 1s)
    private val earlyBuf = FloatArray(sampleRate)
    private var earlyIdx = 0
    private val erTapsL = intArrayOf(790, 1410, 2190, 3120, 4180, 5290)
    private val erTapsR = intArrayOf(920, 1630, 2460, 3490, 4510, 5680)
    private val erGains = floatArrayOf(0.55f, 0.45f, 0.38f, 0.30f, 0.24f, 0.18f)

    // 8-Channel Hadamard FDN (Feedback Delay Network) for Grand Masjid Dome Bloom
    private val fdnLengths = intArrayOf(1693, 1999, 2347, 2711, 3089, 3491, 3917, 4357)
    private val fdnBufs = Array(8) { FloatArray(fdnLengths[it]) }
    private val fdnIdx = IntArray(8)
    private val fdnLp = FloatArray(8)

    // 3-Stage Stereo Allpass Diffusers
    private val apDelays = intArrayOf(389, 211, 107)
    private val apBufL = Array(3) { FloatArray(apDelays[it]) }
    private val apBufR = Array(3) { FloatArray(apDelays[it]) }
    private val apIdxL = IntArray(3); private val apIdxR = IntArray(3)

    // Stereo Ping-Pong Echo with Warmth Lowpass Filter
    private val echoBufL = FloatArray((sampleRate * 1.5f).toInt())
    private val echoBufR = FloatArray((sampleRate * 1.5f).toInt())
    private var echoIdx = 0
    private var echoLpL = 0f
    private var echoLpR = 0f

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
        val preDelaySamples = ((p.revPreDelayMs / 1000f) * sampleRate).toInt().coerceIn(1, 15000)
        // Accurate RT60 decay coefficient for 8-channel FDN
        val targetRt60 = p.revDecay.coerceIn(0.4f, 10.0f)
        val dampAlpha = (1f - exp(-2.0 * PI * p.revDampHz / sampleRate)).toFloat().coerceIn(0.08f, 0.98f)
        val echoDelaySamples = ((p.echoDelayMs / 1000f) * sampleRate).toInt().coerceIn(100, echoBufL.size - 1)
        val echoToneAlpha = (1f - exp(-2.0 * PI * p.echoToneHz / sampleRate)).toFloat().coerceIn(0.06f, 0.98f)

        val d = FloatArray(8)

        for (n in 0 until count) {
            val dryL = pcmLeft[startFrame + n]
            val dryR = pcmRight[startFrame + n]

            if (p.bypassAll) {
                outShorts[n * 2] = (dryL.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                outShorts[n * 2 + 1] = (dryR.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                continue
            }

            // 1. 7-Band Vocal & Makharij EQ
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

            // 2. Grand Masjid Early Reflections + 8-Channel Hadamard FDN Reverb
            var revOutL = 0f
            var revOutR = 0f
            if (p.revEnabled && p.revMix > 0.001f) {
                val monoIn = (eqL + eqR) * 0.5f
                earlyBuf[earlyIdx] = monoIn

                // Marble Wall Early Reflections
                var erL = 0f
                var erR = 0f
                for (t in 0 until 6) {
                    val idxL = (earlyIdx - erTapsL[t] + earlyBuf.size) % earlyBuf.size
                    val idxR = (earlyIdx - erTapsR[t] + earlyBuf.size) % earlyBuf.size
                    erL += earlyBuf[idxL] * erGains[t]
                    erR += earlyBuf[idxR] * erGains[t]
                }

                // Pre-delayed input into 8-Channel FDN Tank
                val preIdx = (earlyIdx - preDelaySamples + earlyBuf.size) % earlyBuf.size
                val tankFeed = earlyBuf[preIdx] * 0.38f
                earlyIdx = (earlyIdx + 1) % earlyBuf.size

                for (i in 0 until 8) {
                    val rawOut = fdnBufs[i][fdnIdx[i]]
                    fdnLp[i] += dampAlpha * (rawOut - fdnLp[i])
                    // Per-line RT60 decay gain: g_i = 10^(-3 * L_i / (Fs * RT60))
                    val g = 10.0.pow((-3.0 * fdnLengths[i]) / (sampleRate * targetRt60)).toFloat().coerceIn(0.65f, 0.965f)
                    d[i] = fdnLp[i] * g
                }

                // Orthogonal Householder / Hadamard Cross-Feedback Mixing (0.3535 = 1/sqrt(8))
                val s01 = d[0] + d[1]; val d01 = d[0] - d[1]
                val s23 = d[2] + d[3]; val d23 = d[2] - d[3]
                val s45 = d[4] + d[5]; val d45 = d[4] - d[5]
                val s67 = d[6] + d[7]; val d67 = d[6] - d[7]

                val a0 = s01 + s23; val a1 = d01 + d23; val a2 = s01 - s23; val a3 = d01 - d23
                val a4 = s45 + s67; val a5 = d45 + d67; val a6 = s45 - s67; val a7 = d45 - d67

                val norm = 0.35355f
                val m = floatArrayOf(
                    (a0 + a4) * norm, (a1 + a5) * norm, (a2 + a6) * norm, (a3 + a7) * norm,
                    (a0 - a4) * norm, (a1 - a5) * norm, (a2 - a6) * norm, (a3 - a7) * norm
                )

                for (i in 0 until 8) {
                    val sign = if (i % 2 == 0) 1f else -1f
                    fdnBufs[i][fdnIdx[i]] = m[i] + tankFeed * sign
                    fdnIdx[i] = (fdnIdx[i] + 1) % fdnLengths[i]
                }

                var tailL = (d[0] + d[2] + d[4] + d[6]) * 0.45f + erL * 0.35f
                var tailR = (d[1] + d[3] + d[5] + d[7]) * 0.45f + erR * 0.35f

                // 3-Stage Stereo Allpass Diffusers
                for (a in 0 until 3) {
                    val bOutL = apBufL[a][apIdxL[a]]
                    val vnL = tailL + 0.55f * bOutL
                    apBufL[a][apIdxL[a]] = vnL
                    tailL = bOutL - 0.55f * vnL
                    apIdxL[a] = (apIdxL[a] + 1) % apDelays[a]

                    val bOutR = apBufR[a][apIdxR[a]]
                    val vnR = tailR + 0.55f * bOutR
                    apBufR[a][apIdxR[a]] = vnR
                    tailR = bOutR - 0.55f * vnR
                    apIdxR[a] = (apIdxR[a] + 1) % apDelays[a]
                }

                val mid = (tailL + tailR) * 0.5f
                val side = (tailL - tailR) * 0.5f * p.revWidth
                val wetGain = p.revMix * 1.45f
                revOutL = (mid + side) * wetGain
                revOutR = (mid - side) * wetGain
            }

            // 3. Stereo Ping-Pong Echo with Warmth Tone Filter
            var echoOutL = 0f
            var echoOutR = 0f
            if (p.echoEnabled && p.echoMix > 0.001f) {
                val readEchoIdx = (echoIdx - echoDelaySamples + echoBufL.size) % echoBufL.size
                val rawDelL = echoBufL[readEchoIdx]
                val rawDelR = echoBufR[readEchoIdx]

                // Warm lowpass tone on repeats
                echoLpL += echoToneAlpha * (rawDelL - echoLpL)
                echoLpR += echoToneAlpha * (rawDelR - echoLpR)

                val pp = p.echoPingPong.coerceIn(0f, 1f)
                val fbL = echoLpL * (1f - pp) + echoLpR * pp
                val fbR = echoLpR * (1f - pp) + echoLpL * pp

                echoBufL[echoIdx] = eqL + fbL * p.echoFeedback
                echoBufR[echoIdx] = eqR * (1f - pp * 0.45f) + fbR * p.echoFeedback
                echoIdx = (echoIdx + 1) % echoBufL.size

                echoOutL = echoLpL * p.echoMix * 1.25f
                echoOutR = echoLpR * p.echoMix * 1.25f
            }

            val dryBalance = 1.0f - (p.revMix * 0.22f)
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
        earlyBuf.fill(0f)
        for (i in 0 until 8) { fdnBufs[i].fill(0f); fdnLp[i] = 0f }
        for (i in 0 until 3) { apBufL[i].fill(0f); apBufR[i].fill(0f) }
        echoBufL.fill(0f); echoBufR.fill(0f); echoLpL = 0f; echoLpR = 0f
        z1L.fill(0f); z2L.fill(0f); z1R.fill(0f); z2R.fill(0f)
    }
}
