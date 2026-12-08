package com.almizan.tilawatstudio

import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Environment
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object FastAudioIo {

    fun decodeUriToStereoFloat(context: Context, uri: Uri): Pair<FloatArray, FloatArray>? {
        val tempFile = File(context.cacheDir, "temp_import_audio.dat")
        val extractor = MediaExtractor()
        try {
            // Copy URI stream to local cache first so File Manager / WhatsApp URIs never fail
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output -> input.copyTo(output) }
            } ?: return null

            FileInputStream(tempFile).use { fis ->
                extractor.setDataSource(fis.fd)
            }

            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = f
                    break
                }
            }
            if (audioTrackIndex < 0 || format == null) return null

            extractor.selectTrack(audioTrackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var srcChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var isEos = false
            var outputPcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            while (!isEos) {
                val inIdx = codec.dequeueInputBuffer(10000)
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)!!
                    val sampleSize = extractor.readSampleData(inBuf, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) outputPcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)!!
                    val chunk = ByteArray(info.size)
                    outBuf.position(info.offset)
                    outBuf.get(chunk)
                    pcmOut.write(chunk)
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) isEos = true
                }
            }

            codec.stop()
            codec.release()
            extractor.release()
            tempFile.delete()

            val rawBytes = pcmOut.toByteArray()
            if (rawBytes.isEmpty()) return null

            val rawL: FloatArray
            val rawR: FloatArray

            if (outputPcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                val floatBuf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val totalSrcFrames = floatBuf.remaining() / srcChannels
                rawL = FloatArray(totalSrcFrames)
                rawR = FloatArray(totalSrcFrames)
                for (i in 0 until totalSrcFrames) {
                    val l = floatBuf.get()
                    val r = if (srcChannels > 1) floatBuf.get() else l
                    rawL[i] = l
                    rawR[i] = r
                }
            } else {
                val shortBuf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val totalSrcFrames = shortBuf.remaining() / srcChannels
                rawL = FloatArray(totalSrcFrames)
                rawR = FloatArray(totalSrcFrames)
                for (i in 0 until totalSrcFrames) {
                    val l = shortBuf.get() / 32768f
                    val r = if (srcChannels > 1) shortBuf.get() / 32768f else l
                    rawL[i] = l
                    rawR[i] = r
                }
            }

            if (srcRate == 44100) return Pair(rawL, rawR)

            val totalSrcFrames = rawL.size
            val targetFrames = ((totalSrcFrames.toLong() * 44100L) / srcRate).toInt()
            val resL = FloatArray(targetFrames)
            val resR = FloatArray(targetFrames)
            val ratio = srcRate.toDouble() / 44100.0
            for (i in 0 until targetFrames) {
                val pos = i * ratio
                val idx = pos.toInt().coerceIn(0, totalSrcFrames - 2)
                val frac = (pos - idx).toFloat()
                resL[i] = rawL[idx] * (1f - frac) + rawL[idx + 1] * frac
                resR[i] = rawR[idx] * (1f - frac) + rawR[idx + 1] * frac
            }
            return Pair(resL, resR)
        } catch (e: Exception) {
            e.printStackTrace()
            try { extractor.release() } catch (_: Exception) {}
            tempFile.delete()
            return null
        }
    }

    fun exportRenderedFile(
        context: Context,
        engine: TilawatDspEngine,
        pcmLeft: FloatArray,
        pcmRight: FloatArray,
        format: String,
        bitrateKbps: Int
    ): File? {
        val tailSeconds = if (engine.params.revEnabled) engine.params.revDecay else 0.5f
        val tailFrames = (tailSeconds * engine.sampleRate).toInt()
        val paddedLeft = FloatArray(pcmLeft.size + tailFrames).apply { pcmLeft.copyInto(this) }
        val paddedRight = FloatArray(pcmRight.size + tailFrames).apply { pcmRight.copyInto(this) }

        val tempEngine = TilawatDspEngine().apply {
            params.eqEnabled = engine.params.eqEnabled
            params.eqGains = engine.params.eqGains.copyOf()
            params.revEnabled = engine.params.revEnabled
            params.revDecay = engine.params.revDecay
            params.revPreDelayMs = engine.params.revPreDelayMs
            params.revWidth = engine.params.revWidth
            params.revDampHz = engine.params.revDampHz
            params.revMix = engine.params.revMix
            params.echoEnabled = engine.params.echoEnabled
            params.echoDelayMs = engine.params.echoDelayMs
            params.echoFeedback = engine.params.echoFeedback
            params.echoMix = engine.params.echoMix
            params.masterGain = engine.params.masterGain
            updateEqCoefficients()
            loadStereoPcm(paddedLeft, paddedRight)
        }

        val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val appDir = File(musicDir, "Al-Mizan_Tilawat").apply { mkdirs() }
        val outFile = File(appDir, "Tilawat_Master_${System.currentTimeMillis()}.$format")

        return if (format == "wav") {
            writeWavFile(outFile, tempEngine, paddedLeft.size)
        } else {
            writeAacM4aFile(outFile, tempEngine, paddedLeft.size, bitrateKbps)
        }
    }

    private fun writeWavFile(outFile: File, engine: TilawatDspEngine, totalFrames: Int): File? {
        try {
            val dataBytes = totalFrames * 4
            FileOutputStream(outFile).use { fos ->
                val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray())
                header.putInt(36 + dataBytes)
                header.put("WAVE".toByteArray())
                header.put("fmt ".toByteArray())
                header.putInt(16)
                header.putShort(1)
                header.putShort(2)
                header.putInt(44100)
                header.putInt(44100 * 4)
                header.putShort(4)
                header.putShort(16)
                header.put("data".toByteArray())
                header.putInt(dataBytes)
                fos.write(header.array())

                val chunk = 4096
                val shorts = ShortArray(chunk * 2)
                val byteBuf = ByteBuffer.allocate(chunk * 4).order(ByteOrder.LITTLE_ENDIAN)
                var offset = 0
                while (offset < totalFrames) {
                    val n = minOf(chunk, totalFrames - offset)
                    engine.processBlockToShorts(offset, n, shorts)
                    byteBuf.clear()
                    for (i in 0 until n * 2) byteBuf.putShort(shorts[i])
                    fos.write(byteBuf.array(), 0, n * 4)
                    offset += n
                }
            }
            return outFile
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    private fun writeAacM4aFile(outFile: File, engine: TilawatDspEngine, totalFrames: Int, bitrateKbps: Int): File? {
        try {
            val mime = MediaFormat.MIMETYPE_AUDIO_AAC
            val format = MediaFormat.createAudioFormat(mime, 44100, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }

            val codec = MediaCodec.createEncoderByType(mime)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1
            var muxerStarted = false

            val info = MediaCodec.BufferInfo()
            val chunk = 1024
            val shorts = ShortArray(chunk * 2)
            var offset = 0
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        if (offset >= totalFrames) {
                            codec.queueInputBuffer(inIdx, 0, 0, (offset * 1_000_000L) / 44100L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val n = minOf(chunk, totalFrames - offset)
                            engine.processBlockToShorts(offset, n, shorts)
                            val byteView = inBuf.order(ByteOrder.LITTLE_ENDIAN)
                            for (i in 0 until n * 2) byteView.putShort(shorts[i])
                            val ptsUs = (offset * 1_000_000L) / 44100L
                            codec.queueInputBuffer(inIdx, 0, n * 4, ptsUs, 0)
                            offset += n
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIndex = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)!!
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0 && muxerStarted) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIndex, outBuf, info)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
            }

            codec.stop()
            codec.release()
            if (muxerStarted) {
                muxer.stop()
                muxer.release()
            }
            return outFile
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }
}
