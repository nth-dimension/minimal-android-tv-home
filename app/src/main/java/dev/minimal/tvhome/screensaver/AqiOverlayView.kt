package dev.minimal.tvhome.screensaver

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.minimal.tvhome.aqi.AqiManager
import dev.minimal.tvhome.aqi.AqiReading
import dev.minimal.tvhome.aqi.DeviceConnectionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Screensaver overlay: a compact card showing one air-quality source at a time (each Dyson,
 * then outdoors), moving to the next every [ROTATE_MS]. The card stacks the name, PM2.5,
 * PM10 and the overall AQI with a dot in the EPA colour, as shadowed text with no box behind
 * it. Drifts slightly against OLED burn-in.
 *
 * Also feeds [climateLine], indoor and outdoor temperature and humidity, which the
 * screensaver places under its clock.
 */
class AqiOverlayView(context: Context) : FrameLayout(context) {

    private val aqiManager = AqiManager.getInstance(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var driftJob: Job? = null
    private var rotateJob: Job? = null

    private var readings: List<AqiReading> = emptyList()

    /**
     * For under the clock: an Indoor and an Outdoor column, each a label over "27°C · 45%".
     * Hidden until there's data.
     */
    val climateLine = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        visibility = View.GONE
    }
    private var index = 0

    private val container = LinearLayout(context).apply {
        // No box: plain text with a shadow, like the clock, so it reads on any photo.
        orientation = LinearLayout.VERTICAL
        minimumWidth = dp(112)
    }

    init {
        addView(container, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END))
    }

    fun start() {
        aqiManager.start()
        startDrift()
        startRotation()
        if (observeJob?.isActive == true) return
        observeJob = scope.launch {
            aqiManager.readings.collect { updateReadings(it) }
        }
    }

    fun stop() {
        observeJob?.cancel()
        observeJob = null
        driftJob?.cancel()
        driftJob = null
        rotateJob?.cancel()
        rotateJob = null
        aqiManager.stop()
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun updateReadings(newReadings: List<AqiReading>) {
        readings = newReadings
        updateClimateLine()
        if (readings.isEmpty()) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        if (index >= readings.size) index = 0
        render()
    }

    /** Indoor: the Dysons that report it (averaged if several). Outdoor: IQAir, else Open-Meteo. */
    private fun updateClimateLine() {
        val live = readings.filter { it.status == DeviceConnectionStatus.Connected }
        val indoor = live.filter { !it.outdoor }
        val outdoor = live.filter { it.outdoor }
        val columns = listOfNotNull(
            climate("Indoor", indoor.mapNotNull { it.temperatureC }, indoor.mapNotNull { it.humidityPercent }),
            climate("Outdoor", outdoor.mapNotNull { it.temperatureC }, outdoor.mapNotNull { it.humidityPercent }),
        )
        climateLine.removeAllViews()
        columns.forEachIndexed { i, (label, value) ->
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(shadowed(label, 13f, 0xB3FFFFFF.toInt()))
                addView(shadowed(value, 20f, Color.WHITE))
            }
            climateLine.addView(column, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (i > 0) setMargins(dp(40), 0, 0, 0)
            })
        }
        climateLine.visibility = if (columns.isEmpty()) View.GONE else View.VISIBLE
    }

    /** ("Indoor", "27°C · 45%"), or null when the source has neither value. */
    private fun climate(label: String, temps: List<Double>, humidities: List<Int>): Pair<String, String>? {
        val values = listOfNotNull(
            temps.takeIf { it.isNotEmpty() }?.let { "${it.average().roundToInt()}°C" },
            humidities.takeIf { it.isNotEmpty() }?.let { "${it.average().roundToInt()}%" },
        )
        return if (values.isEmpty()) null else label to values.joinToString(" · ")
    }

    private fun shadowed(text: String, sp: Float, color: Int) = TextView(context).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setShadowLayer(8f, 0f, 2f, 0x99000000.toInt())
        includeFontPadding = false
        setPadding(0, 0, 0, dp(3))
    }

    private fun startRotation() {
        rotateJob?.cancel()
        rotateJob = scope.launch {
            while (isActive) {
                delay(ROTATE_MS)
                if (readings.size < 2) continue
                container.animate().alpha(0f).setDuration(FADE_MS).withEndAction {
                    index = (index + 1) % readings.size.coerceAtLeast(1)
                    render()
                    container.animate().alpha(1f).setDuration(FADE_MS).start()
                }.start()
            }
        }
    }

    /** Redraws the card for the current source; readings refresh every 2 s without moving on. */
    private fun render() {
        val reading = readings.getOrNull(index) ?: return
        val live = reading.status == DeviceConnectionStatus.Connected && reading.aqi != null
        container.removeAllViews()

        container.addView(TextView(context).apply {
            text = reading.sourceName
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            shadow()
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(0, 0, 0, dp(4)) })

        // The same rows for every source, so the card keeps its shape; "--" where a source has no
        // value (IQAir's free plan gives no PM concentrations).
        fun value(v: Double?) = if (live && v != null) "${v.roundToInt()}" else "--"
        container.addView(metricRow("PM2.5", value(reading.pm25)))
        container.addView(metricRow("PM10", value(reading.pm10)))

        val aqiText = when {
            live -> "${reading.aqi}"
            reading.status == DeviceConnectionStatus.Connecting -> "…"
            else -> "--"
        }
        container.addView(
            metricRow("AQI", aqiText, valueSp = 15f, bold = true, dotColor = if (live) reading.level.colorRgb else 0x66FFFFFF),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, dp(3), 0, 0) }
        )
    }

    /** A label on the left and its value on the right; the AQI row leads with a dot in the AQI colour. */
    private fun metricRow(label: String, value: String, valueSp: Float = 11f, bold: Boolean = false, dotColor: Int? = null): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(1), 0, dp(1))
        }
        if (dotColor != null) {
            row.addView(dot(dotColor, 6), LinearLayout.LayoutParams(dp(6), dp(6)).apply { setMargins(0, 0, dp(5), 0) })
        }
        row.addView(TextView(context).apply {
            text = label
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            includeFontPadding = false
            shadow()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = value
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, valueSp)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            shadow()
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(12), 0, 0, 0) })
        return row
    }

    /** The clock's shadow, so text holds up on bright photos without a box behind it. */
    private fun TextView.shadow() = setShadowLayer(8f, 0f, 2f, 0xB3000000.toInt())

    private fun dot(color: Int, sizeDp: Int) = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setSize(dp(sizeDp), dp(sizeDp))
        }
    }

    /**
     * Subtle micro-drift (+/- 3dp) every few minutes to eliminate OLED static burn-in risk.
     */
    private fun startDrift() {
        driftJob?.cancel()
        driftJob = scope.launch {
            var step = 0
            while (isActive) {
                val dx = when (step % 4) {
                    0 -> 0f
                    1 -> dp(3).toFloat()
                    2 -> 0f
                    else -> -dp(3).toFloat()
                }
                val dy = when ((step / 2) % 4) {
                    0 -> 0f
                    1 -> dp(2).toFloat()
                    2 -> 0f
                    else -> -dp(2).toFloat()
                }
                container.animate()
                    .translationX(dx)
                    .translationY(dy)
                    .setDuration(3_000L)
                    .start()
                step++
                delay(120_000L) // shift every 2 minutes
            }
        }
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val ROTATE_MS = 15_000L
        private const val FADE_MS = 250L
    }
}
