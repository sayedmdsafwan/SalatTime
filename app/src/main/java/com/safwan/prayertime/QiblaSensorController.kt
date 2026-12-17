package com.safwan.prayertime

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Native replacement for index.html's DeviceOrientationEvent-driven Qibla
 * compass (see the "Native path" section of the Qibla Compass JS for the
 * counterpart this replaces). Uses real hardware sensor fusion —
 * [Sensor.TYPE_ROTATION_VECTOR] — which is the same primitive a phone's
 * own built-in compass app is built on, falling back to
 * [Sensor.TYPE_ACCELEROMETER] + [Sensor.TYPE_MAGNETIC_FIELD] fused via
 * [SensorManager.getRotationMatrix] only if rotation-vector hardware isn't
 * present.
 *
 * Lifecycle discipline mirrors the JS version's startCompass()/stopCompass()
 * battery hygiene exactly: [start] registers listeners at
 * [SensorManager.SENSOR_DELAY_GAME] (fast enough for a live compass, still
 * far below what would meaningfully affect battery), [stop] unregisters
 * them — callers are expected to call [stop] whenever the Qibla screen is
 * not visible (navigated away, app backgrounded, activity paused), same as
 * the JS side's discipline.
 */
class QiblaSensorController(
    private val context: Context,
    private val listener: Listener
) {

    interface Listener {
        /** [headingDeg] is a true (not magnetic) compass heading, 0-360,
         *  already screen-rotation-corrected AND magnetic-declination-
         *  corrected (see [setLocation]/[GeomagneticField] below) — the
         *  raw sensor fusion only ever produces a heading relative to
         *  MAGNETIC north, which can differ from true north by more than
         *  20° in some parts of the world; left uncorrected, the Qibla
         *  needle would silently point the wrong way by exactly that
         *  amount everywhere declination isn't ~0. */
        fun onHeading(headingDeg: Float)

        /** Fires once, the first time accuracy is known to be usable
         *  ([android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_LOW] or
         *  better) OR degrades back down to
         *  [android.hardware.SensorManager.SENSOR_STATUS_UNRELIABLE]. */
        fun onCalibrationStateChanged(calibrating: Boolean)

        /** No usable sensor hardware, or no reading arrived within the
         *  startup grace period — mirrors the JS fallback timer. */
        fun onUnavailable()
    }

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private var rotationVectorSensor: Sensor? = null
    private var accelerometerSensor: Sensor? = null
    private var magneticFieldSensor: Sensor? = null

    private var registered = false
    private var gotFirstReading = false

    // Some devices' rotation-vector fusion reports a heading that's
    // consistently off (not just noisy — a fixed wrong angle) on the very
    // FIRST sensor registration after the app/process starts, and only a
    // full unregister+register cycle clears it — which is exactly what
    // leaving the app and reopening it does (onPause()/onResume() call
    // stop()/start() again), and why that "fixed" it. Deliberately NOT
    // reset in stop(), so this only ever runs once per app process — see
    // onRotationMatrixReady() below, which performs that same
    // unregister+register cycle itself, automatically and invisibly, the
    // first time a reading actually arrives, so the user never has to
    // discover the leave-and-reopen workaround themselves.
    private var warmupDone = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var unavailableTimeoutRunnable: Runnable? = null

    // Fallback-path raw readings, fused via getRotationMatrix same as the
    // rotation-vector path below.
    private val fallbackAccel = FloatArray(3)
    private val fallbackMag = FloatArray(3)
    private var haveAccel = false
    private var haveMag = false

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)

    private var cachedAxisX = SensorManager.AXIS_X
    private var cachedAxisY = SensorManager.AXIS_Y

    private var calibrating = true

    // Magnetic declination (degrees) at the last location [setLocation] was
    // given — added to the raw sensor heading to convert magnetic north to
    // true north before it ever reaches [listener]. Null until a location
    // is known; in that case the raw (uncorrected) heading is used rather
    // than blocking the compass entirely, same graceful-degradation
    // pattern as the rest of this file (e.g. missing sensor hardware).
    private var declinationDeg: Float? = null

    /** Must be called (typically once, right before [start]) with the same
     *  lat/lon already synced from the app's recipe — see
     *  [MainActivity.qiblaLatLon] — so [onHeading] can report a true, not
     *  magnetic, bearing. Safe to call again later if the location changes
     *  (e.g. after [LocationRefreshScheduler] updates it) — takes effect
     *  on the next reading, no restart needed. */
    fun setLocation(latDeg: Double, lonDeg: Double) {
        declinationDeg = try {
            // Altitude and time only refine declination by a negligible
            // fraction of a degree for a hand-held compass use case — sea
            // level "now" is more than accurate enough here, and avoids
            // needing an altitude reading this controller has no other use
            // for.
            GeomagneticField(latDeg.toFloat(), lonDeg.toFloat(), 0f, System.currentTimeMillis()).declination
        } catch (_: Exception) {
            null
        }
    }

    private val sensorEventListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR -> {
                    updateAccuracy(event.accuracy)
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    onRotationMatrixReady()
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    if (!haveAccel) {
                        System.arraycopy(event.values, 0, fallbackAccel, 0, 3)
                        haveAccel = true
                    } else {
                        for (i in 0..2) {
                            fallbackAccel[i] += FALLBACK_LPF_ALPHA * (event.values[i] - fallbackAccel[i])
                        }
                    }
                    tryFallbackFusion()
                }
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    updateAccuracy(event.accuracy)
                    if (!haveMag) {
                        System.arraycopy(event.values, 0, fallbackMag, 0, 3)
                        haveMag = true
                    } else {
                        for (i in 0..2) {
                            fallbackMag[i] += FALLBACK_LPF_ALPHA * (event.values[i] - fallbackMag[i])
                        }
                    }
                    tryFallbackFusion()
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
            // Rotation-vector accuracy reporting is far more reliable than
            // the JS version's approach of inferring "still calibrating" by
            // watching consecutive readings for agreement — the platform
            // already knows when the magnetometer feeding the fusion has
            // drifted.
            if (sensor.type != Sensor.TYPE_ROTATION_VECTOR && sensor.type != Sensor.TYPE_MAGNETIC_FIELD) return
            updateAccuracy(accuracy)
        }
    }

    private fun updateAccuracy(accuracy: Int) {
        // ACCURACY_LOW (1) is what Android reports when a figure-8 calibration is
        // needed, so treat it (and UNRELIABLE) as "calibrating".
        val nowCalibrating = accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW
        if (nowCalibrating != calibrating) {
            calibrating = nowCalibrating
            // Before the first reading, onRotationMatrixReady() reports the state
            // itself — don't fire a calibration hint for a sensor that hasn't delivered yet.
            if (gotFirstReading) listener.onCalibrationStateChanged(calibrating)
        }
    }

    private fun registerSensor(sm: SensorManager, sensor: Sensor): Boolean {
        // >= 5000µs (~120Hz target) stays below Android's HIGH_SAMPLING_RATE_SENSORS
        // threshold (zero extra permissions) while maxReportLatencyUs = 0 disables
        // hardware FIFO batching for minimum compass latency.
        val samplingPeriodUs = maxOf(sensor.minDelay, TARGET_SAMPLING_PERIOD_US)
        return sm.registerListener(sensorEventListener, sensor, samplingPeriodUs, 0)
    }

    private fun tryFallbackFusion() {
        if (!haveAccel || !haveMag) return
        val ok = SensorManager.getRotationMatrix(rotationMatrix, null, fallbackAccel, fallbackMag)
        if (ok) onRotationMatrixReady()
    }

    /** Unregisters and immediately re-registers whichever sensor(s) are in
     *  use, keeping everything else (timeout, [gotFirstReading],
     *  [calibrating]) consistent with a fresh [start] — see [warmupDone]
     *  for why this exists. Runs once, silently, before the very first
     *  heading is ever handed to [listener], so no visibly-wrong reading
     *  reaches the screen. */
    private fun restartRegistration() {
        val sm = sensorManager ?: return
        sm.unregisterListener(sensorEventListener)
        registered = false
        gotFirstReading = false
        haveAccel = false
        haveMag = false
        val rv = rotationVectorSensor
        registered = if (rv != null) {
            registerSensor(sm, rv)
        } else {
            val okAccel = accelerometerSensor?.let { registerSensor(sm, it) } ?: false
            val okMag = magneticFieldSensor?.let { registerSensor(sm, it) } ?: false
            if (!okAccel || !okMag) {
                sm.unregisterListener(sensorEventListener)
                false
            } else {
                true
            }
        }
        if (!registered) {
            cancelUnavailableTimeout()
            listener.onUnavailable()
        }
    }

    private fun onRotationMatrixReady() {
        if (!warmupDone) {
            warmupDone = true
            restartRegistration()
            return
        }

        SensorManager.remapCoordinateSystem(rotationMatrix, cachedAxisX, cachedAxisY, remappedMatrix)
        var headingDeg = computeTiltCompensatedHeading(remappedMatrix)
        // Sensor fusion output is relative to MAGNETIC north; declination
        // (east-positive, matching GeomagneticField's convention) converts
        // it to TRUE north, which is what Astro.qiblaBearing was computed
        // against — without this the needle would be off by exactly the
        // local declination angle. See setLocation()/declinationDeg's doc.
        declinationDeg?.let { headingDeg += it }
        headingDeg = ((headingDeg % 360f) + 360f) % 360f

        if (!gotFirstReading) {
            gotFirstReading = true
            cancelUnavailableTimeout()
            // Guarantees the listener hears a calibration state at least
            // once even if onAccuracyChanged's value never actually changes
            // from its initial `true` (e.g. a device that starts and stays
            // at low/unreliable accuracy the whole session) — otherwise the
            // hint text would never get shown at all.
            listener.onCalibrationStateChanged(calibrating)
        }
        listener.onHeading(headingDeg)
    }

    /** Refreshes the cached display-rotation remap axes. Called once in [start]
     *  and whenever [MainActivity.onConfigurationChanged] fires, avoiding
     *  per-sensor-event `context.display` lookups and `Pair` allocations. */
    fun refreshDisplayRotation() {
        when (currentDisplayRotation()) {
            Surface.ROTATION_90 -> {
                cachedAxisX = SensorManager.AXIS_Y
                cachedAxisY = SensorManager.AXIS_MINUS_X
            }
            Surface.ROTATION_180 -> {
                cachedAxisX = SensorManager.AXIS_MINUS_X
                cachedAxisY = SensorManager.AXIS_MINUS_Y
            }
            Surface.ROTATION_270 -> {
                cachedAxisX = SensorManager.AXIS_MINUS_Y
                cachedAxisY = SensorManager.AXIS_X
            }
            else -> {
                cachedAxisX = SensorManager.AXIS_X
                cachedAxisY = SensorManager.AXIS_Y
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun currentDisplayRotation(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val display: Display? = context.display
                display?.rotation ?: Surface.ROTATION_0
            } else {
                // Display.getRotation() via WindowManager.getDefaultDisplay()
                // is deprecated in favor of Context.getDisplay() — but that
                // replacement only exists on API 30+, and this app's minSdk
                // is 21, so this path is still required below API 30.
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
                wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            }
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
    }

    /** Registers sensor listeners. Safe to call again while already
     *  registered (no-op). Reports [Listener.onUnavailable] immediately if
     *  there's no usable hardware at all, or after a 2.5s grace period (same
     *  timeout the JS fallback used) if hardware exists but never produces a
     *  reading. */
    fun start() {
        if (registered) return
        val sm = sensorManager
        if (sm == null) {
            listener.onUnavailable()
            return
        }

        gotFirstReading = false
        calibrating = true
        haveAccel = false
        haveMag = false
        refreshDisplayRotation()

        val rotationVector = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        rotationVectorSensor = rotationVector
        var ok: Boolean
        if (rotationVector != null) {
            ok = registerSensor(sm, rotationVector)
        } else {
            // No rotation-vector hardware — fall back to raw
            // accelerometer + magnetometer fusion, same maths
            // SensorManager.getRotationMatrix always used internally.
            val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            accelerometerSensor = accel
            magneticFieldSensor = mag
            if (accel == null || mag == null) {
                listener.onUnavailable()
                return
            }
            val okAccel = registerSensor(sm, accel)
            val okMag = registerSensor(sm, mag)
            ok = okAccel && okMag
            if (!ok) sm.unregisterListener(sensorEventListener)
        }

        if (!ok) {
            listener.onUnavailable()
            return
        }

        registered = true
        val timeout = Runnable { if (!gotFirstReading) listener.onUnavailable() }
        unavailableTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, UNAVAILABLE_TIMEOUT_MS)
    }

    /** Unregisters sensor listeners. Callers must invoke this whenever the
     *  Qibla screen stops being visible — sensors left registered keep
     *  firing (and draining battery) exactly like the bug this native
     *  implementation was written to avoid repeating from the JS side. */
    fun stop() {
        cancelUnavailableTimeout()
        if (registered) {
            sensorManager?.unregisterListener(sensorEventListener)
            registered = false
        }
        gotFirstReading = false
    }

    private fun cancelUnavailableTimeout() {
        unavailableTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        unavailableTimeoutRunnable = null
    }

    companion object {
        private const val UNAVAILABLE_TIMEOUT_MS = 2500L
        private const val TARGET_SAMPLING_PERIOD_US = 8_333
        private const val FALLBACK_LPF_ALPHA = 0.25f

        /**
         * Smooth 3D ENU tilt-compensated compass heading from a screen-remapped
         * 3x3 rotation matrix [R] (row-major: row 0 = East, row 1 = North,
         * row 2 = Up). Projects the device's +Y axis when held flat and smoothly
         * blends into the back/front (±Z) axis as the phone tilts upright
         * (`|R[7]|` in `[0.60, 0.85]`), avoiding gimbal-lock jitter near 90°
         * tilt and 180° flips when pitching backward.
         */
        fun computeTiltCompensatedHeading(R: FloatArray): Float {
            val eY = R[1]
            val nY = R[4]
            val signZ = if (R[7] >= 0f) -1f else 1f
            val eZ = signZ * R[2]
            val nZ = signZ * R[5]
            val w = ((abs(R[7]) - 0.60f) / 0.25f).coerceIn(0f, 1f)
            val east = eY * (1f - w) + eZ * w
            val north = nY * (1f - w) + nZ * w
            val headingDeg = Math.toDegrees(atan2(east.toDouble(), north.toDouble())).toFloat()
            return ((headingDeg % 360f) + 360f) % 360f
        }
    }
}
