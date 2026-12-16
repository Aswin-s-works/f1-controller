package com.aswin.f1controller

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Turns phone tilt into steering.
 *
 * The angle is how far the long side of the phone leans away from level, which works the same
 * whether the phone is held upright or leaned back. It is measured against gravity using the
 * gyro + accelerometer fusion sensor, so it is quick and never drifts.
 */
class Steering(ctx: Context, private val s: Settings, private val onAngle: (Float) -> Unit) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var thread: HandlerThread? = null
    private val m = FloatArray(9)
    private var last = 0L
    private var value = 0f
    private var speed = 0f
    @Volatile private var centre = 0f
    @Volatile private var recentre = false
    @Volatile var rotation = Surface.ROTATION_90

    val available get() = sensor != null

    fun start() {
        if (thread != null || sensor == null) return
        last = 0
        val t = HandlerThread("steering", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        thread = t
        sm.registerListener(this, sensor, 5000, 0, Handler(t.looper))     // 200 times a second
    }

    fun stop() {
        sm.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    /** Makes the present position "straight ahead". */
    fun centreNow() { recentre = true }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        val upY = if (e.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(m, e.values)
            m[7]
        } else {
            val (x, y, z) = e.values
            y / sqrt(x * x + y * y + z * z).coerceAtLeast(.01f)
        }
        var deg = asin(upY.coerceIn(-1f, 1f)) * 180f / PI.toFloat()
        if (rotation == Surface.ROTATION_270) deg = -deg
        if (recentre) { recentre = false; centre = deg; last = 0 }
        onAngle(shape(filter(deg - centre, e.timestamp)))
    }

    /** One Euro filter: steady when held still, no lag when turned quickly. */
    private fun filter(x: Float, t: Long): Float {
        val dt = (t - last) / 1e9f
        if (last == 0L || dt <= 0f || dt > .2f) { last = t; value = x; speed = 0f; return x }
        last = t
        speed += alpha(8f, dt) * ((x - value) / dt - speed)
        val minCut = 12f * (1f - s.smooth / 100f).pow(2) + 1f
        value += alpha(minCut + .25f * abs(speed), dt) * (x - value)
        return value
    }

    private fun alpha(cut: Float, dt: Float): Float { val r = 2f * PI.toFloat() * cut * dt; return r / (r + 1f) }

    private fun shape(deg: Float): Float = shape(deg / s.lock, s)

    companion object {
        fun shape(x: Float, s: Settings): Float {
            val a = abs(x).coerceAtMost(1f)
            if (a < .008f) return 0f
            val curved = a.pow(1f + s.curve / 100f)
            val anti = s.antiDead / 100f
            return sign(x) * (anti + (1f - anti) * curved)
        }
    }
}
