package com.almizan.tilawatstudio

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object FastAudioIo {

    fun decodeUriToStereoFloat(context: Context, uri: Uri): Pair<FloatArray, FloatArray>? {
        val tempInput = File(context.cacheDir, "input_src_audio")
        val tempRaw = File(context.cacheDir, "decoded_44k_stereo.pcm")
        if (tempRaw.exists()) tempRaw.delete()

        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tempInput).use { output -> input.copyTo(output) }
        } ?: return null

        val cmd = "-y -i \"${tempInput.absolutePath}\" -f f32le -acodec pcm_f32le -ar 44100 -ac 2 \"${tempRaw.absolutePath}\""
        val session = FFmpegKit.execute(cmd)
        if (!ReturnCode.isSuccess(session.returnCode) || !tempRaw.exists()) return null

        val bytes = FileInputStream(tempRaw).use { it.readBytes() }
        val floatBuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val totalFrames = floatBuf.remaining() / 2
        val left = FloatArray(totalFrames)
        val right = FloatArray(totalFrames)

        for (i in 0 until totalFrames) {
            left[i] = floatBuf.get()
            right[i] = floatBuf.get()
        }
        return Pair(left, right)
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

        val tempRawOut = File(context.cacheDir, "rendered_master.pcm")
        FileOutputStream(tempRawOut).use { fos ->
            val chunk = 4096
            val shorts = ShortArray(chunk * 2)
            val byteBuf = ByteBuffer.allocate(chunk * 4).order(ByteOrder.LITTLE_ENDIAN)
            var offset = 0

            while (offset < paddedLeft.size) {
                val n = minOf(chunk, paddedLeft.size - offset)
                tempEngine.processBlockToShorts(offset, n, shorts)

                byteBuf.clear()
                for (i in 0 until n * 2) byteBuf.putShort(shorts[i])
                fos.write(byteBuf.array(), 0, n * 4)
                offset += n
            }
        }

        val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val appDir = File(musicDir, "Al-Mizan_Tilawat").apply { mkdirs() }
        val outFile = File(appDir, "Tilawat_Master_${System.currentTimeMillis()}.$format")

        val encodeCmd = if (format == "mp3") {
            "-y -f s16le -ar 44100 -ac 2 -i \"${tempRawOut.absolutePath}\" -codec:a libmp3lame -b:a ${bitrateKbps}k \"${outFile.absolutePath}\""
        } else {
            "-y -f s16le -ar 44100 -ac 2 -i \"${tempRawOut.absolutePath}\" -codec:a pcm_s24le \"${outFile.absolutePath}\""
        }

        val session = FFmpegKit.execute(encodeCmd)
        return if (ReturnCode.isSuccess(session.returnCode)) outFile else null
    }
}
