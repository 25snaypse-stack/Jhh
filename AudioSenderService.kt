package com.zerolag.audio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

class AudioSenderService : Service() {

    companion object {
        const val ACTION_START = "com.zerolag.audio.SENDER_START"
        const val ACTION_STOP = "com.zerolag.audio.SENDER_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_TARGET_IP = "target_ip"
        private const val NOTIF_ID = 101
    }

    private val running = AtomicBoolean(false)
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var udpSocket: DatagramSocket? = null
    private var discoverySocket: DatagramSocket? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var targetAddress: InetAddress? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopStreaming(removeForeground = true)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_START) {
            // Android 14+ requires startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection()
            createNotificationChannel()
            val notif = buildNotification("Streaming Tablet audio (UDP)...")
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            val manualIp = intent.getStringExtra(EXTRA_TARGET_IP)?.trim().orEmpty()

            if (resultData == null) {
                stopStreaming(removeForeground = true)
                stopSelf()
                return START_NOT_STICKY
            }

            startStreaming(resultCode, resultData, manualIp)
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startStreaming(resultCode: Int, resultData: Intent, manualIp: String) {
        stopStreaming(removeForeground = false)
        running.set(true)
        AudioConfig.isSenderRunning = true

        acquireLocks()

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try {
            mpManager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            AudioConfig.statusText = "Projection error: ${e.message}"
            AudioConfig.notifyUi()
            null
        }
        if (mp == null) {
            stopStreaming(removeForeground = true)
            stopSelf()
            return
        }
        mediaProjection = mp

        // Required on Android 14+ before capturing from MediaProjection
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopStreaming(removeForeground = true)
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        if (manualIp.isNotEmpty()) {
            Thread {
                try {
                    targetAddress = InetAddress.getByName(manualIp)
                    AudioConfig.statusText = "Sender Active -> $manualIp"
                    AudioConfig.notifyUi()
                } catch (_: Exception) {
                    AudioConfig.statusText = "Invalid IP: $manualIp"
                    AudioConfig.notifyUi()
                }
            }.start()
        } else {
            AudioConfig.statusText = "Sender Active (Phone dhoond raha hai...)"
            AudioConfig.notifyUi()
        }

        // Listen for Receiver auto-discovery beacons
        startDiscoveryListener(allowOverride = manualIp.isEmpty())

        val recorder = try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AudioConfig.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                AudioConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuf, AudioConfig.PAYLOAD_SIZE * 4)

            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        } catch (e: Exception) {
            AudioConfig.statusText = "AudioRecord error: ${e.message}"
            AudioConfig.notifyUi()
            stopStreaming(removeForeground = true)
            stopSelf()
            return
        }

        audioRecord = recorder

        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                val socket = DatagramSocket().apply {
                    sendBufferSize = 8192
                    // Expedited Forwarding (DSCP EF) for Wi-Fi WMM voice priority
                    try { trafficClass = 0xB8 } catch (_: Exception) {}
                }
                udpSocket = socket

                recorder.startRecording()

                val packetBuf = ByteArray(AudioConfig.PACKET_SIZE)
                var seq = 0
                var packetsSentThisSec = 0
                var lastStatTime = System.currentTimeMillis()

                while (running.get()) {
                    var offset = AudioConfig.HEADER_SIZE
                    var remaining = AudioConfig.PAYLOAD_SIZE
                    var readFailed = false

                    while (remaining > 0 && running.get()) {
                        val read = recorder.read(
                            packetBuf,
                            offset,
                            remaining,
                            AudioRecord.READ_BLOCKING
                        )
                        if (read <= 0) {
                            readFailed = true
                            break
                        }
                        offset += read
                        remaining -= read
                    }

                    if (readFailed || !running.get()) break

                    val dest = targetAddress
                    if (dest != null) {
                        val s = seq++
                        packetBuf[0] = (s ushr 24).toByte()
                        packetBuf[1] = (s ushr 16).toByte()
                        packetBuf[2] = (s ushr 8).toByte()
                        packetBuf[3] = s.toByte()

                        val pkt = DatagramPacket(
                            packetBuf,
                            AudioConfig.PACKET_SIZE,
                            dest,
                            AudioConfig.AUDIO_PORT
                        )
                        try {
                            socket.send(pkt)
                            packetsSentThisSec++
                        } catch (_: Exception) {
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastStatTime >= 1000) {
                        val kbps = (packetsSentThisSec * AudioConfig.PACKET_SIZE * 8) / 1000
                        val targetLabel = dest?.hostAddress ?: "Waiting for Phone..."
                        AudioConfig.statsText = "Sending: $packetsSentThisSec pkt/s (~$kbps kbps) -> $targetLabel"
                        AudioConfig.notifyUi()
                        packetsSentThisSec = 0
                        lastStatTime = now
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    AudioConfig.statusText = "Sender error: ${e.message}"
                    AudioConfig.notifyUi()
                }
            } finally {
                stopStreaming(removeForeground = true)
                stopSelf()
            }
        }, "ZeroLagSenderThread").start()
    }

    private fun startDiscoveryListener(allowOverride: Boolean) {
        Thread({
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(AudioConfig.DISCOVERY_PORT))
                    soTimeout = 1000
                }
                discoverySocket = sock
                val buf = ByteArray(128)
                val pkt = DatagramPacket(buf, buf.size)

                while (running.get()) {
                    try {
                        sock.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length).trim()
                        if (msg == AudioConfig.BEACON_MSG) {
                            val ip = pkt.address.hostAddress ?: continue
                            AudioConfig.discoveredReceiverIp = ip
                            if (allowOverride || targetAddress == null) {
                                targetAddress = pkt.address
                                AudioConfig.statusText = "Connected to Phone: $ip"
                                AudioConfig.notifyUi()
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }, "SenderDiscoveryThread").start()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZeroLag::SenderWake").apply {
                acquire()
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "ZeroLag::SenderWifi").apply {
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun stopStreaming(removeForeground: Boolean) {
        val wasRunning = running.getAndSet(false)
        try { discoverySocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        discoverySocket = null
        udpSocket = null
        audioRecord = null
        mediaProjection = null
        targetAddress = null
        releaseLocks()

        if (removeForeground) {
            if (wasRunning || AudioConfig.isSenderRunning) {
                AudioConfig.isSenderRunning = false
                AudioConfig.statusText = "Idle"
                AudioConfig.statsText = "Stream stopped"
                AudioConfig.notifyUi()
            }
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        stopStreaming(removeForeground = true)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            AudioConfig.NOTIF_CHANNEL_ID,
            "ZeroLag Audio Streaming",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, AudioConfig.NOTIF_CHANNEL_ID)
            .setContentTitle("ZeroLag Audio — Sender")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
