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
            pickAudioLauncher.launch("*/*")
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
        binding.tvTrackName.text = "Decoding audio file..."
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
                    binding.tvTrackName.text = "Unsupported audio format — Try WAV/MP3/M4A"
                }
            }
        }
    }

    private fun setupPresetsUi() {
        val presets = listOf(
            "1. Masjid Al-Haram (Grand Dome)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-4f, 3f, -2.5f, 0.5f, 4.5f, -1.5f, 4f)
                engine.params.revDecay = 6.2f; engine.params.revPreDelayMs = 72f; engine.params.revWidth = 1.50f; engine.params.revDampHz = 5200f; engine.params.revMix = 0.62f
                engine.params.echoDelayMs = 440f; engine.params.echoPingPong = 0.90f; engine.params.echoToneHz = 3400f; engine.params.echoFeedback = 0.34f; engine.params.echoMix = 0.24f
            },
            "2. Masjid An-Nabawi (Warm & Soulful)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-3f, 4f, -1.5f, 1f, 3.5f, -1f, 3f)
                engine.params.revDecay = 4.6f; engine.params.revPreDelayMs = 55f; engine.params.revWidth = 1.38f; engine.params.revDampHz = 4400f; engine.params.revMix = 0.52f
                engine.params.echoDelayMs = 360f; engine.params.echoPingPong = 0.75f; engine.params.echoToneHz = 3200f; engine.params.echoFeedback = 0.26f; engine.params.echoMix = 0.18f
            },
            "3. Sheikh Sudais (Crisp & Majestic)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-5f, 2f, -3f, 1.5f, 6f, -2f, 4.5f)
                engine.params.revDecay = 5.6f; engine.params.revPreDelayMs = 68f; engine.params.revWidth = 1.48f; engine.params.revDampHz = 5600f; engine.params.revMix = 0.58f
                engine.params.echoDelayMs = 410f; engine.params.echoPingPong = 0.85f; engine.params.echoToneHz = 3800f; engine.params.echoFeedback = 0.30f; engine.params.echoMix = 0.22f
            },
            "4. Sheikh Shuraim (Deep Resonance)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-2f, 4.5f, -2f, 1f, 4f, -1.5f, 3.5f)
                engine.params.revDecay = 5.4f; engine.params.revPreDelayMs = 62f; engine.params.revWidth = 1.45f; engine.params.revDampHz = 4600f; engine.params.revMix = 0.56f
                engine.params.echoDelayMs = 400f; engine.params.echoPingPong = 0.80f; engine.params.echoToneHz = 3300f; engine.params.echoFeedback = 0.28f; engine.params.echoMix = 0.20f
            },
            "5. Mishary Rashid (Melodic Studio)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-3f, 3.5f, -2f, 0.5f, 4f, -1.5f, 5f)
                engine.params.revDecay = 3.6f; engine.params.revPreDelayMs = 42f; engine.params.revWidth = 1.35f; engine.params.revDampHz = 6200f; engine.params.revMix = 0.44f
                engine.params.echoDelayMs = 310f; engine.params.echoPingPong = 0.95f; engine.params.echoToneHz = 4200f; engine.params.echoFeedback = 0.28f; engine.params.echoMix = 0.20f
            },
            "6. Yasser Al-Dosari (Emotional Tail)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-3.5f, 4f, -2f, 1f, 4.5f, -1f, 4f)
                engine.params.revDecay = 6.8f; engine.params.revPreDelayMs = 78f; engine.params.revWidth = 1.50f; engine.params.revDampHz = 4900f; engine.params.revMix = 0.65f
                engine.params.echoDelayMs = 460f; engine.params.echoPingPong = 0.90f; engine.params.echoToneHz = 3500f; engine.params.echoFeedback = 0.36f; engine.params.echoMix = 0.25f
            },
            "7. Taraweeh Night Hall (Rich Echo)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-4f, 3f, -2.5f, 0.5f, 4f, -1.5f, 3.5f)
                engine.params.revDecay = 5.0f; engine.params.revPreDelayMs = 60f; engine.params.revWidth = 1.42f; engine.params.revDampHz = 4500f; engine.params.revMix = 0.54f
                engine.params.echoDelayMs = 480f; engine.params.echoPingPong = 1.00f; engine.params.echoToneHz = 3000f; engine.params.echoFeedback = 0.40f; engine.params.echoMix = 0.28f
            },
            "8. Fajr Peaceful (Soft & Intimate)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-2f, 3f, -1f, 0f, 2.5f, -2f, 2f)
                engine.params.revDecay = 2.8f; engine.params.revPreDelayMs = 30f; engine.params.revWidth = 1.20f; engine.params.revDampHz = 3600f; engine.params.revMix = 0.36f
                engine.params.echoDelayMs = 320f; engine.params.echoPingPong = 0.60f; engine.params.echoToneHz = 2800f; engine.params.echoFeedback = 0.20f; engine.params.echoMix = 0.14f
            },
            "9. Studio Dry Broadcast (Clean)" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = false
                engine.params.eqGains = floatArrayOf(-4f, 2.5f, -2.5f, 0.5f, 4f, -2f, 3.5f)
                engine.params.revDecay = 1.4f; engine.params.revPreDelayMs = 18f; engine.params.revWidth = 1.10f; engine.params.revDampHz = 4000f; engine.params.revMix = 0.22f
            },
            "10. Phone Mic & Fan Noise Fix" to {
                engine.params.eqEnabled = true; engine.params.revEnabled = true; engine.params.echoEnabled = true
                engine.params.eqGains = floatArrayOf(-14f, 2.5f, -6f, 1.5f, 5f, -3f, 3.5f)
                engine.params.revDecay = 3.8f; engine.params.revPreDelayMs = 48f; engine.params.revWidth = 1.30f; engine.params.revDampHz = 4200f; engine.params.revMix = 0.45f
                engine.params.echoDelayMs = 360f; engine.params.echoPingPong = 0.75f; engine.params.echoToneHz = 3100f; engine.params.echoFeedback = 0.24f; engine.params.echoMix = 0.16f
            }
        )

        presets.forEach { (name, applyAction) ->
            val btn = Button(this).apply {
                text = name
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#1E293B"))
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.setMargins(0, 0, 0, 12)
                layoutParams = lp
                setOnClickListener {
                    applyAction()
                    binding.switchEq.isChecked = engine.params.eqEnabled
                    binding.switchReverb.isChecked = engine.params.revEnabled
                    binding.switchEcho.isChecked = engine.params.echoEnabled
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
        val resetBtn = Button(this).apply {
            text = "Reset All EQ Bands to 0 dB"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#334155"))
            setOnClickListener {
                engine.params.eqGains = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f)
                engine.updateEqCoefficients()
                refreshEqSliders()
            }
        }
        binding.eqSlidersContainer.addView(resetBtn)

        val labels = listOf("60 Hz (Sub)", "150 Hz (Warmth)", "400 Hz (Mud)", "1 kHz (Body)", "2.5 kHz (Makharij)", "6 kHz (Sibilance)", "12 kHz (Air)")
        labels.forEachIndexed { idx, label ->
            addSliderRow(binding.eqSlidersContainer, label, -18f, 18f, engine.params.eqGains[idx], "dB") { v ->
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
        addSliderRow(binding.reverbControlsContainer, "Dome Size (Decay Time)", 0.4f, 10.0f, p.revDecay, "s") { p.revDecay = it }
        addSliderRow(binding.reverbControlsContainer, "Masjid Stereo Width", 0f, 150f, p.revWidth * 100f, "%") { p.revWidth = it / 100f }
        addSliderRow(binding.reverbControlsContainer, "Pre-Delay (Makharij Clarity)", 0f, 180f, p.revPreDelayMs, "ms") { p.revPreDelayMs = it }
        addSliderRow(binding.reverbControlsContainer, "Marble High Damping", 1000f, 9500f, p.revDampHz, "Hz") { p.revDampHz = it }
        addSliderRow(binding.reverbControlsContainer, "Reverb Level (Wet Mix)", 0f, 100f, p.revMix * 100f, "%") { p.revMix = it / 100f }
    }

    private fun setupEchoUi() {
        binding.switchEcho.setOnCheckedChangeListener { _, isChecked -> engine.params.echoEnabled = isChecked }
        refreshEchoSliders()
    }

    private fun refreshEchoSliders() {
        binding.echoControlsContainer.removeAllViews()
        val p = engine.params
        addSliderRow(binding.echoControlsContainer, "Echo Delay Time", 60f, 1200f, p.echoDelayMs, "ms") { p.echoDelayMs = it }
        addSliderRow(binding.echoControlsContainer, "Stereo Ping-Pong Bounce", 0f, 100f, p.echoPingPong * 100f, "%") { p.echoPingPong = it / 100f }
        addSliderRow(binding.echoControlsContainer, "Echo Warmth (Tone Filter)", 1000f, 8000f, p.echoToneHz, "Hz") { p.echoToneHz = it }
        addSliderRow(binding.echoControlsContainer, "Feedback Repeats", 0f, 85f, p.echoFeedback * 100f, "%") { p.echoFeedback = it / 100f }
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
            setPadding(0, 14, 0, 2)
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
