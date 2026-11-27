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
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AudioReceiverService : Service() {

    companion object {
        const val ACTION_START = "com.zerolag.audio.RECEIVER_START"
        const val ACTION_STOP = "com.zerolag.audio.RECEIVER_STOP"
        private const val NOTIF_ID = 102
    }

    private val running = AtomicBoolean(false)
    private var udpSocket: DatagramSocket? = null
    private var audioTrack: AudioTrack? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val pcmQueue = ArrayBlockingQueue<ByteArray>(32)
    private val droppedPackets = AtomicInteger(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopReceiving(removeForeground = true)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_START) {
            createNotificationChannel()
            val notif = buildNotification("Listening for Tablet audio...")
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            startReceiving()
        }
        return START_NOT_STICKY
    }

    private fun startReceiving() {
        stopReceiving(removeForeground = false)
        running.set(true)
        pcmQueue.clear()
        droppedPackets.set(0)
        AudioConfig.isReceiverRunning = true

        val myIp = AudioConfig.getLocalIpAddress()
        AudioConfig.statusText = "Receiver Listening ($myIp)"
        AudioConfig.statsText = "Tablet se connect hone ka wait..."
        AudioConfig.notifyUi()

        acquireLocks()

        val minBuf = maxOf(
            AudioTrack.getMinBufferSize(
                AudioConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ),
            AudioConfig.PAYLOAD_SIZE * 2
        )

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AudioConfig.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        audioTrack = track

        // Thread 1: UDP Network Receiver (drops stale packets so latency NEVER drifts up)
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 16384
                    bind(InetSocketAddress(AudioConfig.AUDIO_PORT))
                    soTimeout = 500
                }
                udpSocket = socket

                val recvBuf = ByteArray(AudioConfig.PACKET_SIZE)
                val packet = DatagramPacket(recvBuf, recvBuf.size)
                var lastSeq = -1
                var rxCountThisSec = 0
                var lastStatTime = System.currentTimeMillis()
                var lastSenderIp = ""

                while (running.get()) {
                    try {
                        socket.receive(packet)
                        if (packet.length != AudioConfig.PACKET_SIZE) continue

                        val seq = ((recvBuf[0].toInt() and 0xFF) shl 24) or
                            ((recvBuf[1].toInt() and 0xFF) shl 16) or
                            ((recvBuf[2].toInt() and 0xFF) shl 8) or
                            (recvBuf[3].toInt() and 0xFF)

                        // Drop late out-of-order packets (allow stream reset if seq drops sharply)
                        if (lastSeq != -1 && seq < lastSeq && (lastSeq - seq) < 100) {
                            droppedPackets.incrementAndGet()
                            continue
                        }
                        lastSeq = seq
                        lastSenderIp = packet.address.hostAddress ?: ""

                        val pcm = ByteArray(AudioConfig.PAYLOAD_SIZE)
                        System.arraycopy(recvBuf, AudioConfig.HEADER_SIZE, pcm, 0, AudioConfig.PAYLOAD_SIZE)

                        val cap = AudioConfig.maxQueuePackets.coerceIn(2, 16)
                        while (pcmQueue.size >= cap) {
                            pcmQueue.poll()
                            droppedPackets.incrementAndGet()
                        }
                        pcmQueue.offer(pcm)
                        rxCountThisSec++
                    } catch (_: Exception) {
                        // Socket timeout or stopped
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastStatTime >= 1000) {
                        val bufMs = pcmQueue.size * 5
                        val targetMs = AudioConfig.maxQueuePackets * 5
                        if (rxCountThisSec > 0) {
                            AudioConfig.statusText = "Playing from $lastSenderIp"
                            AudioConfig.statsText = "RX: $rxCountThisSec pkt/s | Queue: ~${bufMs}ms (Max ${targetMs}ms) | Drop: ${droppedPackets.get()}"
                        } else {
                            AudioConfig.statusText = "Receiver Ready (${AudioConfig.getLocalIpAddress()})"
                            AudioConfig.statsText = "Waiting for Tablet stream..."
                        }
                        AudioConfig.notifyUi()
                        rxCountThisSec = 0
                        lastStatTime = now
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    AudioConfig.statusText = "Receiver error: ${e.message}"
                    AudioConfig.notifyUi()
                }
            }
        }, "ZeroLagReceiverNetThread").start()

        // Thread 2: Ultra-Low Latency AudioTrack Playback Thread
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                track.play()
                while (running.get()) {
                    val pcm = pcmQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                }
            } catch (_: Exception) {
            }
        }, "ZeroLagReceiverPlayThread").start()

        // Thread 3: Auto-Discovery Beacon (so Tablet finds this Phone automatically)
        Thread({
            var beaconSock: DatagramSocket? = null
            try {
                beaconSock = DatagramSocket().apply { broadcast = true }
                val payload = AudioConfig.BEACON_MSG.toByteArray()
                while (running.get()) {
                    val targets = AudioConfig.getBroadcastAddresses()
                    for (addr in targets) {
                        try {
                            val pkt = DatagramPacket(payload, payload.size, addr, AudioConfig.DISCOVERY_PORT)
                            beaconSock.send(pkt)
                        } catch (_: Exception) {
                        }
                    }
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { beaconSock?.close() } catch (_: Exception) {}
            }
        }, "ZeroLagBeaconThread").start()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZeroLag::ReceiverWake").apply {
                acquire()
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "ZeroLag::ReceiverWifi").apply {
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

    private fun stopReceiving(removeForeground: Boolean) {
        val wasRunning = running.getAndSet(false)
        try { udpSocket?.close() } catch (_: Exception) {}
        try { audioTrack?.pause() } catch (_: Exception) {}
        try { audioTrack?.flush() } catch (_: Exception) {}
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        udpSocket = null
        audioTrack = null
        pcmQueue.clear()
        releaseLocks()

        if (removeForeground) {
            if (wasRunning || AudioConfig.isReceiverRunning) {
                AudioConfig.isReceiverRunning = false
                AudioConfig.statusText = "Idle"
                AudioConfig.statsText = "Receiver stopped"
                AudioConfig.notifyUi()
            }
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        stopReceiving(removeForeground = true)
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
            .setContentTitle("ZeroLag Audio — Receiver")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
