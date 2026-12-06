package com.example.hindivoicechanger

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Base64
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

class VoiceChangerService : Service() {

    interface Listener {
        fun onStatusChanged(status: String)
        fun onTranscriptUpdated(transcript: String)
        fun onRunningStateChanged(running: Boolean)
    }

    inner class LocalBinder : Binder() {
        fun getService(): VoiceChangerService = this@VoiceChangerService
    }

    private val binder = LocalBinder()
    private var listener: Listener? = null

    private val sampleRate = 16000
    private val outSampleRate = 22050
    private var isRunning = false
    private var apiKey: String = ""
    private var speaker: String = "anushka"
    private var pace: Double = 1.0

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var webSocket: WebSocket? = null
    private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val httpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val channelId = "hindi_voice_changer_channel"
    private val notificationId = 1001

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    fun setListener(l: Listener?) {
        listener = l
        listener?.onRunningStateChanged(isRunning)
    }

    fun isCurrentlyRunning(): Boolean = isRunning

    @SuppressLint("MissingPermission")
    fun startVoiceChanger(key: String, selectedSpeaker: String, speechPace: Double) {
        if (isRunning) return
        apiKey = key.trim()
        speaker = selectedSpeaker
        pace = speechPace
        isRunning = true

        startForeground(notificationId, buildNotification("Listening for Hindi speech..."))
        listener?.onRunningStateChanged(true)
        listener?.onStatusChanged("Initializing audio & WebSocket...")

        configureAudioRouting()
        setupAudioPlayback()
        connectSttWebSocket()

        val minBufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1024)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBufferSize * 2
        )

        try {
            audioRecord?.startRecording()
        } catch (e: Exception) {
            listener?.onStatusChanged("Mic error: ${e.message}")
            stopVoiceChanger()
            return
        }

        scope.launch {
            val buffer = ByteArray(minBufferSize)
            while (isRunning) {
                val readBytes = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                if (readBytes > 0 && webSocket != null) {
                    val base64Audio = Base64.encodeToString(
                        buffer.copyOf(readBytes),
                        Base64.NO_WRAP
                    )
                    val payload = JSONObject().apply {
                        put("audio", JSONObject().apply {
                            put("data", base64Audio)
                            put("sample_rate", sampleRate)
                            put("encoding", "audio/wav")
                        })
                    }
                    webSocket?.send(payload.toString())
                }
            }
        }
    }

    private fun configureAudioRouting() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    private fun connectSttWebSocket() {
        val request = Request.Builder()
            .url("wss://api.sarvam.ai/speech-to-text/ws?language-code=hi-IN&model=saaras:v3&vad_signals=true")
            .addHeader("api-subscription-key", apiKey)
            .build()

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch(Dispatchers.Main) {
                    listener?.onStatusChanged("Connected (Hindi hi-IN). Speak now...")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    val transcript = json.optJSONObject("data")?.optString("transcript", "") ?: ""
                    val msgType = json.optString("type", "")

                    if (transcript.isNotBlank()) {
                        scope.launch(Dispatchers.Main) {
                            listener?.onTranscriptUpdated(transcript)
                        }
                        if (msgType == "data") {
                            scope.launch {
                                synthesizeAndPlayHindiFemale(transcript)
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scope.launch(Dispatchers.Main) {
                    listener?.onStatusChanged("WebSocket error: ${t.message ?: "Connection failed"}")
                }
            }
        })
    }

    private fun synthesizeAndPlayHindiFemale(hindiText: String) {
        try {
            scope.launch(Dispatchers.Main) {
                listener?.onStatusChanged("Synthesizing Indian female voice...")
            }
            val url = URL("https://api.sarvam.ai/text-to-speech")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("api-subscription-key", apiKey)
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 10000
                readTimeout = 15000
                doOutput = true
            }

            val body = JSONObject().apply {
                put("text", hindiText)
                put("target_language_code", "hi-IN")
                put("speaker", speaker)
                put("model", "bulbul:v3")
                put("pace", pace)
                put("speech_sample_rate", outSampleRate)
                put("output_audio_codec", "linear16")
            }

            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            if (conn.responseCode == 200) {
                val responseText = conn.inputStream.bufferedReader().readText()
                val responseJson = JSONObject(responseText)
                val audios = responseJson.optJSONArray("audios")
                if (audios != null && audios.length() > 0) {
                    val base64Pcm = audios.getString(0)
                    val pcmBytes = Base64.decode(base64Pcm, Base64.DEFAULT)
                    val offset = if (pcmBytes.size > 44) 44 else 0
                    audioTrack?.write(pcmBytes, offset, pcmBytes.size - offset)
                }
                scope.launch(Dispatchers.Main) {
                    listener?.onStatusChanged("Listening for Hindi speech...")
                }
            } else {
                val errMsg = conn.errorStream?.bufferedReader()?.readText() ?: "HTTP ${conn.responseCode}"
                scope.launch(Dispatchers.Main) {
                    listener?.onStatusChanged("TTS error: $errMsg")
                }
            }
            conn.disconnect()
        } catch (e: Exception) {
            scope.launch(Dispatchers.Main) {
                listener?.onStatusChanged("Playback error: ${e.message}")
            }
        }
    }

    private fun setupAudioPlayback() {
        val minOutBuffer = AudioTrack.getMinBufferSize(
            outSampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(outSampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minOutBuffer * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()
    }

    fun stopVoiceChanger() {
        isRunning = false
        try {
            webSocket?.close(1000, "Stopped")
        } catch (_: Exception) {
        }
        webSocket = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null

        scope.cancel()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        stopForeground(STOP_FOREGROUND_REMOVE)
        listener?.onRunningStateChanged(false)
        listener?.onStatusChanged("Stopped")
    }

    override fun onDestroy() {
        stopVoiceChanger()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Hindi Voice Changer",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Hindi Voice Changer Active")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
}
