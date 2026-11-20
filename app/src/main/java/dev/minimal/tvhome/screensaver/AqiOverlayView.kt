package dev.minimal.tvhome.screensaver

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.minimal.tvhome.aqi.AqiLevel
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
 * Screensaver overlay view showing real-time Air Quality Index (AQI) from 3 indoor
 * Dyson purifiers and outdoor air quality.
 *
 * A compact pill with a column per source: name, PM2.5, PM10 and the overall AQI
 * (dot in the EPA colour), with OLED burn-in micro-drift.
 */
class AqiOverlayView(context: Context) : FrameLayout(context) {

    private val aqiManager = AqiManager.getInstance(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var driftJob: Job? = null

    private val container = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.TOP
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(0x730C1017)
            setStroke(dp(1), 0x1FFFFFFF)
        }
        background = bg
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    init {
        addView(container, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    fun start() {
        aqiManager.start()
        startDrift()
        if (observeJob?.isActive == true) return
        observeJob = scope.launch {
            aqiManager.readings.collect { readings ->
                updateReadings(readings)
            }
        }
    }

    fun stop() {
        observeJob?.cancel()
        observeJob = null
        driftJob?.cancel()
        driftJob = null
        aqiManager.stop()
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun updateReadings(readings: List<AqiReading>) {
        if (readings.isEmpty()) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        container.removeAllViews()

        for (i in readings.indices) {
            if (i > 0) {
                val divider = View(context).apply { setBackgroundColor(0x26FFFFFF) }
                container.addView(divider, LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                    setMargins(dp(10), dp(2), dp(10), dp(2))
                })
            }
            container.addView(createReadingColumn(readings[i]))
        }
    }

    /** One column per source, stacked: name, PM2.5, PM10, then the overall AQI with its colour dot. */
    private fun createReadingColumn(reading: AqiReading): View {
        val live = reading.status == DeviceConnectionStatus.Connected && reading.aqi != null
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = dp(84)
        }

        col.addView(TextView(context).apply {
            text = reading.sourceName
            setTextColor(0xE6FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(0, 0, 0, dp(3)) })

        fun value(v: Double?) = if (live && v != null) "${v.roundToInt()}" else "--"
        col.addView(metricRow("PM2.5", value(reading.pm25), 10f, false))
        col.addView(metricRow("PM10", value(reading.pm10), 10f, false))

        val aqiText = when {
            live -> "${reading.aqi}"
            reading.status == DeviceConnectionStatus.Connecting -> "…"
            else -> "--"
        }
        col.addView(metricRow("AQI", aqiText, 13f, true, if (live) reading.level.colorRgb else 0x66FFFFFF),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, dp(2), 0, 0) })

        return col
    }

    /** A label on the left and its value on the right; the AQI row gets a dot in the AQI colour. */
    private fun metricRow(label: String, value: String, valueSp: Float, bold: Boolean, dotColor: Int? = null): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (dotColor != null) {
            row.addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                }
            }, LinearLayout.LayoutParams(dp(6), dp(6)).apply { setMargins(0, 0, dp(4), 0) })
        }
        row.addView(TextView(context).apply {
            text = label
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            includeFontPadding = false
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = value
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, valueSp)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(8), 0, 0, 0) })
        return row
    }

    /**
     * Subtle micro-drift (+/- 4dp) every few minutes to eliminate OLED static burn-in risk.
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
}
