package com.almizan.tilawatstudio

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import com.almizan.tilawatstudio.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val engine = TilawatDspEngine()
    private var loadedLeft = FloatArray(0)
    private var loadedRight = FloatArray(0)

    private var isRecording = false
    private var recordThread: Thread? = null

    private val pickAudioLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { loadAudioFromUri(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupTransportControls()
        setupBottomTabs()
        setupSourceControls()
        setupPresetsUi()
        setupEqUi()
        setupReverbUi()
        setupEchoUi()
    }

    private fun setupTransportControls() {
        binding.btnPlayPause.setOnClickListener {
            if (engine.totalFrames == 0) {
                Toast.makeText(this, "Pehle audio file select karein ya record karein", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (engine.isPlaying) {
                engine.pause()
                binding.btnPlayPause.text = "PLAY"
            } else {
                engine.play(
                    onProgress = { cur, total ->
                        runOnUiThread {
                            binding.seekTimeline.max = total
                            binding.seekTimeline.progress = cur
                            binding.tvTime.text = "${formatTime(cur / 44100)} / ${formatTime(total / 44100)}"
                        }
                    },
                    onComplete = {
                        runOnUiThread {
                            binding.btnPlayPause.text = "PLAY"
                            binding.seekTimeline.progress = 0
                        }
                    }
                )
                binding.btnPlayPause.text = "PAUSE"
            }
        }

        binding.btnStop.setOnClickListener {
            engine.stop()
            binding.btnPlayPause.text = "PLAY"
            binding.seekTimeline.progress = 0
            binding.tvTime.text = "00:00 / ${formatTime(engine.totalFrames / 44100)}"
        }

        binding.seekTimeline.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) engine.seekTo(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.btnBypass.setOnClickListener {
            engine.params.bypassAll = !engine.params.bypassAll
            binding.btnBypass.text = if (engine.params.bypassAll) "FX: OFF" else "FX: ON"
            binding.btnBypass.setBackgroundColor(if (engine.params.bypassAll) Color.parseColor("#475569") else Color.parseColor("#059669"))
        }

        binding.btnExport.setOnClickListener {
            if (loadedLeft.isEmpty()) {
                Toast.makeText(this, "Export ke liye audio load karein", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showExportDialog()
        }
    }

    private fun setupBottomTabs() {
        val tabs = listOf(binding.tabSource, binding.tabPresets, binding.tabEq, binding.tabReverb, binding.tabEcho)
        val panels = listOf(binding.panelSource, binding.panelPresets, binding.panelEq, binding.panelReverb, binding.panelEcho)

        tabs.forEachIndexed { idx, btn ->
            btn.setOnClickListener {
                panels.forEachIndexed { pIdx, view ->
                    view.visibility = if (pIdx == idx) View.VISIBLE else View.GONE
                }
                tabs.forEachIndexed { tIdx, tabBtn ->
                    tabBtn.setBackgroundColor(if (tIdx == idx) Color.parseColor("#1E293B") else Color.parseColor("#0F172A"))
                }
            }
        }
    }

    private fun setupSourceControls() {
        binding.btnPickAudio.setOnClickListener {
            pickAudioLauncher.launch("audio/*")
        }

        binding.btnRecordMic.setOnClickListener {
            if (!isRecording) startMicRecording() else stopMicRecording()
        }
    }

    private fun startMicRecording() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            return
        }
        engine.stop()
        isRecording = true
        binding.btnRecordMic.text = "Stop Recording & Load"
        binding.tvTrackName.text = "Recording live Tilawat from Mic..."

        val minBuf = AudioRecord.getMinBufferSize(44100, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(MediaRecorder.AudioSource.MIC, 44100, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
        val recordedSamples = ArrayList<Float>(44100 * 30)

        recorder.startRecording()
        recordThread = Thread {
            val buf = ShortArray(1024)
            while (isRecording) {
                val read = recorder.read(buf, 0, buf.size)
                for (i in 0 until read) recordedSamples.add(buf[i] / 32768f)
            }
            recorder.stop()
            recorder.release()

            val arr = recordedSamples.toFloatArray()
            loadedLeft = arr
            loadedRight = arr.copyOf()
            engine.loadStereoPcm(loadedLeft, loadedRight)
            runOnUiThread {
                binding.tvTrackName.text = "Mic Recording (${formatTime(arr.size / 44100)})"
                binding.tvTime.text = "00:00 / ${formatTime(arr.size / 44100)}"
            }
        }.apply { start() }
    }

    private fun stopMicRecording() {
        isRecording = false
        binding.btnRecordMic.text = "Start Live Mic Recording"
    }

    private fun loadAudioFromUri(uri: Uri) {
        binding.tvTrackName.text = "Decoding audio via hardware MediaCodec..."
        lifecycleScope.launch(Dispatchers.IO) {
            val pair = FastAudioIo.decodeUriToStereoFloat(this@MainActivity, uri)
            withContext(Dispatchers.Main) {
                if (pair != null) {
                    loadedLeft = pair.first
                    loadedRight = pair.second
                    engine.loadStereoPcm(loadedLeft, loadedRight)
                    val durSec = loadedLeft.size / 44100
                    binding.tvTrackName.text = "Loaded: ${uri.lastPathSegment ?: "Tilawat Track"}"
                    binding.tvTime.text = "00:00 / ${formatTime(durSec)}"
                } else {
                    binding.tvTrackName.text = "Failed to decode file"
                }
            }
        }
    }

    private fun setupPresetsUi() {
        val presets = listOf(
            "Masjid Al-Haram (Grand Dome)" to {
                engine.params.eqGains = floatArrayOf(-4f, 2f, -2.5f, 0f, 4f, -1.5f, 3.5f)
                engine.params.revDecay = 5.4f; engine.params.revPreDelayMs = 68f; engine.params.revWidth = 1.45f; engine.params.revMix = 0.48f
                engine.params.echoDelayMs = 420f; engine.params.echoFeedback = 0.28f; engine.params.echoMix = 0.16f
            },
            "Masjid An-Nabawi (Warm & Clear)" to {
                engine.params.eqGains = floatArrayOf(-3f, 3f, -1.5f, 0.5f, 3f, -1f, 2.5f)
                engine.params.revDecay = 3.8f; engine.params.revPreDelayMs = 48f; engine.params.revWidth = 1.3f; engine.params.revMix = 0.38f
                engine.params.echoDelayMs = 340f; engine.params.echoFeedback = 0.20f; engine.params.echoMix = 0.12f
            },
            "Sheikh Sudais (Crisp Makharij)" to {
                engine.params.eqGains = floatArrayOf(-5f, 1.5f, -3f, 1f, 5.5f, -2f, 4f)
                engine.params.revDecay = 4.8f; engine.params.revPreDelayMs = 60f; engine.params.revWidth = 1.4f; engine.params.revMix = 0.44f
                engine.params.echoDelayMs = 390f; engine.params.echoFeedback = 0.24f; engine.params.echoMix = 0.14f
            },
            "Mishary Rashid (Melodic Studio)" to {
                engine.params.eqGains = floatArrayOf(-3f, 3.5f, -2f, 0f, 3.5f, -1.5f, 4.5f)
                engine.params.revDecay = 2.6f; engine.params.revPreDelayMs = 35f; engine.params.revWidth = 1.25f; engine.params.revMix = 0.30f
                engine.params.echoDelayMs = 280f; engine.params.echoFeedback = 0.22f; engine.params.echoMix = 0.15f
            },
            "Fajr Peaceful (Soft & Intimate)" to {
                engine.params.eqGains = floatArrayOf(-2f, 2.5f, -1f, 0f, 2f, -2f, 1.5f)
                engine.params.revDecay = 2.1f; engine.params.revPreDelayMs = 25f; engine.params.revWidth = 1.15f; engine.params.revMix = 0.24f
                engine.params.echoMix = 0.08f
            },
            "Phone Mic & Fan Noise Fix" to {
                engine.params.eqGains = floatArrayOf(-12f, 2f, -5f, 1f, 4.5f, -2.5f, 3f)
                engine.params.revDecay = 2.8f; engine.params.revPreDelayMs = 40f; engine.params.revWidth = 1.2f; engine.params.revMix = 0.32f
                engine.params.echoMix = 0.10f
            }
        )

        presets.forEach { (name, applyAction) ->
            val btn = Button(this).apply {
                text = name
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#1E293B"))
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.setMargins(0, 0, 0, 14)
                layoutParams = lp
                setOnClickListener {
                    applyAction()
                    engine.updateEqCoefficients()
                    refreshAllSliders()
                    Toast.makeText(this@MainActivity, "Applied: $name", Toast.LENGTH_SHORT).show()
                }
            }
            binding.presetListContainer.addView(btn)
        }
    }

    private fun setupEqUi() {
        binding.switchEq.setOnCheckedChangeListener { _, isChecked ->
            engine.params.eqEnabled = isChecked
            engine.updateEqCoefficients()
        }
        refreshEqSliders()
    }

    private fun refreshEqSliders() {
        binding.eqSlidersContainer.removeAllViews()
        val labels = listOf("60 Hz (Sub)", "150 Hz (Warmth)", "400 Hz (Mud)", "1 kHz (Body)", "2.5 kHz (Makharij)", "6 kHz (Sibilance)", "12 kHz (Air)")
        labels.forEachIndexed { idx, label ->
            addSliderRow(binding.eqSlidersContainer, label, -15f, 15f, engine.params.eqGains[idx], "dB") { v ->
                engine.params.eqGains[idx] = v
                engine.updateEqCoefficients()
            }
        }
    }

    private fun setupReverbUi() {
        binding.switchReverb.setOnCheckedChangeListener { _, isChecked -> engine.params.revEnabled = isChecked }
        refreshReverbSliders()
    }

    private fun refreshReverbSliders() {
        binding.reverbControlsContainer.removeAllViews()
        val p = engine.params
        addSliderRow(binding.reverbControlsContainer, "Room Size (Decay)", 0.4f, 8.0f, p.revDecay, "s") { p.revDecay = it }
        addSliderRow(binding.reverbControlsContainer, "Stereo Width", 0f, 150f, p.revWidth * 100f, "%") { p.revWidth = it / 100f }
        addSliderRow(binding.reverbControlsContainer, "Pre-Delay (Clarity)", 0f, 150f, p.revPreDelayMs, "ms") { p.revPreDelayMs = it }
        addSliderRow(binding.reverbControlsContainer, "High Damping", 1000f, 9000f, p.revDampHz, "Hz") { p.revDampHz = it }
        addSliderRow(binding.reverbControlsContainer, "Reverb Level (Mix)", 0f, 100f, p.revMix * 100f, "%") { p.revMix = it / 100f }
    }

    private fun setupEchoUi() {
        binding.switchEcho.setOnCheckedChangeListener { _, isChecked -> engine.params.echoEnabled = isChecked }
        refreshEchoSliders()
    }

    private fun refreshEchoSliders() {
        binding.echoControlsContainer.removeAllViews()
        val p = engine.params
        addSliderRow(binding.echoControlsContainer, "Delay Time", 60f, 900f, p.echoDelayMs, "ms") { p.echoDelayMs = it }
        addSliderRow(binding.echoControlsContainer, "Feedback Repeats", 0f, 80f, p.echoFeedback * 100f, "%") { p.echoFeedback = it / 100f }
        addSliderRow(binding.echoControlsContainer, "Echo Level (Mix)", 0f, 100f, p.echoMix * 100f, "%") { p.echoMix = it / 100f }
    }

    private fun refreshAllSliders() {
        refreshEqSliders()
        refreshReverbSliders()
        refreshEchoSliders()
    }

    private fun addSliderRow(parent: LinearLayout, title: String, minVal: Float, maxVal: Float, currentVal: Float, unit: String, onChange: (Float) -> Unit) {
        val tv = TextView(this).apply {
            text = String.format(Locale.US, "%s: %.1f %s", title, currentVal, unit)
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
        }
        val sb = SeekBar(this).apply {
            max = 1000
            progress = (((currentVal - minVal) / (maxVal - minVal)) * 1000f).toInt().coerceIn(0, 1000)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = minVal + (p / 1000f) * (maxVal - minVal)
                    tv.text = String.format(Locale.US, "%s: %.1f %s", title, v, unit)
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        parent.addView(tv)
        parent.addView(sb)
    }

    private fun showExportDialog() {
        val durSec = (loadedLeft.size / 44100f) + (if (engine.params.revEnabled) engine.params.revDecay else 0.5f)
        val mb320 = (durSec * 320f / 8f) / 1024f
        val mb192 = (durSec * 192f / 8f) / 1024f
        val mbWav = (durSec * 44100f * 2f * 2f) / (1024f * 1024f)

        val options = arrayOf(
            String.format(Locale.US, "M4A / AAC 320 kbps (Studio) — Est. %.2f MB", mb320),
            String.format(Locale.US, "M4A / AAC 192 kbps (High) — Est. %.2f MB", mb192),
            String.format(Locale.US, "WAV 16-bit Lossless — Est. %.2f MB", mbWav)
        )

        AlertDialog.Builder(this)
            .setTitle("Export Mastered Tilawat")
            .setItems(options) { _, which ->
                val (fmt, kbps) = when (which) {
                    0 -> "m4a" to 320
                    1 -> "m4a" to 192
                    else -> "wav" to 0
                }
                Toast.makeText(this, "Rendering via hardware encoder...", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch(Dispatchers.IO) {
                    val out = FastAudioIo.exportRenderedFile(this@MainActivity, engine, loadedLeft, loadedRight, fmt, kbps)
                    withContext(Dispatchers.Main) {
                        if (out != null) {
                            Toast.makeText(this@MainActivity, "Saved: Music/Al-Mizan_Tilawat/${out.name}", Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(this@MainActivity, "Export failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun formatTime(sec: Int): String = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)

    override fun onDestroy() {
        super.onDestroy()
        engine.stop()
    }
}
