package com.jarvis.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import android.os.Bundle

class MainActivity : AppCompatActivity() {

    private val permissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.CALL_PHONE)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var apiKey: EditText
    private lateinit var model: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        toggle = findViewById(R.id.toggle)
        apiKey = findViewById(R.id.apiKey)
        model = findViewById(R.id.model)
        apiKey.setText(Prefs.apiKey(this))
        model.setText(Prefs.model(this))

        findViewById<SeekBar>(R.id.sensitivity).apply {
            progress = ((Prefs.threshold(this@MainActivity) - 0.15f) * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) Prefs.setThreshold(this@MainActivity, 0.15f + p / 100f)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        findViewById<Button>(R.id.save).setOnClickListener {
            Prefs.save(this, apiKey.text.toString(), model.text.toString())
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.perms).setOnClickListener { askPermissions.launch(permissions) }
        findViewById<Button>(R.id.overlay).setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        findViewById<Button>(R.id.battery).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        }
        toggle.setOnClickListener {
            if (JarvisService.running) {
                startService(Intent(this, JarvisService::class.java).setAction(JarvisService.ACTION_STOP))
            } else if (!hasPermissions()) {
                askPermissions.launch(permissions)
            } else {
                ContextCompat.startForegroundService(this, Intent(this, JarvisService::class.java))
            }
            toggle.postDelayed({ refresh() }, 600)
        }
        findViewById<Button>(R.id.talk).setOnClickListener {
            if (!hasPermissions()) {
                askPermissions.launch(permissions)
            } else {
                ContextCompat.startForegroundService(
                    this, Intent(this, JarvisService::class.java).setAction(JarvisService.ACTION_TRIGGER)
                )
                toggle.postDelayed({ refresh() }, 600)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        ticker.run()
    }

    override fun onPause() {
        toggle.removeCallbacks(ticker)
        super.onPause()
    }

    private val ticker = object : Runnable {
        override fun run() {
            val diag = findViewById<TextView>(R.id.diag)
            diag.text = if (JarvisService.running) {
                buildString {
                    appendLine("mic level : %5.0f %s".format(Diag.rms, if (Diag.chunks > 12 && Diag.rms < 1f) "⚠ mic silent/blocked" else ""))
                    appendLine("wake score: %.2f   peak(8s): %.2f".format(Diag.score, Diag.peak))
                    appendLine("trigger at: %.2f".format(Prefs.threshold(this@MainActivity)))
                    append("cpu/chunk : %.0f ms %s".format(Diag.ms, if (Diag.ms > 70f) "⚠ too slow for real time" else "(budget 80)"))
                }
            } else "Start Jarvis to see live mic/wake diagnostics."
            toggle.postDelayed(this, 300)
        }
    }

    private fun hasPermissions() = permissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun refresh() {
        fun mark(ok: Boolean) = if (ok) "✅" else "❌"
        val battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        status.text = buildString {
            appendLine("${mark(JarvisService.running)} Jarvis is ${if (JarvisService.running) "listening for “Hey Jarvis”" else "stopped"}")
            appendLine("${mark(hasPermissions())} Permissions")
            appendLine("${mark(Settings.canDrawOverlays(this@MainActivity))} Display over other apps")
            append("${mark(battery)} Unrestricted background activity")
        }
        toggle.text = if (JarvisService.running) "Stop Jarvis" else "Start Jarvis"
    }
}
