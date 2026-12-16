package me.trinitrix.mirax.ui.home

import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import java.text.SimpleDateFormat
import java.util.Date
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.session.ConnectionRun
import me.trinitrix.mirax.session.ConnectionRunFact
import me.trinitrix.mirax.session.HistoryLoadState
import me.trinitrix.mirax.session.SessionSnapshot

/** Read-only connection list and its single detail, inline or in the end pane. */
internal class ConnectionHistoryPageHost(private val activity: MainActivity) {
    private val settings get() = activity.settings
    private val configuration get() = activity.resources.configuration
    private val dateFormat by lazy { SimpleDateFormat("yyyy-MM-dd HH:mm", configuration.locales[0]) }
    private val touchExploration get() =
        activity.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    private data class ListAnchor(val y: Int = 0, val key: String? = null, val top: Int = 0)
    private enum class FocusTarget { ROW, MODES, LOG, BACK }
    private data class FocusAnchor(val key: String, val target: FocusTarget, val accessibility: Boolean = false)
    private data class DetailView(val run: ConnectionRun, val wide: Boolean, val body: LinearLayout)
    private data class ListContent(
        val wide: Boolean,
        val loadState: HistoryLoadState,
        val keys: List<String>,
        val selected: String?,
        val inline: ConnectionRun?,
    )

    private var selection: HistorySelection? = null
    private var resolved: ConnectionRun? = null
    private var wide = false
    private var preparedRuns = emptyList<ConnectionRun>()
    private var runKeys = emptyList<String>()
    private var listContent: ListContent? = null
    private var listRevision = 0L

    private var listColumn: LinearLayout? = null
    private var rows = emptyMap<String, View>()
    private var detailView: DetailView? = null
    private var listAnchor = ListAnchor()
    private var originTop: Int? = null
    private var detailOffset: Int? = null
    private var inlinePosition = false
    private var terminalY = 0
    private var focusAnchor: FocusAnchor? = null
    private var actionAnchors = false
    private var needsRestore = false
    private var restoreListener: OneShotPreDrawListener? = null

    /** True only when the end pane has a uniquely resolved record to show. */
    internal val hasDetail: Boolean get() = wide && selection != null && resolved != null

    /** @param outState Destination for transient identities, flags and offsets only. */
    internal fun saveState(outState: Bundle) {
        rememberAnchors()
        outState.putBundle("connectionHistory", Bundle().apply {
            selection?.let {
                putString("selected", it.key)
                putBoolean("expanded", it.expanded)
            }
            putInt("listY", listAnchor.y)
            putString("listKey", listAnchor.key)
            putInt("listTop", listAnchor.top)
            originTop?.let { putInt("originTop", it) }
            detailOffset?.let { putInt("detailOffset", it) }
            putBoolean("inlinePosition", inlinePosition)
            putInt("terminalY", terminalY)
            focusAnchor?.let {
                putString("focusKey", it.key)
                putInt("focusTarget", it.target.ordinal)
                putBoolean("accessibilityFocus", it.accessibility)
            }
        })
    }

    /** @param savedInstanceState Activity state, if this is a recreation. */
    internal fun restoreState(savedInstanceState: Bundle?) {
        val state = savedInstanceState?.getBundle("connectionHistory") ?: return
        selection = state.getString("selected")?.let { HistorySelection(it, state.getBoolean("expanded")) }
        listAnchor = ListAnchor(state.getInt("listY"), state.getString("listKey"), state.getInt("listTop"))
        originTop = state.getInt("originTop").takeIf { state.containsKey("originTop") }
        detailOffset = state.getInt("detailOffset").takeIf { state.containsKey("detailOffset") }
        inlinePosition = state.getBoolean("inlinePosition")
        terminalY = state.getInt("terminalY")
        focusAnchor = state.getString("focusKey")?.let { key ->
            FocusTarget.entries.getOrNull(state.getInt("focusTarget"))?.let { target ->
                FocusAnchor(key, target, state.getBoolean("accessibilityFocus"))
            }
        }
    }

