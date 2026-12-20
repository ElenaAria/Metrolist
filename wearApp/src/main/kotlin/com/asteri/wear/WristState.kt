package com.asteri.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull

/** Whether the watch is worn, from the off-body sensor; watches without one always count as worn. */
object WristState {
    private const val FIRST_READING_TIMEOUT_MS = 1_500L

    fun onWrist(context: Context): Flow<Boolean> =
        callbackFlow {
            val sensors = context.getSystemService(SensorManager::class.java)
            val sensor = sensors?.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, true)
            if (sensors == null || sensor == null) {
                trySend(true)
                awaitClose()
                return@callbackFlow
            }
            val listener =
                object : SensorEventListener {
                    // 1 means the watch is on the body, 0 that it was taken off.
                    override fun onSensorChanged(event: SensorEvent) {
                        trySend(event.values.firstOrNull() != 0f)
                    }

                    override fun onAccuracyChanged(
                        sensor: Sensor,
                        accuracy: Int,
                    ) = Unit
                }
            sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            awaitClose { sensors.unregisterListener(listener) }
        }.distinctUntilChanged()

    /** The current state, waiting briefly for the sensor's first reading. */
    suspend fun isOnWrist(context: Context): Boolean =
        withTimeoutOrNull(FIRST_READING_TIMEOUT_MS) { onWrist(context).firstOrNull() } ?: true
}
