package com.rodywake

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    private lateinit var tvStatus: TextView
    private lateinit var tvThreshold: TextView
    private var threshold = 0.65f

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val msg = intent?.getStringExtra("msg") ?: return
            tvStatus.text = msg
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvThreshold = findViewById(R.id.tvThreshold)
        val rgModel = findViewById<RadioGroup>(R.id.rgModel)
        val sbThreshold = findViewById<SeekBar>(R.id.sbThreshold)
        val btnStart = findViewById<Button>(R.id.btnStart)
        val btnStop = findViewById<Button>(R.id.btnStop)
        val btnTestMuse = findViewById<Button>(R.id.btnTestMuse)
        val btnAccessibility = findViewById<Button>(R.id.btnAccessibility)

        sbThreshold.progress = 65
        tvThreshold.text = "감도 기준: 0.65 (낮을수록 잘 반응)"
        rgModel.setOnCheckedChangeListener { _, checkedId ->
            val p = if (checkedId == R.id.rbRody) 65 else 30
            sbThreshold.progress = p
        }
        sbThreshold.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                threshold = maxOf(10, progress) / 100f
                tvThreshold.text = "감도 기준: ${String.format("%.2f", threshold)} (낮을수록 잘 반응)"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnStart.setOnClickListener {
            if (!ensurePermissions()) return@setOnClickListener
            val modelFile = when (rgModel.checkedRadioButtonId) {
                R.id.rbRody -> "rody_ya_v0.1.onnx"
                R.id.rbJarvis -> "hey_jarvis_v0.1.onnx"
                else -> "alexa_v0.1.onnx"
            }
            val svc = Intent(this, WakeService::class.java).apply {
                putExtra("modelFile", modelFile)
                putExtra("threshold", threshold)
                putExtra("targetPkg", "com.facebook.aura")
            }
            ContextCompat.startForegroundService(this, svc)
            tvStatus.text = "시작 중... ($modelFile)"
        }

        btnStop.setOnClickListener {
            stopService(Intent(this, WakeService::class.java))
            tvStatus.text = "중지됨"
        }

        btnTestMuse.setOnClickListener {
            RodyAccessibilityService.triggerAutoCallAndMaximize()
            val launch = packageManager.getLaunchIntentForPackage("com.facebook.aura")
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
            } else {
                Toast.makeText(this, "Muse 앱(com.facebook.aura)을 찾을 수 없습니다.", Toast.LENGTH_SHORT).show()
            }
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(WakeService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        super.onStop()
    }

    private fun ensurePermissions(): Boolean {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
            return false
        }
        return true
    }
}