    /**
     * Reconcile selection before either pane changes.
     * @param snapshot Current history, newest first, and its load state.
     * @param wide Whether history reserves the end pane.
     */
    internal fun prepare(snapshot: SessionSnapshot, wide: Boolean) {
        val loaded = snapshot.historyLoadState == HistoryLoadState.LOADED
        val runs = snapshot.connectionRuns
        val runsChanged = runs != preparedRuns
        val selected = selection
        val next = if (runsChanged || selected?.key != resolved?.let { HistorySelection.key(it) }) {
            selected?.resolve(runs)
        } else {
            resolved
        }
        val presentationChanged = this.wide != wide || listContent?.loadState != snapshot.historyLoadState
        if (!actionAnchors && (runsChanged || presentationChanged || resolved != next)) rememberAnchors()
        actionAnchors = false
        if (runsChanged) runKeys = runs.map { HistorySelection.key(it) }
        if (selected != null && next == null &&
            (loaded || resolved != null || runKeys.count { it == selected.key } > 1)
        ) {
            if (focusAnchor?.key == selected.key) focusAnchor = null
            clearSelection()
        }
        if (loaded && runs.isEmpty()) {
            listAnchor = ListAnchor()
            focusAnchor = null
        }
        this.wide = wide
        resolved = next
        preparedRuns = runs
    }

    /** Capture anchors before replacing the history panes and release their views and snapshot data. */
    internal fun leave() {
        rememberAnchors()
        listColumn = null
        rows = emptyMap()
        detailView = null
        preparedRuns = emptyList()
        runKeys = emptyList()
        resolved = null
        listContent = null
        actionAnchors = false
        needsRestore = false
        restoreListener?.removeListener()
        restoreListener = null
    }

    /** @return Whether Back dismissed a selection without leaving history. */
    internal fun closeDetail(): Boolean {
        val selected = selection ?: return false
        rememberAnchors()
        originTop?.let { listAnchor = ListAnchor(listAnchor.y, selected.key, it) }
        focusAnchor = FocusAnchor(selected.key, FocusTarget.ROW, focusAnchor?.accessibility == true)
        clearSelection()
        actionAnchors = true
        return true
    }

    /** @return A render key for the [snapshot] list and its current presentation. */
    internal fun historyRunKey(snapshot: SessionSnapshot): String {
        val runs = snapshot.connectionRuns
        val keys = if (runs === preparedRuns) runKeys else runs.map { HistorySelection.key(it) }
        val next = ListContent(
            wide,
            snapshot.historyLoadState,
            keys,
            selection?.key.takeIf { resolved != null },
            resolved.takeUnless { wide },
        )
        if (listContent != next) {
            listContent = next
            listRevision++
        }
        return listRevision.toString()
    }

