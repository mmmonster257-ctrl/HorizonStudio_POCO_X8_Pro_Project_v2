package com.example.horizonstudio

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread

/**
 * Хранит историю ориентации телефона (кватернион device->world) из гироскопного
 * rotation vector (гироскоп + акселерометр, без магнитометра) и умеет интерполировать
 * ориентацию на момент кадра камеры.
 */
class GyroTracker(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? =
        sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    val available get() = sensor != null
    val description: String
        get() = sensor?.let { "${it.name} (${it.stringType}), minDelay=${it.minDelay} us" } ?: "датчик ориентации не найден"

    private val cap = 1024
    private val ts = LongArray(cap)
    private val qs = DoubleArray(cap * 4)
    private var head = 0       // индекс следующей записи
    private var count = 0
    private val lock = Any()

    private var thread: HandlerThread? = null
    @Volatile var effectiveRateHz = 0f
        private set
    private var rateT0 = 0L
    private var rateN = 0

    fun start() {
        val s = sensor ?: return
        if (thread != null) return
        val t = HandlerThread("HS-Sensor").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        var ok = false
        try {
            ok = sm.registerListener(this, s, 2500, 0, h) // 400 Гц, нужен HIGH_SAMPLING_RATE_SENSORS
        } catch (_: Exception) { }
        if (!ok) sm.registerListener(this, s, SensorManager.SENSOR_DELAY_FASTEST, 0, h)
    }

    fun stop() {
        sm.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        val q = FloatArray(4)
        SensorManager.getQuaternionFromVector(q, e.values) // w, x, y, z
        synchronized(lock) {
            ts[head] = e.timestamp
            qs[head * 4] = q[0].toDouble(); qs[head * 4 + 1] = q[1].toDouble()
            qs[head * 4 + 2] = q[2].toDouble(); qs[head * 4 + 3] = q[3].toDouble()
            head = (head + 1) % cap
            if (count < cap) count++
        }
        if (rateT0 == 0L) rateT0 = e.timestamp
        rateN++
        if (e.timestamp - rateT0 > 1_000_000_000L) {
            effectiveRateHz = rateN * 1e9f / (e.timestamp - rateT0)
            rateT0 = e.timestamp; rateN = 0
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** Ориентация на момент timeNs (elapsedRealtime-ns). Возвращает false, если данных ещё нет. */
    fun orientationAt(timeNs: Long, out: DoubleArray): Boolean = synchronized(lock) {
        if (count == 0) return false
        val newest = (head - 1 + cap) % cap
        if (timeNs >= ts[newest]) { copy(newest, out); return true }
        var i = newest
        for (n in 1 until count) {
            val prev = (i - 1 + cap) % cap
            if (ts[prev] <= timeNs) {
                val span = (ts[i] - ts[prev]).toDouble()
                val t = if (span <= 0) 1.0 else (timeNs - ts[prev]) / span
                val a = doubleArrayOf(qs[prev * 4], qs[prev * 4 + 1], qs[prev * 4 + 2], qs[prev * 4 + 3])
                val b = doubleArrayOf(qs[i * 4], qs[i * 4 + 1], qs[i * 4 + 2], qs[i * 4 + 3])
                val r = Quat.nlerp(a, b, t)
                for (k in 0..3) out[k] = r[k]
                return true
            }
            i = prev
        }
        copy(i, out) // старше самой старой записи
        true
    }

    private fun copy(i: Int, out: DoubleArray) {
        out[0] = qs[i * 4]; out[1] = qs[i * 4 + 1]; out[2] = qs[i * 4 + 2]; out[3] = qs[i * 4 + 3]
    }
}
