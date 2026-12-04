package me.trinitrix.mirax.ui.home

import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.session.ConnectionRun
import me.trinitrix.mirax.session.SessionSnapshot

/** Connection history page with expandable run details and scroll preservation. */
internal class ConnectionHistoryPageHost(private val activity: MainActivity) {
    private val settings get() = activity.settings
    private val resources get() = activity.resources
    private fun getString(res: Int): String = activity.getString(res)
    private fun getString(res: Int, vararg args: Any): String = activity.getString(res, *args)
    private fun getColor(res: Int): Int = activity.getColor(res)

    private val historyOpenKey = mutableSetOf<String>()

    internal fun historyRunKey(snapshot: SessionSnapshot): String =
        historyRunKey(snapshot.connectionRuns)

    private fun historyRunKey(runs: List<ConnectionRun>): String =
        runs.joinToString { "${it.startedAtEpochMs}:${it.succeeded}:${it.remoteHost}" }

    internal fun pruneHistoryOpen(snapshot: SessionSnapshot) {
        historyOpenKey.retainAll(snapshot.connectionRuns.map(::historyKey).toSet())
    }

    /** One attached row identity for direct toggle without rebuilding the page. */
    private fun historyRows(column: LinearLayout): List<LinearLayout> =
        (0 until column.childCount).mapNotNull { column.getChildAt(it) as? LinearLayout }
            .filter { it.getChildAt(0) is LinearLayout && (it.getChildAt(0) as LinearLayout).isClickable }

    private fun historyHeaderOf(frame: LinearLayout): LinearLayout = frame.getChildAt(0) as LinearLayout

    private fun historyToggleAttached(header: LinearLayout) {
        val tappedY = rectOnScreen(header).top
        val frame = header.parent as? LinearLayout ?: return
        frame.post {
            val scroll = outerScrollOf(frame) ?: return@post
            val child = scroll.getChildAt(0) ?: return@post
            val max = (child.height - scroll.height).coerceAtLeast(0)
            val delta = rectOnScreen(header).top - tappedY
            scroll.scrollTo(0, (scroll.scrollY + delta).coerceIn(0, max))
        }
    }

    private fun rectOnScreen(view: View): android.graphics.Rect {
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        return android.graphics.Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }

    private fun outerScrollOf(view: View): ScrollView? = settings.enclosingScroll(view)

