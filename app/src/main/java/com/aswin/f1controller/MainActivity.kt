package com.aswin.f1controller

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.max

class MainActivity : Activity() {
    private val pad = Pad()
    private val dash = Dash()
    private lateinit var set: Settings
    private lateinit var links: Links
    private lateinit var steering: Steering
    private lateinit var view: ControllerView
    private var vibrator: Vibrator? = null
    private var lastAmp = 0
    private var lastBuzz = 0L
    private var dialog: AlertDialog? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        set = Settings(this)
        @Suppress("DEPRECATION")
        vibrator = getSystemService(VIBRATOR_SERVICE) as? Vibrator
        links = Links(this, pad, dash, ::rumble)
        steering = Steering(this, set) { v -> if (view.tiltSteers && dialog == null) { pad.lx = v; links.poke() } }
        view = ControllerView(this, pad, dash, set, links, { steering.centreNow() }, ::openSettings)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        setContentView(view)
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
    }

    override fun onStart() { super.onStart(); links.start() }

    override fun onResume() {
        super.onResume()
        @Suppress("DEPRECATION")
        steering.rotation = windowManager.defaultDisplay.rotation
        steering.start()
        fullscreen()
    }

    override fun onPause() {
        steering.stop()
        view.releaseAll()               // nothing stays pressed when the app is covered
        vibrator?.cancel()
        super.onPause()
    }

    override fun onStop() { links.stop(); super.onStop() }

    override fun onWindowFocusChanged(has: Boolean) {
        super.onWindowFocusChanged(has)
        if (has) {
            @Suppress("DEPRECATION")
            steering.rotation = windowManager.defaultDisplay.rotation
            fullscreen()
        } else view.releaseAll()
    }

    private fun fullscreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val bit = when (e.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> Btn.A
            KeyEvent.KEYCODE_VOLUME_DOWN -> Btn.X
            else -> 0
        }
        if (bit != 0 && set.volumeGears && view.race) {
            if (e.repeatCount == 0) view.key(bit, e.action == KeyEvent.ACTION_DOWN)
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // An accidental back swipe must not end the race.
        if (dialog != null) return
        dialog = AlertDialog.Builder(this).setTitle("Close the controller?")
            .setPositiveButton("Close") { _, _ -> finish() }.setNegativeButton("Keep driving", null)
            .setOnDismissListener { dialog = null; fullscreen() }.show()
    }

    /** The PC repeats the rumble level 30 times a second. */
    private fun rumble(large: Int, small: Int) {
        val v = vibrator ?: return
        val amp = (max(large, small * 6 / 10) * set.rumble / 100).coerceIn(0, 255)
        val now = SystemClock.elapsedRealtime()
        if (amp < 4) { if (lastAmp != 0) { lastAmp = 0; v.cancel() }; return }
        if (kotlin.math.abs(amp - lastAmp) < 12 && now - lastBuzz < 150) return
        lastAmp = amp; lastBuzz = now
        v.vibrate(VibrationEffect.createOneShot(220, amp))
    }

    private fun openSettings() {
        if (dialog != null) return
        view.releaseAll()
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), (8 * dp).toInt()) }

        fun slider(name: String, unit: String, min: Int, max: Int, value: Int, save: (Int) -> Unit) {
            val t = TextView(this).apply { textSize = 15f; setPadding(0, (12 * dp).toInt(), 0, 0); text = "$name: $value$unit" }
            val s = SeekBar(this).apply { this.max = max - min; progress = value - min }
            s.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, p: Int, user: Boolean) { save(p + min); t.text = "$name: ${p + min}$unit" }
                override fun onStartTrackingTouch(b: SeekBar) {}
                override fun onStopTrackingTouch(b: SeekBar) {}
            })
            box.addView(t); box.addView(s)
        }
        fun check(name: String, value: Boolean, save: (Boolean) -> Unit) = box.addView(CheckBox(this).apply {
            text = name; isChecked = value; setOnCheckedChangeListener { _, v -> save(v) }
        })

        check("Steer by dragging on the screen (instead of tilting)", set.touchSteer) { set.touchSteer = it }
        slider("Tilt for full steering lock (lower is sharper)", "°", 20, 75, set.lock) { set.lock = it }
        slider("Softness near the centre", "%", 0, 100, set.curve) { set.curve = it }
        slider("Smoothing", "%", 0, 100, set.smooth) { set.smooth = it }
        slider("Cancel the game's steering dead zone", "%", 0, 25, set.antiDead) { set.antiDead = it }
        slider("Vibration", "%", 0, 100, set.rumble) { set.rumble = it }
        check("Volume keys change gear", set.volumeGears) { set.volumeGears = it }
        check("Swap the gear buttons (up on the right, down on the left)", set.swapGears) { set.swapGears = it }
        check("Pedals are on/off instead of gradual", set.onOffPedals) { set.onOffPedals = it }
        check("Click feel on buttons", set.clicks) { set.clicks = it }
        if (!steering.available) box.addView(TextView(this).apply { text = "This phone has no motion sensor. Use dragging to steer." })

        dialog = AlertDialog.Builder(this).setTitle("Settings").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done", null)
            .setOnDismissListener { dialog = null; view.rebuild(); fullscreen() }.show()
    }
}
