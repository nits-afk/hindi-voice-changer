package com.example.hindivoicechanger

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.hindivoicechanger.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity(), VoiceChangerService.Listener {

    private lateinit var binding: ActivityMainBinding
    private var voiceService: VoiceChangerService? = null
    private var bound = false

    private val speakers = listOf("anushka", "manisha", "vidya", "abhilasha")

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as VoiceChangerService.LocalBinder
            voiceService = binder.getService()
            voiceService?.setListener(this@MainActivity)
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            voiceService?.setListener(null)
            voiceService = null
            bound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true
        if (micGranted) {
            startServicePipeline()
        } else {
            Toast.makeText(this, "Microphone permission is required", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences("voice_prefs", Context.MODE_PRIVATE)
        binding.etApiKey.setText(prefs.getString("api_key", ""))

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, speakers)
        binding.spinnerSpeaker.adapter = adapter

        binding.seekPace.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pace = 0.7 + (progress / 100.0)
                binding.tvPaceValue.text = String.format("Pace: %.2fx", pace)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnToggle.setOnClickListener {
            if (voiceService?.isCurrentlyRunning() == true) {
                voiceService?.stopVoiceChanger()
            } else {
                checkPermissionsAndStart()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Intent(this, VoiceChangerService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        if (bound) {
            voiceService?.setListener(null)
            unbindService(serviceConnection)
            bound = false
        }
    }

    private fun checkPermissionsAndStart() {
        val key = binding.etApiKey.text?.toString()?.trim().orEmpty()
        if (key.isEmpty()) {
            Toast.makeText(this, "Please enter your Sarvam AI API key", Toast.LENGTH_SHORT).show()
            return
        }
        getSharedPreferences("voice_prefs", Context.MODE_PRIVATE)
            .edit().putString("api_key", key).apply()

        val required = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            required.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            startServicePipeline()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startServicePipeline() {
        val key = binding.etApiKey.text?.toString()?.trim().orEmpty()
        val selectedSpeaker = binding.spinnerSpeaker.selectedItem?.toString() ?: "anushka"
        val pace = 0.7 + (binding.seekPace.progress / 100.0)

        val intent = Intent(this, VoiceChangerService::class.java)
        ContextCompat.startForegroundService(this, intent)
        voiceService?.startVoiceChanger(key, selectedSpeaker, pace)
    }

    override fun onStatusChanged(status: String) {
        binding.tvStatus.text = "Status: $status"
    }

    override fun onTranscriptUpdated(transcript: String) {
        binding.tvTranscript.text = transcript
    }

    override fun onRunningStateChanged(running: Boolean) {
        binding.btnToggle.text = if (running) "Stop Voice Changer" else "Start Voice Changer"
    }
}
