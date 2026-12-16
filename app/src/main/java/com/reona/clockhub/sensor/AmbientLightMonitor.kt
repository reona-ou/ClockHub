package com.reona.clockhub.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.reona.clockhub.model.AmbientLightState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CopyOnWriteArrayList

/**
 * App-scoped wrapper around the phone's ambient-light sensor.
 *
 * The hardware listener is registered once for the lifetime of the process, so HA keeps getting
 * illuminance even when no Activity is visible (settings screen open, panel asleep, deep-sleep
 * window). That matters for light-driven automations: a sensor that only samples while the clock
 * UI is foregrounded reports stale lux exactly when the room goes dark and the phone dims.
 *
 * Two views leave this class on purpose:
 * - [state] carries a 3-point moving average for HA, where a cheap sensor's 0 / 10 / 100 / 1000 lx
 *   steps would otherwise flood the recorder;
 * - attached [SensorEventListener]s receive the raw event unchanged, so MainActivity's hysteresis
 *   (`lightThresholdLux` + 10 lx deadband + 5 s hold) stays bit-for-bit identical.
 */
class AmbientLightMonitor(context: Context) {

    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val lightSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

    /** False on devices without an ambient-light sensor; callers must not publish an entity then. */
    val isAvailable: Boolean get() = lightSensor != null

    private val _state = MutableStateFlow(AmbientLightState(available = isAvailable))
    val state: StateFlow<AmbientLightState> = _state.asStateFlow()

    /** UI listeners are optional: sampling continues with none attached. */
    private val listeners = CopyOnWriteArrayList<SensorEventListener>()

    private val recent = ArrayDeque<Float>(SMOOTHING_WINDOW)

    private var sampling = false

    private val bridge = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_LIGHT) return
            val rawLux = event.values.firstOrNull() ?: return
            publish(rawLux)
            listeners.forEach { it.onSensorChanged(event) }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
            listeners.forEach { it.onAccuracyChanged(sensor, accuracy) }
        }
    }

    /** Idempotent; safe to call from app start and from settings changes. */
    @Synchronized
    fun start() {
        if (sampling) return
        val sensor = lightSensor ?: return
        sampling =
            sensorManager?.registerListener(bridge, sensor, SensorManager.SENSOR_DELAY_NORMAL) == true
    }

    @Synchronized
    fun stop() {
        if (!sampling) return
        sensorManager?.unregisterListener(bridge)
        sampling = false
    }

    /** Attaches a UI listener; false means the device exposes no light sensor. */
    @Synchronized
    fun attach(listener: SensorEventListener): Boolean {
        if (!isAvailable) return false
        listeners.addIfAbsent(listener)
        return true
    }

    @Synchronized
    fun detach(listener: SensorEventListener) {
        listeners.remove(listener)
    }

    private fun publish(rawLux: Float) {
        val smoothed = synchronized(recent) {
            recent.addLast(rawLux)
            while (recent.size > SMOOTHING_WINDOW) {
                recent.removeFirst()
            }
            recent.average().toFloat()
        }
        _state.update {
            AmbientLightState(
                available = isAvailable,
                lux = smoothed,
                rawLux = rawLux,
                atMs = System.currentTimeMillis()
            )
        }
    }

    private companion object {
        /**
         * 3 samples at `SENSOR_DELAY_NORMAL` (~200 ms apart when light is changing) — enough to
         * absorb one-frame dropouts without noticeably lagging a real light switch.
         */
        const val SMOOTHING_WINDOW = 3
    }
}
