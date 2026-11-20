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
import java.util.Locale

/**
 * Screensaver overlay view showing real-time Air Quality Index (AQI) from 3 indoor
 * Dyson purifiers and outdoor air quality.
 *
 * Designed with translucent glassmorphic pills, standard EPA color coding,
 * and OLED burn-in micro-drift protection.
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
            cornerRadius = dp(16).toFloat()
            setColor(0x880C1017.toInt())
            setStroke(dp(1), 0x28FFFFFF.toInt())
        }
        background = bg
        setPadding(dp(14), dp(8), dp(14), dp(8))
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
            val r = readings[i]
            val card = createReadingCard(r)
            container.addView(card)

            // Add divider between items
            if (i < readings.size - 1) {
                val divider = View(context).apply {
                    setBackgroundColor(0x20FFFFFF.toInt())
                }
                val divLp = LinearLayout.LayoutParams(dp(1), dp(34)).apply {
                    setMargins(dp(10), 0, dp(10), 0)
                    gravity = Gravity.CENTER_VERTICAL
                }
                container.addView(divider, divLp)
            }
        }
    }

    private fun createReadingCard(reading: AqiReading): View {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
            minimumWidth = dp(92)
        }

        // Header: dot + source name
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(context).apply {
            val d = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(reading.level.colorRgb)
            }
            background = d
        }
        header.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)))

        val title = TextView(context).apply {
            text = reading.sourceName.uppercase(Locale.getDefault())
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.05f
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                setMargins(dp(5), 0, 0, 0)
            }
            layoutParams = lp
        }
        header.addView(title)
        col.addView(header)

        // Middle: AQI large number
        val aqiText = TextView(context).apply {
            text = if (reading.status == DeviceConnectionStatus.Connected && reading.aqi != null) {
                "${reading.aqi}"
            } else if (reading.status == DeviceConnectionStatus.Connecting) {
                "…"
            } else {
                "--"
            }
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(8f, 0f, 2f, 0x99000000.toInt())
            includeFontPadding = false
        }
        col.addView(aqiText)

        // Subtitle: Status / PM2.5 / Temperature
        val subText = TextView(context).apply {
            text = when {
                reading.status == DeviceConnectionStatus.Connected && reading.aqi != null -> {
                    val parts = mutableListOf(reading.level.label)
                    reading.pm25?.let { parts.add("${it.toInt()}µg") }
                    reading.temperatureC?.let { parts.add("${it.toInt()}°C") }
                    parts.joinToString(" • ")
                }
                reading.status == DeviceConnectionStatus.Connecting -> "Connecting"
                reading.status == DeviceConnectionStatus.NotConfigured -> "Unconfigured"
                else -> "Offline"
            }
            setTextColor(if (reading.status == DeviceConnectionStatus.Connected) reading.level.colorRgb else 0x88FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setShadowLayer(4f, 0f, 1f, 0x88000000.toInt())
        }
        col.addView(subText)

        return col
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
