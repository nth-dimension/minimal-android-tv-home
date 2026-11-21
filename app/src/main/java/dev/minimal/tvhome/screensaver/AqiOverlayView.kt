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
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import dev.minimal.tvhome.aqi.AqiCalculator
import dev.minimal.tvhome.aqi.AqiLayout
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
 * Screensaver overlay: a compact card showing one air-quality source at a time (each Dyson,
 * then outdoors), moving to the next every [ROTATE_MS]. The card stacks the name, PM2.5,
 * PM10 and the overall AQI with a dot in the EPA colour, on a translucent rounded box. Drifts
 * slightly against OLED burn-in.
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
        orientation = LinearLayout.VERTICAL
        minimumWidth = bx(136)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = bx(14).toFloat()
            setColor(BOX_COLOR)
        }
        setPadding(bx(14), bx(10), bx(14), bx(10))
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
            launch { aqiManager.layout.collect { if (readings.isNotEmpty()) { container.alpha = 1f; render() } } }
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
                if (readings.size < 2 || aqiManager.settings.layout != AqiLayout.Carousel) continue
                container.animate().alpha(0f).setDuration(FADE_MS).withEndAction {
                    index = (index + 1) % readings.size.coerceAtLeast(1)
                    render()
                    container.animate().alpha(1f).setDuration(FADE_MS).start()
                }.start()
            }
        }
    }

    private fun render() {
        if (aqiManager.settings.layout == AqiLayout.Single) renderAll() else renderCard()
    }

    /**
     * Single widget: every source in one table. A column per source (name over its PM2.5, PM10
     * and AQI, centred), with the row labels right-aligned on the left.
     */
    private fun renderAll() {
        container.removeAllViews()
        val table = TableLayout(context)
        fun cell(text: String, sp: Float, color: Int, bold: Boolean = false, gravity: Int = Gravity.CENTER_HORIZONTAL) =
            TextView(context).apply {
                this.text = text
                setTextColor(color)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, sp * SCALE)
                if (bold) typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                maxLines = 1
                this.gravity = gravity
                setPadding(bx(8), bx(2), bx(8), bx(2))
                shadow()
            }
        val labelColor = 0xCCFFFFFF.toInt()
        table.addView(TableRow(context).apply {
            addView(cell("", 11f, labelColor))
            readings.forEach { addView(cell(it.sourceName, 13f, Color.WHITE, bold = true)) }
        })
        fun isLive(r: AqiReading) = r.status == DeviceConnectionStatus.Connected && r.aqi != null
        fun pmRow(label: String, pick: (AqiReading) -> Double?, toAqi: (Double) -> Int) = TableRow(context).apply {
            addView(cell(label, 11f, labelColor, gravity = Gravity.END))
            readings.forEach { r ->
                val v = pick(r)?.takeIf { isLive(r) }
                addView(cell(v?.let { "${it.roundToInt()}" } ?: "--", 11f,
                    v?.let { AqiLevel.fromAqi(toAqi(it)).textColorRgb } ?: Color.WHITE))
            }
        }
        table.addView(pmRow("PM2.5", { it.pm25 }, AqiCalculator::pm25ToAqi))
        table.addView(pmRow("PM10", { it.pm10 }, AqiCalculator::pm10ToAqi))
        table.addView(TableRow(context).apply {
            setPadding(0, bx(3), 0, 0)
            addView(cell("AQI", 11f, labelColor, gravity = Gravity.END or Gravity.CENTER_VERTICAL))
            readings.forEach { r ->
                val text = when {
                    isLive(r) -> "${r.aqi}"
                    r.status == DeviceConnectionStatus.Connecting -> "…"
                    else -> "--"
                }
                addView(cell(text, 15f, if (isLive(r)) r.level.textColorRgb else Color.WHITE, bold = true))
            }
        })
        container.addView(table)
    }

    /** Carousel: the card for the current source; readings refresh every 2 s without moving on. */
    private fun renderCard() {
        val reading = readings.getOrNull(index) ?: return
        val live = reading.status == DeviceConnectionStatus.Connected && reading.aqi != null
        container.removeAllViews()

        container.addView(TextView(context).apply {
            text = reading.sourceName
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * SCALE)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            gravity = Gravity.CENTER_HORIZONTAL
            shadow()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, 0, 0, bx(4)) })

        // The same rows for every source, so the card keeps its shape; "--" where a source has no
        // value (IQAir's free plan gives no PM concentrations).
        // Each PM number in the colour of its own EPA band, so it shows which one drives the AQI.
        fun value(v: Double?) = if (live && v != null) "${v.roundToInt()}" else "--"
        fun colour(v: Double?, toAqi: (Double) -> Int) =
            if (live && v != null) AqiLevel.fromAqi(toAqi(v)).textColorRgb else Color.WHITE
        container.addView(metricRow("PM2.5", value(reading.pm25), valueColor = colour(reading.pm25, AqiCalculator::pm25ToAqi)))
        container.addView(metricRow("PM10", value(reading.pm10), valueColor = colour(reading.pm10, AqiCalculator::pm10ToAqi)))

        val aqiText = when {
            live -> "${reading.aqi}"
            reading.status == DeviceConnectionStatus.Connecting -> "…"
            else -> "--"
        }
        container.addView(
            metricRow(
                "AQI", aqiText, valueSp = 15f, bold = true,
                dotColor = if (live) reading.level.colorRgb else 0x66FFFFFF,
                // The number in its EPA colour too, so the level reads at a glance.
                valueColor = if (live) reading.level.textColorRgb else Color.WHITE
            ),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, bx(3), 0, 0) }
        )
    }

    /**
     * The label right-aligned, then its value left-aligned in a fixed-width column, so the
     * numbers start at the same place on every row. The AQI label has a dot in the AQI colour just before it.
     */
    private fun metricRow(
        label: String,
        value: String,
        valueSp: Float = 11f,
        bold: Boolean = false,
        dotColor: Int? = null,
        valueColor: Int = Color.WHITE
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, bx(1), 0, bx(1))
        }
        // The label (and the AQI dot) pushed to the right of the space left of the value column.
        val labelCell = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        if (dotColor != null) {
            labelCell.addView(View(context).apply { background = dotDrawable(dotColor, 6) },
                LinearLayout.LayoutParams(bx(6), bx(6)).apply { setMargins(0, 0, bx(5), 0) })
        }
        labelCell.addView(TextView(context).apply {
            text = label
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * SCALE)
            includeFontPadding = false
            shadow()
        })
        row.addView(labelCell, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = value
            setTextColor(valueColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, valueSp * SCALE)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            shadow()
        }, LinearLayout.LayoutParams(bx(VALUE_COLUMN_DP), WRAP_CONTENT).apply { setMargins(bx(10), 0, 0, 0) })
        return row
    }

    /** The clock's shadow, so text holds up on bright photos without a box behind it. */
    private fun TextView.shadow() = setShadowLayer(8f * SCALE, 0f, 2f * SCALE, 0xB3000000.toInt())

    private fun dotDrawable(color: Int, sizeDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        setSize(bx(sizeDp), bx(sizeDp))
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
                // Move the whole overlay, not the box inside it: the overlay is sized to the box,
                // so shifting the box within it cut off the right-hand digits.
                this@AqiOverlayView.animate()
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

    /** A size inside the AQI box, scaled by [SCALE]. */
    private fun bx(v: Int) = (v * SCALE * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    companion object {
        private const val ROTATE_MS = 15_000L
        /** Near-black at 55% opacity. */
        private const val BOX_COLOR = 0x8C0C1017.toInt()
        /** Size of the AQI box (text, spacing, corners) relative to its original design. */
        private const val SCALE = 0.75f
        /** Wide enough for a bold three-digit AQI. */
        private const val VALUE_COLUMN_DP = 36
        private const val FADE_MS = 250L
    }
}