    /** @return The history column for the navigation controller's start scroll. */
    internal fun buildHistory(snapshot: SessionSnapshot): LinearLayout {
        val column = settings.column()
        listColumn = column
        if (!wide) detailView = null
        column.addView(settings.pageTitle(text(R.string.history_title)).apply {
            isAccessibilityHeading = true
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = settings.dp(8)
        })
        val runs = snapshot.connectionRuns
        val message = when {
            snapshot.historyLoadState == HistoryLoadState.FAILED -> R.string.history_load_failed
            runs.isNotEmpty() -> R.string.history_body
            snapshot.historyLoadState == HistoryLoadState.LOADING -> R.string.history_loading
            else -> R.string.history_empty
        }
        column.addView(settings.hint(text(message)).apply {
            textSize = 14f
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = settings.dp(8)
        })
        val counts = runs.groupingBy { HistorySelection.key(it) }.eachCount()
        val active = selection?.takeIf { resolved != null }
        rows = buildMap {
            runs.forEach { run ->
                val key = HistorySelection.key(run)
                val unique = counts[key] == 1
                val selected = active?.takeIf { unique && it.key == key }
                val header = historyHeader(run, key, selected != null, unique)
                if (unique) put(key, header)
                column.addView(vertical().apply {
                    addView(header)
                    if (selected != null && !wide) addView(buildDetail(run, selected))
                })
                column.addView(View(activity).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    setBackgroundColor(activity.getColor(R.color.mirax_stroke))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, settings.dp(1)))
            }
        }
        queueRestore()
        return column
    }

    /** Install the selected record in [host] only when its [snapshot] content changed. */
    internal fun renderDetail(host: FrameLayout, snapshot: SessionSnapshot) {
        val selected = selection ?: return
        val runs = snapshot.connectionRuns
        val run = (if (runs === preparedRuns) resolved else selected.resolve(runs)) ?: return
        val shown = detailView
        if (shown != null && shown.wide && shown.run == run && settings.enclosingScroll(shown.body)?.parent === host) return
        val column = settings.column()
        column.addView(runSummary(run, heading = true))
        column.addView(buildDetail(run, selected))
        host.removeAllViews()
        host.addView(settings.scroll(column))
        queueRestore()
    }

    /** Restore the new roots after Android has measured the rows and detail. */
    internal fun afterRender() {
        if (!needsRestore || restoreListener != null) return
        val column = listColumn ?: return
        val list = settings.enclosingScroll(column) ?: return
        restoreListener = list.doOnPreDraw {
            restoreListener = null
            if (listColumn !== column || !list.isAttachedToWindow) return@doOnPreDraw
            val detail = currentDetail()
            val detailScroll = detail?.body?.let(settings::enclosingScroll)
            if (column.isLayoutRequested || detailScroll?.isLayoutRequested == true) {
                afterRender()
                return@doOnPreDraw
            }
            needsRestore = false
            val terminal = detail?.body?.findViewWithTag<ScrollView>(TERMINAL_TAG)
            val anchor = focusAnchor
            val target = anchor?.let { anchorView(it, detail) }?.takeIf {
                it.isShown && activity.binding.split.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
            val restoreAccessibility = anchor?.accessibility == true && touchExploration
            if (target != null && !restoreAccessibility) {
                target.isFocusableInTouchMode = true
                target.requestFocus()
            }
            val y = listAnchor.key?.let(rows::get)?.let { row ->
                val top = listAnchor.top.coerceIn(1 - row.height.coerceAtLeast(1), (list.height - 1).coerceAtLeast(0))
                list.contentTop(row) - top
            } ?: listAnchor.y
            val detailY = if (detail != null && detailScroll != null) {
                detailOffset?.let { detailScroll.contentTop(detail.body) + it }
            } else {
                null
            }
            val detailFocus = when (anchor?.target) {
                FocusTarget.MODES -> target
                FocusTarget.LOG -> terminal.takeIf { target != null }
                else -> null
            }
            val inlineY = if (inlinePosition) detailY ?: y else y
            list.scrollTo(0, if (detailScroll === list) list.reveal(inlineY, detailFocus) else y)
            if (detailScroll != null && detailScroll !== list) {
                detailScroll.scrollTo(0, detailScroll.reveal(detailY ?: 0, detailFocus))
            }
            terminal?.scrollTo(0, terminalY)
            if (restoreAccessibility) {
                target?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
            }
        }
    }

    private fun queueRestore() {
        needsRestore = true
        restoreListener?.removeListener()
        restoreListener = null
    }

    private fun currentDetail(): DetailView? = detailView?.takeIf {
        it.body.isAttachedToWindow && HistorySelection.key(it.run) == selection?.key
    }

    private fun rememberAnchors() {
        if (needsRestore) return
        val list = listColumn?.let(settings::enclosingScroll)
            ?.takeIf { it.isAttachedToWindow && it.isLaidOut && rows.isNotEmpty() }
        val detail = currentDetail()
        val detailScroll = detail?.body?.let(settings::enclosingScroll)?.takeIf { it.isLaidOut }
        if (list == null && detailScroll == null) return
        var readingInline = false
        if (detail != null && detailScroll != null) {
            val offset = detailScroll.scrollY - detailScroll.contentTop(detail.body)
            readingInline = !detail.wide && offset in 0 until detail.body.height
            inlinePosition = readingInline || (detail.wide && detailScroll.scrollY > 0)
            detailOffset = offset.takeIf { detail.wide || readingInline }
            terminalY = detail.body.findViewWithTag<ScrollView>(TERMINAL_TAG)?.scrollY ?: 0
        }
        // The narrow detail shares its viewport with the list, not its list anchor.
        if (list != null && !readingInline) {
            val y = list.scrollY
            val row = if (y == 0) null else rows.entries.firstOrNull { (_, header) ->
                list.contentTop(header) + header.height > y
            }
            listAnchor = ListAnchor(y, row?.key, row?.let { list.contentTop(it.value) - y } ?: 0)
        }
        val focused = activity.navigation.splitPreviousFocus ?: activity.currentFocus
        val readAccessibility = touchExploration
        fun focusOf(view: View?, key: String, target: FocusTarget): FocusAnchor? = when {
            view == null -> null
            readAccessibility && view.createAccessibilityNodeInfo().isAccessibilityFocused ->
                FocusAnchor(key, target, accessibility = true)
            view === focused -> FocusAnchor(key, target)
            else -> null
        }
        val key = selection?.key
        focusAnchor = if (detail == null || key == null) null else {
            focusOf(detail.body.findViewWithTag<View>(MODES_TAG), key, FocusTarget.MODES)
                ?: focusOf(detail.body.findViewWithTag<ScrollView>(TERMINAL_TAG)?.getChildAt(0), key, FocusTarget.LOG)
                ?: focusOf(activity.binding.endBack.takeIf { detail.wide }, key, FocusTarget.BACK)
        }
        if (focusAnchor == null && list != null) {
            focusAnchor = rows.entries.firstNotNullOfOrNull { (rowKey, row) -> focusOf(row, rowKey, FocusTarget.ROW) }
        }
    }

    private fun anchorView(anchor: FocusAnchor, detail: DetailView?): View? {
        val body = detail?.body.takeIf { anchor.key == selection?.key }
        return when (anchor.target) {
            FocusTarget.ROW -> rows[anchor.key]
            FocusTarget.MODES -> body?.findViewWithTag<View>(MODES_TAG)
            FocusTarget.LOG -> body?.findViewWithTag<ScrollView>(TERMINAL_TAG)?.getChildAt(0)
            FocusTarget.BACK -> activity.binding.endBack.takeIf { body != null && wide } ?: rows[anchor.key]
        }
    }

    private fun ScrollView.contentTop(view: View): Int = Rect().apply {
        view.getDrawingRect(this)
        offsetDescendantRectToMyCoords(view, this)
    }.top

    private fun ScrollView.reveal(y: Int, target: View?): Int {
        if (target == null) return y
        val top = contentTop(target)
        return if (top >= y + height || top + target.height <= y) top else y
    }

    private fun selectRow(key: String, header: View) {
        val snapshot = MiraxApp.instance.session.snapshot()
        val tapped = HistorySelection(key)
        if (tapped.resolve(snapshot.connectionRuns) != null) {
            val scroll = settings.enclosingScroll(header)?.takeIf { header.isLaidOut }
            val top = scroll?.let { it.contentTop(header) - it.scrollY }
            if (key == selection?.key) {
                if (!wide) {
                    originTop = top ?: originTop
                    closeDetail()
                }
            } else {
                rememberAnchors()
                originTop = top
                if (top != null && scroll != null) listAnchor = ListAnchor(scroll.scrollY, key, top)
                resetDetailAnchors()
                selection = tapped
                val accessible = touchExploration && header.createAccessibilityNodeInfo().isAccessibilityFocused
                focusAnchor = FocusAnchor(key, FocusTarget.ROW, accessible).takeIf { accessible || header.isFocused }
                actionAnchors = true
            }
        }
        activity.navigation.render(snapshot)
    }

    private fun clearSelection() {
        selection = null
        originTop = null
        detailView = null
        resetDetailAnchors()
    }

    private fun resetDetailAnchors() {
        detailOffset = null
        inlinePosition = false
        terminalY = 0
    }

    private fun historyHeader(run: ConnectionRun, key: String, selected: Boolean, unique: Boolean): LinearLayout {
        val summary = runSummary(run, heading = false)
        return object : LinearLayout(activity) {
            override fun getAccessibilityClassName(): CharSequence =
                if (isClickable) Button::class.java.name else LinearLayout::class.java.name
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = settings.dp(48)
            setPaddingRelative(settings.dp(8), settings.dp(4), settings.dp(8), settings.dp(4))
            addView(summary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (unique) {
                contentDescription = summary.contentDescription
                summary.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                isFocusable = true
                isSelected = selected
                stateDescription = disclosureState(selected)
                background = focusBackground(selected)
                settings.clipRipple(this)
                setOnClickListener { selectRow(key, this) }
                val marker = if (wide && selected) {
                    TextView(context).apply {
                        text = "✓"
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                        setTextColor(activity.getColor(R.color.mirax_link))
                        gravity = Gravity.CENTER
                    }
                } else {
                    ImageView(context).apply {
                        setImageDrawable(activity.getDrawable(R.drawable.ic_nav_back)?.mutate()?.apply {
                            isAutoMirrored = wide
                        })
                        imageTintList = ColorStateList.valueOf(activity.getColor(R.color.mirax_hint))
                        rotation = if (wide) 180f else if (selected) 90f else 270f
                    }
                }
                marker.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(marker, LinearLayout.LayoutParams(settings.dp(16), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = settings.dp(8)
                })
            } else {
                summary.isScreenReaderFocusable = true
            }
        }
    }

    private fun runSummary(run: ConnectionRun, heading: Boolean): LinearLayout {
        val host = run.remoteHost.ifBlank { text(R.string.history_unknown_host) }
        val date = dateFormat.format(Date(run.startedAtEpochMs))
        val result = text(if (run.succeeded) R.string.history_success else R.string.history_failure)
        return vertical().apply {
            if (!heading) contentDescription = "$host, $date, $result"
            addView(factText(host).apply {
                textSize = if (heading) 22f else 16f
                typeface = settings.weight(650)
                setLineSpacing(0f, 1f)
                isAccessibilityHeading = heading
            })
            addView(factText("", R.color.mirax_hint).apply {
                textSize = 13f
                setLineSpacing(0f, 1f)
                text = SpannableStringBuilder().append(date).append("  ·  ").apply {
                    val start = length
                    append(result)
                    setSpan(
                        ForegroundColorSpan(activity.getColor(if (run.succeeded) R.color.mirax_link else R.color.mirax_bad)),
                        start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            })
        }
    }

    private fun buildDetail(run: ConnectionRun, selected: HistorySelection): LinearLayout = vertical().apply {
        setPadding(0, 0, 0, settings.dp(8))
        addView(section(R.string.history_metadata))
        addView(facts(run.metadata, selected))
        addView(section(R.string.history_configuration))
        addView(facts(run.configuration, selected))
        addView(section(R.string.history_log))
        addView(settings.hint(text(R.string.history_log_hint)).apply {
            textSize = 13f
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = settings.dp(4)
        })
        addView(historyLogScroller(run.log.ifBlank { text(R.string.fact_none) }))
        detailView = DetailView(run, wide, this)
    }

    private fun facts(rows: List<ConnectionRunFact>, selected: HistorySelection): LinearLayout = vertical().apply {
        val stack = configuration.fontScale >= 1.45f || (!wide && configuration.screenWidthDp < 300)
        rows.forEach { (label, value) ->
            addView(LinearLayout(activity).apply {
                orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, settings.dp(4))
                val name = factText(factLabel(label), R.color.mirax_muted)
                val formatted = factValue(label, value)
                val content = if (label == "standard modes") modesValue(formatted, selected) else factText(formatted)
                if (stack) {
                    addView(name)
                    addView(content)
                } else {
                    addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply {
                        marginEnd = settings.dp(8)
                    })
                    addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f))
                }
            })
        }
    }

    private fun modesValue(formatted: String, selected: HistorySelection): View {
        val modes = selected.modes(formatted)
        if (modes.moreCount == 0) return factText(modes.preview)
        val more = activity.getString(R.string.history_standard_modes_more, modes.moreCount)
        val extra = factText(modes.extra)
        val toggle = object : TextView(activity) {
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }.apply {
            tag = MODES_TAG
            minHeight = settings.dp(48)
            minWidth = settings.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            textSize = 14f
            isFocusable = true
            setTextColor(activity.getColor(R.color.mirax_link))
            background = focusBackground()
            settings.clipRipple(this)
        }
        fun show(expanded: Boolean) {
            toggle.text = if (expanded) text(R.string.history_standard_modes_less) else more
            toggle.stateDescription = disclosureState(expanded)
            extra.visibility = if (expanded) View.VISIBLE else View.GONE
        }
        show(selected.expanded)
        toggle.setOnClickListener {
            val snapshot = MiraxApp.instance.session.snapshot()
            val current = selection?.takeIf { it.key == selected.key }
            if (current != null && current.resolve(snapshot.connectionRuns) != null) {
                val next = current.copy(expanded = !current.expanded)
                selection = next
                extra.text = next.modes(formatted).extra
                show(next.expanded)
            }
            activity.navigation.render(snapshot)
        }
        return vertical().apply {
            addView(factText(modes.preview))
            addView(toggle)
            addView(extra)
        }
    }

    private fun historyLogScroller(content: String): ScrollView {
        val cap = settings.dp((configuration.screenHeightDp / 2).coerceIn(180, 280))
        return object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = when (MeasureSpec.getMode(heightMeasureSpec)) {
                    MeasureSpec.EXACTLY -> heightMeasureSpec
                    MeasureSpec.AT_MOST ->
                        MeasureSpec.makeMeasureSpec(minOf(cap, MeasureSpec.getSize(heightMeasureSpec)), MeasureSpec.AT_MOST)
                    else -> MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST)
                }
                super.onMeasure(widthMeasureSpec, height)
            }
        }.apply {
            tag = TERMINAL_TAG
            isNestedScrollingEnabled = true
            background = settings.rounded(R.color.mirax_surface, 8, R.color.mirax_stroke)
            addView(settings.logText(content).apply {
                minHeight = settings.dp(48)
                setHorizontallyScrolling(false)
                setPaddingRelative(settings.dp(8), settings.dp(6), settings.dp(8), settings.dp(6))
            }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun vertical(): LinearLayout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    private fun section(res: Int): TextView = settings.frameLabel(text(res), topDp = 12).apply {
        isAccessibilityHeading = true
        (layoutParams as LinearLayout.LayoutParams).bottomMargin = settings.dp(4)
    }

    private fun factText(value: String, color: Int = R.color.mirax_on_surface): TextView = TextView(activity).apply {
        text = value
        textSize = 14f
        setTextColor(activity.getColor(color))
        setLineSpacing(0f, 1.25f)
    }

    private fun focusBackground(selected: Boolean = false): StateListDrawable {
        val fill = if (selected) R.color.mirax_chip_on else android.R.color.transparent
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), settings.rounded(fill, 8, R.color.mirax_link, 2))
            addState(intArrayOf(), settings.rounded(fill, 8))
        }
    }

    private fun text(res: Int): String = activity.getString(res)

    private fun disclosureState(open: Boolean): String = text(if (open) R.string.history_expanded else R.string.history_collapsed)

    private fun factLabel(label: String): String = when (label) {
        "broadcast name" -> text(R.string.fact_broadcast_name)
        "custom resolutions" -> text(R.string.fact_custom_resolutions)
        "standard modes" -> text(R.string.fact_standard_modes)
        "touch" -> text(R.string.fact_touch)
        "selected mode" -> text(R.string.fact_selected_mode)
        "outcome" -> text(R.string.fact_outcome)
        else -> label
    }

    private fun factValue(label: String, value: String): String = when {
        label == "broadcast name" -> value
        value == "none" -> text(R.string.fact_none)
        label == "touch" && (value == "on" || value == "touch") -> text(R.string.fact_touch_on)
        label == "touch" && (value == "off" || value == "display only") -> text(R.string.fact_touch_off)
        label == "standard modes" || label == "custom resolutions" -> value.replace(", ", "\n")
        else -> value
    }

    private companion object {
        const val MODES_TAG = "history-standard-modes"
        const val TERMINAL_TAG = "history-terminal"
    }
}
