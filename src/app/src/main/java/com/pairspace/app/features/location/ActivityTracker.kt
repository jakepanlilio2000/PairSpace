// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.location

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import com.pairspace.app.core.Logx
import com.pairspace.app.domain.ActivityKind
import com.pairspace.app.domain.PresenceSimulator
import kotlin.math.sqrt

/**
 * Activity detection without Play Services.
 *
 * An earlier design used `ActivityRecognitionClient` (Play Services) with a background
 * foreground-service. That is not available in an offline, framework-only build, so this class
 * uses what the platform offers for free:
 *
 * - `TYPE_ACCELEROMETER` magnitude variance → resting vs moving (no permission);
 * - `TYPE_STEP_COUNTER` step cadence → walking vs running (needs `ACTIVITY_RECOGNITION`,
 *   declared by D and requested lazily by the screens);
 * - a deterministic [PresenceSimulator] label when the device has no usable motion sensor
 *   (headless emulator / denied sensor). Simulated output is always flagged as such.
 *
 * Registration happens only between [start] and [stop]; the screens call [stop] in `onPause`
 * so nothing runs in the background.
 */
class ActivityTracker(context: Context) {

    private val appContext: Context = context.applicationContext
    private val sensorManager: SensorManager? = runCatching {
        appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }.getOrNull()
    private val accelerometer: Sensor? =
        runCatching { sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) }.getOrNull()
    private val stepCounter: Sensor? =
        runCatching { sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) }.getOrNull()

    private val handler = Handler(Looper.getMainLooper())

    private var listener: ((ActivityKind, Boolean) -> Unit)? = null
    private var tracking = false
    private var seed = SECONDARY_SEED
    private var kind = ActivityKind.UNKNOWN
    private var simulated = false

    private val magnitudes = ArrayDeque<Float>()
    private var lastStepTotal = -1.0
    private var stepWindowStart = 0L
    private var stepsInWindow = 0
    private var stepCadence = 0.0

    /** Re-labels the simulated activity on the same slow cadence as the demo partner. */
    private val simulateTick = object : Runnable {
        override fun run() {
            if (!tracking || !simulated) return
            publish(PresenceSimulator.simulatedActivity(System.currentTimeMillis(), seed), true)
            handler.postDelayed(this, SIMULATED_REFRESH_MS)
        }
    }

    /** Switches to the labelled simulation when a sensor never delivers a sample. */
    private val fallbackCheck = Runnable {
        if (tracking && !simulated && magnitudes.isEmpty()) {
            Logx.w("Activity: no accelerometer samples, falling back to the simulated label")
            startSimulation()
        }
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> onAccelerometer(event)
                Sensor.TYPE_STEP_COUNTER -> onStepCounter(event)
                else -> Unit
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** True when this device exposes an accelerometer (false ⇒ simulation is used). */
    fun hasAccelerometer(): Boolean = accelerometer != null

    fun isTracking(): Boolean = tracking

    /** True while the label comes from [PresenceSimulator] instead of a real sensor. */
    fun isSimulated(): Boolean = simulated

    /** Most recent label; stays readable after [stop] so a save can still carry it. */
    fun currentKind(): ActivityKind = kind

    /**
     * Registers the motion sensors and starts reporting. [onActivity] receives
     * `(kind, simulated)` on the main thread; a no-op if already tracking.
     */
    fun start(seed: String, onActivity: (ActivityKind, Boolean) -> Unit) {
        if (tracking) return
        this.seed = seed
        listener = onActivity
        tracking = true
        simulated = false
        kind = ActivityKind.UNKNOWN
        magnitudes.clear()
        resetStepWindow()

        val sensor = accelerometer
        if (sensor == null) {
            startSimulation()
            return
        }
        val registered = runCatching {
            sensorManager?.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        }.getOrDefault(false)
        if (registered != true) {
            startSimulation()
            return
        }
        registerStepCounter()
        handler.postDelayed(fallbackCheck, FALLBACK_AFTER_MS)
    }

    /** Unregisters every sensor and cancels pending callbacks. Safe to call twice. */
    fun stop() {
        if (!tracking) return
        tracking = false
        handler.removeCallbacksAndMessages(null)
        runCatching { sensorManager?.unregisterListener(sensorListener) }
        magnitudes.clear()
        resetStepWindow()
        simulated = false
        listener = null
    }

    /**
     * Requests `ACTIVITY_RECOGNITION` lazily (only when the user turns detection on). Returns
     * true when the permission is already available (or not required on this API level), so
     * the caller can start sensing without waiting for a callback.
     */
    fun requestPermissionIfNeeded(activity: Activity, requestCode: Int): Boolean {
        if (!needsActivityPermission()) return true
        runCatching {
            activity.requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), requestCode)
        }.onFailure { Logx.w("Activity: could not request ACTIVITY_RECOGNITION", it) }
        return false
    }

    /** True when the platform permission is missing (`ACTIVITY_RECOGNITION` exists since API 29). */
    fun needsActivityPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) !=
            PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ sensing

    private fun onAccelerometer(event: SensorEvent) {
        if (event.values.size < 3) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        // Keep the *magnitude*, not the axes: orientation then cancels out of the variance.
        val magnitude = sqrt(x * x + y * y + z * z)
        magnitudes.addLast(magnitude)
        while (magnitudes.size > MAX_SAMPLES) magnitudes.removeFirst()
        if (magnitudes.size >= MIN_SAMPLES) classify()
    }

    private fun onStepCounter(event: SensorEvent) {
        val total = (event.values.firstOrNull() ?: return).toDouble()
        val now = System.currentTimeMillis()
        if (lastStepTotal < 0.0) {
            lastStepTotal = total
            stepWindowStart = now
            stepsInWindow = 0
            return
        }
        val delta = (total - lastStepTotal).coerceAtLeast(0.0)
        if (delta > 0.0 && delta < MAX_STEP_JUMP) stepsInWindow += delta.toInt()
        lastStepTotal = total
        if (now - stepWindowStart > CADENCE_WINDOW_MS) {
            val cadence = stepsInWindow / ((now - stepWindowStart).coerceAtLeast(1L) / 1_000.0)
            stepCadence = cadence
            stepWindowStart = now
            stepsInWindow = 0
        }
    }

    /**
     * Accelerometer magnitude variance over the sample window. At rest the magnitude is ~9.81
     * with variance near zero; walking produces 1–4; step cadence upgrades a moving state to
     * running when it is above [RUNNING_CADENCE_STEPS_PER_SECOND]. Without velocity data the
     * tracker deliberately never reports DRIVING/CYCLING — it must not guess.
     */
    private fun classify() {
        val mean = magnitudes.average()
        var variance = 0.0
        for (value in magnitudes) {
            val diff = value - mean
            variance += diff * diff
        }
        variance /= magnitudes.size
        val candidate = when {
            variance < STILL_VARIANCE -> ActivityKind.STILL
            stepCadence >= RUNNING_CADENCE_STEPS_PER_SECOND -> ActivityKind.RUNNING
            else -> ActivityKind.WALKING
        }
        publish(candidate, false)
    }

    private fun publish(candidate: ActivityKind, isSimulated: Boolean) {
        if (candidate == kind && isSimulated == simulated) return
        kind = candidate
        simulated = isSimulated
        listener?.invoke(kind, simulated)
    }

    private fun registerStepCounter() {
        val sensor = stepCounter ?: return
        if (!stepCounterAllowed()) return
        runCatching {
            sensorManager?.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        }.onFailure { Logx.w("Activity: step counter unavailable, using accelerometer only", it) }
    }

    private fun stepCounterAllowed(): Boolean = !needsActivityPermission()

    private fun startSimulation() {
        simulated = true
        publish(PresenceSimulator.simulatedActivity(System.currentTimeMillis(), seed), true)
        handler.postDelayed(simulateTick, SIMULATED_REFRESH_MS)
    }

    private fun resetStepWindow() {
        lastStepTotal = -1.0
        stepWindowStart = 0L
        stepsInWindow = 0
        stepCadence = 0.0
    }

    companion object {
        /** Request code shared by the screens that lazily ask for ACTIVITY_RECOGNITION. */
        const val RC_ACTIVITY = 4_302

        /** Seed used by the Places tab: the label there is demonstrative, not personal. */
        const val SECONDARY_SEED = "activity-self"

        private const val MAX_SAMPLES = 24
        private const val MIN_SAMPLES = 8
        private const val STILL_VARIANCE = 0.35
        private const val RUNNING_CADENCE_STEPS_PER_SECOND = 2.3
        private const val CADENCE_WINDOW_MS = 2_000L
        private const val MAX_STEP_JUMP = 500.0
        private const val FALLBACK_AFTER_MS = 4_000L
        private const val SIMULATED_REFRESH_MS = 15_000L
    }
}



