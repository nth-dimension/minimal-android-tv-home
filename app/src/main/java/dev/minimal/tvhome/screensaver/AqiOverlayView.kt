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

/**
 * Screensaver overlay view showing real-time Air Quality Index (AQI) from 3 indoor
 * Dyson purifiers and outdoor air quality.
 *
 * A single slim pill: per source a dot in the EPA colour, the name and the AQI,
 * with OLED burn-in micro-drift.
 */
class AqiOverlayView(context: Context) : FrameLayout(context) {

    private val aqiManager = AqiManager.getInstance(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var driftJob: Job? = null

    private val container = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(0x730C1017)
            setStroke(dp(1), 0x1FFFFFFF)
        }
        background = bg
        setPadding(dp(12), dp(7), dp(12), dp(7))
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
                container.addView(divider, LinearLayout.LayoutParams(dp(1), dp(12)).apply {
                    setMargins(dp(9), 0, dp(9), 0)
                })
            }
            container.addView(createReadingChip(readings[i]))
        }
    }

    /** One compact chip: a dot in the AQI colour, the source name, then the AQI. */
    private fun createReadingChip(reading: AqiReading): View {
        val live = reading.status == DeviceConnectionStatus.Connected && reading.aqi != null
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (live) reading.level.colorRgb else 0x66FFFFFF)
            }
        }
        row.addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)).apply { setMargins(0, 0, dp(6), 0) })

        row.addView(TextView(context).apply {
            text = reading.sourceName
            setTextColor(0xB3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            includeFontPadding = false
        })

        row.addView(TextView(context).apply {
            text = when {
                live -> "${reading.aqi}"
                reading.status == DeviceConnectionStatus.Connecting -> "…"
                else -> "--"
            }
            setTextColor(if (live) Color.WHITE else 0x88FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(5), 0, 0, 0) })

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