    internal fun buildHistory(snapshot: SessionSnapshot): LinearLayout {
        val column = settings.column()
        column.addView(settings.pageTitle(getString(R.string.history_title)))
        column.addView(settings.hint(getString(R.string.history_body)))
        if (snapshot.connectionRuns.isEmpty()) {
            column.addView(settings.hint(getString(R.string.history_empty)).apply {
                (layoutParams as LinearLayout.LayoutParams).topMargin = settings.dp(28)
            })
            return column
        }
        snapshot.connectionRuns.forEachIndexed { index, run ->
            column.addView(historyRun(run, index == 0))
        }
        return column
    }
    private fun historyRun(run: ConnectionRun, first: Boolean): LinearLayout {
        val open = historyKey(run) in historyOpenKey
        val frame = settings.framed()
        frame.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = settings.dp(if (first) 28 else 16) }
        val header = historyHeader(run, open)
        frame.addView(header)
        if (!open) {
            return frame
        }
        addHistoryDetail(frame, run)
        return frame
    }

    private fun historyHeader(run: ConnectionRun, open: Boolean): LinearLayout {
        val whenText = SimpleDateFormat("yyyy-MM-dd HH:mm", resources.configuration.locales[0])
            .format(Date(run.startedAtEpochMs))
        val host = run.remoteHost.ifBlank { getString(R.string.history_unknown_host) }
        val result = getString(if (run.succeeded) R.string.history_success else R.string.history_failure)
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = settings.dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = "$host, $whenText, $result"
        }
        val main = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        main.addView(TextView(activity).apply {
            text = host
            textSize = 17f
            typeface = settings.weight(650)
            setTextColor(getColor(R.color.mirax_on_surface))
        })
        main.addView(TextView(activity).apply {
            text = whenText
            textSize = 14f
            setTextColor(getColor(R.color.mirax_hint))
            setPadding(0, settings.dp(4), 0, 0)
        })
        header.addView(main, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(activity).apply {
            text = result
            textSize = 13f
            typeface = settings.weight(700)
            setTextColor(getColor(if (run.succeeded) R.color.mirax_link else R.color.mirax_bad))
            setPadding(settings.dp(12), 0, 0, 0)
        })
        applyHistoryHeaderState(header, open)
        header.setOnClickListener { toggleHistoryRow(header) }
        return header
    }

    private fun applyHistoryHeaderState(header: LinearLayout, open: Boolean) {
        val state = getString(if (open) R.string.history_expanded else R.string.history_collapsed)
        header.stateDescription = state
        header.isSelected = open
    }

    private fun toggleHistoryRow(header: LinearLayout) {
        val scroll = outerScrollOf(header) ?: return
        val runs = MiraxApp.instance.session.snapshot().connectionRuns
        val column = settings.contentColumn(scroll)
        val frames = historyRows(column)
        if (frames.size != runs.size) {
            activity.navigation.render(MiraxApp.instance.session.snapshot())
            return
        }
        // Bound once: installed rows and their runs share one index map.
        val tapped = frames.indexOfFirst { historyHeaderOf(it) === header }
        if (tapped < 0 || tapped >= runs.size) return
        val tappedKey = historyKey(runs[tapped])
        historyOpenKey.retainAll(runs.map(::historyKey).toSet())
        frames.forEachIndexed { index, frame ->
            val rowHeader = historyHeaderOf(frame)
            if (index != tapped && frame.childCount > 1) {
                closeHistoryFrame(frame)
                applyHistoryHeaderState(rowHeader, false)
            }
        }
        val frame = frames[tapped]
        val rowHeader = historyHeaderOf(frame)
        if (frame.childCount > 1) {
            closeHistoryFrame(frame)
            historyOpenKey.remove(tappedKey)
            applyHistoryHeaderState(rowHeader, false)
        } else {
            addHistoryDetail(frame, runs[tapped])
            historyOpenKey.clear()
            historyOpenKey.add(tappedKey)
            applyHistoryHeaderState(rowHeader, true)
        }
        historyToggleAttached(header)
    }

    private fun addHistoryDetail(frame: LinearLayout, run: ConnectionRun) {
        val labelWidth = factLabelColumnWidth(
            frame,
            (run.metadata + run.configuration).map { it.label },
        )
        frame.addView(settings.frameLabel(getString(R.string.history_metadata), topDp = 16))
        frame.addView(kv(run.metadata.map { it.label to it.value }, labelWidth))
        frame.addView(settings.frameLabel(getString(R.string.history_configuration), topDp = 16))
        frame.addView(kv(run.configuration.map { it.label to it.value }, labelWidth))
        frame.addView(historyLogScroller(run.log.ifBlank { getString(R.string.fact_none) }))
    }
    private fun historyModesValue(label: String, value: String): View {
        // Long multi-mode lists stay an ordinary Settings fact: first 3, then +N.
        val formatted = factValue(label, value)
        val modes = formatted.split("\n").filter { it.isNotBlank() }
        if (label != "standard modes" || modes.size <= 3) {
            return TextView(activity).apply {
                text = formatted
                textSize = 14f
                setTextColor(getColor(R.color.mirax_on_surface))
                setLineSpacing(0f, 1.45f)
            }
        }
        val full = modes.joinToString("\n")
        val head = modes.take(3).joinToString("\n")
        val restCount = modes.size - 3
        val body = TextView(activity).apply {
            text = head
            textSize = 14f
            setTextColor(getColor(R.color.mirax_on_surface))
            setLineSpacing(0f, 1.45f)
        }
        val toggle = TextView(activity).apply {
            tag = "history-standard-modes"
            textSize = 14f
            setTextColor(getColor(R.color.mirax_muted))
            setLineSpacing(0f, 1.45f)
            minHeight = settings.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            val collapsed = getString(R.string.history_standard_modes_more, restCount)
            text = collapsed
            contentDescription = collapsed
            stateDescription = getString(R.string.history_collapsed)
            settings.clipRipple(this)
            setOnClickListener {
                val expanded = body.text.toString() != full
                body.text = if (expanded) full else head
                val shown = if (expanded) {
                    getString(R.string.history_standard_modes_less)
                } else {
                    collapsed
                }
                text = shown
                contentDescription = shown
                isSelected = expanded
                stateDescription = getString(
                    if (expanded) R.string.history_expanded else R.string.history_collapsed,
                )
            }
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(body)
            addView(toggle)
        }
    }

    private fun historyKey(run: ConnectionRun): String = "${run.startedAtEpochMs}:${run.remoteHost}:${run.succeeded}"

    private fun closeHistoryFrame(frame: LinearLayout) {
        while (frame.childCount > 1) frame.removeViewAt(1)
    }

    private fun historyLogScroller(text: String): View {
        val log = settings.logText(text)
        val viewportDp = (resources.configuration.screenHeightDp / 2).coerceIn(180, 280)
        val body = ScrollView(activity).apply {
            tag = "history-terminal"
            isFillViewport = false
            isNestedScrollingEnabled = true
            visibility = View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                settings.dp(viewportDp),
            )
            addView(
                log,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = settings.dp(16) }
            background = settings.rounded(R.color.mirax_frame, 16, R.color.mirax_stroke, 1)
            setPadding(settings.dp(16), settings.dp(18), settings.dp(16), settings.dp(16))
            addView(settings.frameLabel(getString(R.string.history_log), topDp = 0))
            addView(settings.hint(getString(R.string.history_log_hint)).apply {
                textSize = 13f
                setPadding(0, settings.dp(4), 0, settings.dp(8))
            })
            addView(body)
        }
    }

    private fun kv(
        rows: List<Pair<String, String>>,
        labelWidth: Int,
    ): TableLayout {
        return TableLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setColumnShrinkable(1, true)
            setColumnStretchable(1, true)
            rows.forEachIndexed { index, (label, value) ->
                addView(
                    TableRow(context).apply {
                        gravity = Gravity.TOP
                        addView(
                            TextView(context).apply {
                                text = factLabel(label)
                                textSize = 14f
                                setTextColor(getColor(R.color.mirax_muted))
                                setLineSpacing(0f, 1.45f)
                            },
                            TableRow.LayoutParams(
                                labelWidth,
                                TableRow.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                marginEnd = settings.dp(12)
                                bottomMargin = if (index == rows.lastIndex) 0 else settings.dp(8)
                            },
                        )
                        addView(
                            if (label == "standard modes") {
                                historyModesValue(label, value)
                            } else {
                                TextView(context).apply {
                                    text = factValue(label, value)
                                    textSize = 14f
                                    setTextColor(getColor(R.color.mirax_on_surface))
                                    setLineSpacing(0f, 1.45f)
                                }
                            },
                            TableRow.LayoutParams(
                                0,
                                TableRow.LayoutParams.WRAP_CONTENT,
                                1f,
                            ).apply {
                                bottomMargin = if (index == rows.lastIndex) 0 else settings.dp(8)
                            },
                        )
                    },
                    TableLayout.LayoutParams(
                        TableLayout.LayoutParams.MATCH_PARENT,
                        TableLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        }
    }

    private fun factLabelColumnWidth(frame: LinearLayout, labels: List<String>): Int {
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                14f,
                resources.displayMetrics,
            )
        }
        val widest = labels.maxOfOrNull { paint.measureText(factLabel(it)) } ?: 0f
        val frameWidthPx = if (frame.width > 0) {
            frame.width
        } else {
            settings.dp(minOf(resources.configuration.screenWidthDp, 480) - 2 * 28)
        }
        val horizontal = frame.paddingLeft + frame.paddingRight + settings.dp(12)
        // Keep value col usable: labels take roughly half fact width.
        val cap = ((frameWidthPx - horizontal).coerceAtLeast(0)) / 2
        return minOf(widest.toInt().coerceAtLeast(settings.dp(72)), cap)
    }

    private fun factLabel(label: String): String {
        return when (label) {
            "broadcast name" -> getString(R.string.fact_broadcast_name)
            "custom resolutions" -> getString(R.string.fact_custom_resolutions)
            "standard modes" -> getString(R.string.fact_standard_modes)
            "touch" -> getString(R.string.fact_touch)
            "selected mode" -> getString(R.string.fact_selected_mode)
            "outcome" -> getString(R.string.fact_outcome)
            else -> label
        }
    }

    private fun factValue(label: String, value: String): String {
        return when {
            label == "broadcast name" -> value
            value == "none" -> getString(R.string.fact_none)
            label == "touch" && (value == "on" || value == "touch") -> getString(R.string.fact_touch_on)
            label == "touch" && (value == "off" || value == "display only") ->
                getString(R.string.fact_touch_off)
            label == "standard modes" || label == "custom resolutions" ->
                value.replace(", ", "\n")
            else -> value
        }
    }
}
