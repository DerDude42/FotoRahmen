package com.example.fotorahmen

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log

/**
 * Erkennt eine Wischbewegung der Hand über dem Lichtsensor (neben der Frontkamera):
 * Die Helligkeit fällt deutlich unter den typischen Wert (Median) der letzten Sekunden und steigt
 * innerhalb kurzer Zeit wieder an.
 *
 * Vergleichswert ist der Median eines kurzen Zeitfensters – so wird auch eine Hand erkannt,
 * die sich langsam nähert (die Helligkeit sinkt dann über mehrere Messwerte hinweg).
 * Ein dauerhafter Helligkeitsabfall (z. B. Licht ausgeschaltet) löst nichts aus.
 * Verbraucht praktisch keinen Strom.
 *
 * [onLux] meldet jeden Messwert (für den Sensor-Test in den Einstellungen).
 */
class LightWaveDetector(
    context: Context,
    private val onLux: ((Float) -> Unit)? = null,
    private val onWave: () -> Unit,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

    val isAvailable: Boolean get() = sensor != null

    /** Anteil des Vergleichswerts, unter den es dunkel werden muss (größer = empfindlicher). */
    private var dropRatio = 0.5f
    /** Ab diesem Anteil gilt die Hand als wieder weg. */
    private val recoverRatio get() = dropRatio + (1f - dropRatio) * 0.5f

    private var listening = false
    private val recent = ArrayDeque<Pair<Long, Float>>()
    private var dipStart = 0L
    private var dipReference = 0f
    private var lastTrigger = 0L

    fun setSensitivity(level: String) {
        dropRatio = when (level) {
            // Das Display strahlt auf den Sensor (±30 % je nach Bildinhalt), daher deutliche Schwellen.
            FrameSettings.SENSITIVITY_LOW -> 0.2f    // Helligkeit muss um 80 % fallen
            FrameSettings.SENSITIVITY_HIGH -> 0.5f   // Hälfte reicht
            else -> 0.35f                            // um 65 % fallen
        }
    }

    fun start() {
        if (listening || sensor == null) return
        recent.clear()
        dipStart = 0L
        listening = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST)
    }

    fun stop() {
        if (!listening) return
        sensorManager?.unregisterListener(this)
        listening = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        val lux = event.values[0]
        val now = SystemClock.elapsedRealtime()
        onLux?.invoke(lux)

        if (dipStart != 0L) {
            val duration = now - dipStart
            if (lux >= dipReference * recoverRatio) {
                resetWindow(now, lux)
                Log.d(TAG, "Wieder hell nach $duration ms: $lux lx")
                if (duration <= MAX_DIP_MS && now - lastTrigger > COOLDOWN_MS) {
                    lastTrigger = now
                    Log.d(TAG, "Wischgeste ausgelöst")
                    onWave()
                }
            } else if (duration > MAX_DIP_MS) {
                resetWindow(now, lux) // bleibt dunkel → neue Raumhelligkeit, kein Wischen
            }
            return
        }

        while (recent.isNotEmpty() && now - recent.first().first > WINDOW_MS) recent.removeFirst()
        // Median statt Maximum: unempfindlich gegen kurze Helligkeitsspitzen durch das Display.
        val reference = recent.map { it.second }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
        if (reference != null && reference >= MIN_LUX && lux < reference * dropRatio) {
            dipStart = now // Hand ist über dem Sensor
            dipReference = reference
            Log.d(TAG, "Abdunklung erkannt: $lux lx < ${reference * dropRatio} (Median $reference)")
        } else {
            recent.addLast(now to lux)
        }
    }

    private fun resetWindow(now: Long, lux: Float) {
        dipStart = 0L
        recent.clear()
        recent.addLast(now to lux)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val TAG = "LightWave"
        /** Unterhalb dieser Helligkeit (sehr dunkler Raum) ist keine Erkennung möglich. */
        const val MIN_LUX = 3f
        /** Zeitfenster für den Vergleichswert (Median darin). */
        private const val WINDOW_MS = 2_500L
        /** Länger abgedeckt als das → keine Wischgeste. */
        private const val MAX_DIP_MS = 2_500L
        private const val COOLDOWN_MS = 1_500L
    }
}
