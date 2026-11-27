package com.zerolag.audio

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_MEDIA_PROJECTION = 1002
    }

    private lateinit var tvIp: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvBufferLabel: TextView
    private lateinit var etTargetIp: EditText
    private lateinit var btnReceiver: Button
    private lateinit var btnSender: Button

    private val idleScanning = AtomicBoolean(false)
    private var idleScanSocket: DatagramSocket? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0F172A")
        window.navigationBarColor = Color.parseColor("#0F172A")

        buildUi()
        AudioConfig.onStateChanged = { runOnUiThread { refreshUi() } }
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        if (!AudioConfig.isSenderRunning && !AudioConfig.isReceiverRunning) {
            startIdleDiscovery()
        }
    }

    override fun onPause() {
        super.onPause()
        stopIdleDiscovery()
    }

    override fun onDestroy() {
        AudioConfig.onStateChanged = null
        stopIdleDiscovery()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(colorHex: String, radiusDp: Int = 16): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        // Header
        val title = TextView(this).apply {
            text = "ZeroLag Audio"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        val subtitle = TextView(this).apply {
            text = "100% Offline Local UDP • Raw 48kHz PCM • Zero Time Limit"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(20))
        }
        root.addView(title)
        root.addView(subtitle)

        // Status Card
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#1E293B")
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        tvIp = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        }
        tvStatus = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, dp(6), 0, dp(2))
        }
        tvStats = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        statusCard.addView(tvIp)
        statusCard.addView(tvStatus)
        statusCard.addView(tvStats)
        root.addView(statusCard)

        // Card 1: Receiver Mode (Phone with Earphones)
        val rxCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#1E293B")
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        val rxTitle = TextView(this).apply {
            text = "1. PHONE (Receiver — Earphones)"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
        }
        val rxDesc = TextView(this).apply {
            text = "Phone mein 5 GHz Hotspot ON karein (data OFF rakh sakte hain) aur yahan Start dabayein."
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(6), 0, dp(12))
        }
        tvBufferLabel = TextView(this).apply {
            text = "Latency Buffer: ${AudioConfig.maxQueuePackets * 5} ms (Ultra-Low)"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(6))
        }
        val seekBar = SeekBar(this).apply {
            max = 10 // 2..12 packets -> 10ms..60ms
            progress = AudioConfig.maxQueuePackets - 2
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val packets = p + 2
                    AudioConfig.maxQueuePackets = packets
                    val ms = packets * 5
                    val tag = when {
                        ms <= 15 -> "Extreme Low"
                        ms <= 25 -> "Ultra-Low"
                        ms <= 40 -> "Balanced"
                        else -> "Stable"
                    }
                    tvBufferLabel.text = "Latency Buffer: $ms ms ($tag)"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        btnReceiver = Button(this).apply {
            text = "START RECEIVER (PHONE)"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = cardBg("#10B981", 12)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(12)
            }
            setOnClickListener { toggleReceiver() }
        }
        rxCard.addView(rxTitle)
        rxCard.addView(rxDesc)
        rxCard.addView(tvBufferLabel)
        rxCard.addView(seekBar)
        rxCard.addView(btnReceiver)
        root.addView(rxCard)

        // Card 2: Sender Mode (Tablet playing Video)
        val txCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#1E293B")
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        val txTitle = TextView(this).apply {
            text = "2. TABLET (Sender — Video Device)"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#818CF8"))
        }
        val txDesc = TextView(this).apply {
            text = "Tablet ko Phone ke hotspot se connect karein. Phone ka IP auto-detect ho jayega, ya manually dalein:"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(6), 0, dp(10))
        }
        etTargetIp = EditText(this).apply {
            hint = "Phone IP (e.g. 192.168.43.1) — ya khali chhodein"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            background = cardBg("#0F172A", 10)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = InputType.TYPE_CLASS_PHONE
            singleLine = true
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        btnSender = Button(this).apply {
            text = "START SENDER (TABLET)"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = cardBg("#6366F1", 12)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(50))
            setOnClickListener { toggleSender() }
        }
        txCard.addView(txTitle)
        txCard.addView(txDesc)
        txCard.addView(etTargetIp)
        txCard.addView(btnSender)
        root.addView(txCard)

        // Tip Footer
        val tip = TextView(this).apply {
            text = "Pro Tip: Best sync ke liye wired earphones + 5 GHz hotspot use karein. Agar audio halka sa kat-ta hai toh buffer slider ko 25-30 ms par set karein."
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64748B"))
        }
        root.addView(tip)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun refreshUi() {
        tvIp.text = "My Local IP: ${AudioConfig.getLocalIpAddress()}"
        tvStatus.text = "Status: ${AudioConfig.statusText}"
        tvStats.text = AudioConfig.statsText

        if (AudioConfig.discoveredReceiverIp.isNotEmpty() && etTargetIp.text.isNullOrBlank()) {
            etTargetIp.setText(AudioConfig.discoveredReceiverIp)
        }

        if (AudioConfig.isReceiverRunning) {
            btnReceiver.text = "STOP RECEIVER"
            btnReceiver.background = cardBg("#EF4444", 12)
            btnSender.isEnabled = false
            btnSender.alpha = 0.4f
        } else {
            btnReceiver.text = "START RECEIVER (PHONE)"
            btnReceiver.background = cardBg("#10B981", 12)
            btnSender.isEnabled = true
            btnSender.alpha = 1f
        }

        if (AudioConfig.isSenderRunning) {
            btnSender.text = "STOP SENDER"
            btnSender.background = cardBg("#EF4444", 12)
            btnReceiver.isEnabled = false
            btnReceiver.alpha = 0.4f
        } else {
            btnSender.text = "START SENDER (TABLET)"
            btnSender.background = cardBg("#6366F1", 12)
            btnReceiver.isEnabled = true
            btnReceiver.alpha = 1f
        }
    }

    private fun toggleReceiver() {
        if (AudioConfig.isReceiverRunning) {
            val stopIntent = Intent(this, AudioReceiverService::class.java).apply {
                action = AudioReceiverService.ACTION_STOP
            }
            startService(stopIntent)
            startIdleDiscovery()
        } else {
            stopIdleDiscovery()
            requestNotificationPermissionIfNeeded()
            val startIntent = Intent(this, AudioReceiverService::class.java).apply {
                action = AudioReceiverService.ACTION_START
            }
            startForegroundService(startIntent)
        }
    }

    private fun toggleSender() {
        if (AudioConfig.isSenderRunning) {
            val stopIntent = Intent(this, AudioSenderService::class.java).apply {
                action = AudioSenderService.ACTION_STOP
            }
            startService(stopIntent)
            startIdleDiscovery()
        } else {
            val needed = mutableListOf<String>()
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (needed.isNotEmpty()) {
                requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
            } else {
                launchMediaProjectionPrompt()
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1003)
        }
    }

    private fun launchMediaProjectionPrompt() {
        stopIdleDiscovery()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                launchMediaProjectionPrompt()
            } else {
                Toast.makeText(this, "Internal audio capture ke liye Audio permission zaroori hai.", Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val targetIp = etTargetIp.text?.toString()?.trim().orEmpty()
                val startIntent = Intent(this, AudioSenderService::class.java).apply {
                    action = AudioSenderService.ACTION_START
                    putExtra(AudioSenderService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(AudioSenderService.EXTRA_RESULT_DATA, data)
                    putExtra(AudioSenderService.EXTRA_TARGET_IP, targetIp)
                }
                startForegroundService(startIntent)
            } else {
                Toast.makeText(this, "Audio capture permission cancel ho gayi.", Toast.LENGTH_SHORT).show()
                startIdleDiscovery()
            }
        }
    }

    private fun startIdleDiscovery() {
        if (idleScanning.getAndSet(true)) return
        Thread({
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(AudioConfig.DISCOVERY_PORT))
                    soTimeout = 1000
                }
                idleScanSocket = sock
                val buf = ByteArray(128)
                val pkt = DatagramPacket(buf, buf.size)
                while (idleScanning.get()) {
                    try {
                        sock.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length).trim()
                        if (msg == AudioConfig.BEACON_MSG) {
                            val ip = pkt.address.hostAddress ?: continue
                            if (ip != AudioConfig.getLocalIpAddress()) {
                                AudioConfig.discoveredReceiverIp = ip
                                runOnUiThread {
                                    if (etTargetIp.text.isNullOrBlank()) {
                                        etTargetIp.setText(ip)
                                    }
                                    tvStats.text = "Phone auto-detected: $ip"
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { idleScanSocket?.close() } catch (_: Exception) {}
                idleScanSocket = null
            }
        }, "IdleDiscoveryThread").start()
    }

    private fun stopIdleDiscovery() {
        idleScanning.set(false)
        try { idleScanSocket?.close() } catch (_: Exception) {}
        idleScanSocket = null
    }
}
