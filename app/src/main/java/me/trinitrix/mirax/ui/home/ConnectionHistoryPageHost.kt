package me.trinitrix.mirax.ui.home

import android.content.res.ColorStateList
import android.graphics.Rect
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.TypefaceSpan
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
import androidx.appcompat.widget.AppCompatTextView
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
    private val settings get() = activity.settings.style
    private val configuration get() = activity.resources.configuration
    private val dateFormat by lazy { SimpleDateFormat("yyyy-MM-dd HH:mm", configuration.locales[0]) }
    private val touchExploration get() =
        activity.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    /**
     * @property y Pixel fallback when the anchored row is gone.
     * @property key Occurrence key of the anchor row.
     * @property top Row position relative to the viewport.
     */
    private data class ListAnchor(val y: Int = 0, val key: String? = null, val top: Int = 0)

    /** Focusable locations that have a counterpart after rendering. */
    private enum class FocusTarget { ROW, MODES, LOG, BACK }

    /** Which scrolls can safely move during the pending restore. */
    private enum class RestoreScope { DETAIL, BOTH }

    /**
     * @property key Occurrence that owns the control.
     * @property target Control to focus.
     * @property accessibility Whether to restore screen reader focus instead of input focus.
     */
    private data class FocusAnchor(val key: String, val target: FocusTarget, val accessibility: Boolean = false)

    /**
     * @property key Matched occurrence key.
     * @property run Record from the same snapshot as [key].
     */
    private data class ResolvedRun(val key: String, val run: ConnectionRun)

    /**
     * @property record Record shown, including its occurrence identity.
     * @property wide Whether [body] is in the end pane.
     * @property body Shared detail view.
     */
    private data class DetailView(val record: ResolvedRun, val wide: Boolean, val body: LinearLayout)

    /**
     * @property wide Whether the list uses split layout.
     * @property loadState Load status shown above the rows.
     * @property keys Ordered row identities, independent of selection.
     */
    private data class ListContent(val wide: Boolean, val loadState: HistoryLoadState, val keys: List<String>)

    private var selection: HistorySelection? = null
    private var resolved: ResolvedRun? = null
    private var wide = false
    private var preparedRuns = emptyList<ConnectionRun>()
    private var runKeys = emptyList<String>()
    private var listContent: ListContent? = null
    private var listRevision = 0L

    private var listColumn: LinearLayout? = null
    private var rows = emptyMap<String, HistoryHeader>()
    private var detailView: DetailView? = null
    private var listAnchor = ListAnchor()
    private var originTop: Int? = null
    private var detailOffset: Int? = null
    private var inlinePosition = false
    private var terminalY = 0
    private var focusAnchor: FocusAnchor? = null
    private var actionAnchors = false
    private var restoreScope: RestoreScope? = null
    private var restoreListener: OneShotPreDrawListener? = null

    /** True only when the end pane has a uniquely resolved record to show. */
    internal val hasDetail: Boolean get() = wide && selection != null && resolved != null

    /** @return Occurrence key of the current selection, if any. */
    internal val selectedKey: String? get() = selection?.key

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
        if (runsChanged) runKeys = HistorySelection.keys(runs)
        val selected = selection
        val previous = resolved
        val next = if (runsChanged || selected?.key != previous?.key) {
            selected?.key?.let { key -> runs.getOrNull(runKeys.indexOf(key))?.let { ResolvedRun(key, it) } }
        } else {
            previous
        }
        val presentationChanged = this.wide != wide || listContent?.loadState != snapshot.historyLoadState
        if (!actionAnchors && (runsChanged || presentationChanged || previous != next)) rememberAnchors()
        actionAnchors = false
        if (selected != null && next == null && (loaded || previous != null)) {
            if (focusAnchor?.key == selected.key) focusAnchor = null
            clearSelection()
        }
        if (loaded && runs.isEmpty()) {
            listAnchor = ListAnchor()
            focusAnchor = null
        }
        if (previous?.key != next?.key) {
            previous?.key?.let { rows[it]?.showSelection(false) }
            next?.key?.let { rows[it]?.showSelection(true) }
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
        restoreScope = null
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
        queueRestore(RestoreScope.BOTH)
        actionAnchors = true
        return true
    }

    /**
     * @param snapshot The snapshot passed to [prepare].
     * @return A render key that stays stable when only the disclosure changes.
     */
    internal fun historyRunKey(snapshot: SessionSnapshot): String {
        val next = ListContent(wide, snapshot.historyLoadState, runKeys)
        if (listContent != next) {
            listContent = next
            listRevision++
        }
        return listRevision.toString()
    }

    /**
     * @param snapshot The snapshot passed to [prepare].
     * @return The history column for the navigation controller's start scroll.
     */
    internal fun buildHistory(snapshot: SessionSnapshot): LinearLayout {
        val column = settings.column()
        listColumn = column
        if (detailView?.wide == false) detachDetail()
        column.addView(settings.pageTitle(text(R.string.history_title)).apply { isAccessibilityHeading = true })
        val runs = snapshot.connectionRuns
        val message = when {
            snapshot.historyLoadState == HistoryLoadState.FAILED -> R.string.history_load_failed
            runs.isNotEmpty() -> R.string.history_body
            snapshot.historyLoadState == HistoryLoadState.LOADING -> R.string.history_loading
            else -> R.string.history_empty
        }
        column.addView(settings.hint(text(message)))
        val activeKey = resolved?.key
        rows = buildMap {
            runs.forEachIndexed { index, run ->
                val key = runKeys[index]
                val header = HistoryHeader(run, key, wide, key == activeKey)
                put(key, header)
                column.addView(settings.framed().apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = settings.dp(if (index == 0) 28 else 16) }
                    addView(header)
                })
            }
        }
        queueRestore(RestoreScope.BOTH)
        return column
    }

    /**
     * @param snapshot Current history snapshot.
     * @return Record matched to the selection, or null when it cannot be resolved.
     */
    private fun currentRecord(snapshot: SessionSnapshot): ResolvedRun? {
        val selected = selection ?: return null
        val runs = snapshot.connectionRuns
        return if (runs === preparedRuns) resolved?.takeIf { it.key == selected.key }
        else selected.key.let { key -> runs.getOrNull(runKeys.indexOf(key))?.let { ResolvedRun(key, it) } }
    }

    /**
     * Updates only the end pane when the selected occurrence or its content changes.
     * @param host End pane content container.
     * @param snapshot Current history snapshot.
     */
    internal fun renderDetail(host: FrameLayout, snapshot: SessionSnapshot) {
        val record = currentRecord(snapshot) ?: return
        val selected = selection ?: return
        val shown = detailView
        if (shown != null && shown.wide && shown.record == record &&
            settings.enclosingScroll(shown.body)?.parent === host
        ) return
        val column = settings.column().apply {
            setPaddingRelative(paddingStart, settings.dp(18), paddingEnd, paddingBottom)
        }
        column.addView(runSummary(record.run, heading = true))
        column.addView(buildDetail(record, selected))
        host.removeAllViews()
        host.addView(settings.scroll(column))
        queueRestore(RestoreScope.DETAIL)
    }

    /** Swap only the inline detail, leaving the rows and outer scroll attached. */
    private fun renderInlineDetail() {
        val selected = selection ?: return
        val record = resolved ?: return
        val frame = rows[record.key]?.parent as? LinearLayout ?: return
        val shown = detailView
        if (shown != null && !shown.wide && shown.record == record && shown.body.parent === frame) return
        detachDetail()
        frame.addView(buildDetail(record, selected))
        queueRestore(RestoreScope.BOTH)
    }

    /** Synchronize inline content, then restore anchors after layout. */
    internal fun afterRender() {
        if (!wide) renderInlineDetail()
        val scope = restoreScope ?: return
        if (restoreListener != null) return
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
            restoreScope = null
            val terminal = detail?.body?.findViewWithTag<ScrollView>(TERMINAL_TAG)
            val anchor = focusAnchor?.takeIf { scope == RestoreScope.BOTH || it.target != FocusTarget.ROW }
            val target = anchor?.let { anchorView(it, detail) }?.takeIf {
                it.isShown && activity.binding.split.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
            val restoreAccessibility = anchor?.accessibility == true && touchExploration
            if (target != null && !restoreAccessibility) {
                target.isFocusableInTouchMode = true
                target.requestFocus()
            }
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
            if (scope == RestoreScope.BOTH) {
                val y = listAnchor.key?.let(rows::get)?.let { row ->
                    val top = listAnchor.top.coerceIn(1 - row.height.coerceAtLeast(1), (list.height - 1).coerceAtLeast(0))
                    list.contentTop(row) - top
                } ?: listAnchor.y
                val inlineY = if (inlinePosition) detailY ?: y else y
                list.scrollTo(0, if (detailScroll === list) list.reveal(inlineY, detailFocus) else y)
            }
            if (detailScroll != null && detailScroll !== list) {
                detailScroll.scrollTo(0, detailScroll.reveal(detailY ?: 0, detailFocus))
            }
            terminal?.scrollTo(0, terminalY)
            if (restoreAccessibility) {
                target?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
            }
        }
    }

    /** @param scope Viewports to restore; a pending list restore takes priority. */
    private fun queueRestore(scope: RestoreScope) {
        if (restoreScope != RestoreScope.BOTH) restoreScope = scope
        restoreListener?.removeListener()
        restoreListener = null
    }

    /** @return The attached detail only if it still shows the selected occurrence. */
    private fun currentDetail(): DetailView? = detailView?.takeIf {
        it.body.isAttachedToWindow && it.record.key == selection?.key
    }

    /** Capture scroll and focus before changing geometry, unless a restore is pending. */
    private fun rememberAnchors() {
        if (restoreScope != null) return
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

    /**
     * @param anchor Previously focused location.
     * @param detail Currently attached detail, if any.
     * @return The corresponding control for the same occurrence.
     */
    private fun anchorView(anchor: FocusAnchor, detail: DetailView?): View? {
        val body = detail?.takeIf { it.record.key == anchor.key }?.body
        return when (anchor.target) {
            FocusTarget.ROW -> rows[anchor.key]
            FocusTarget.MODES -> body?.findViewWithTag<View>(MODES_TAG)
            FocusTarget.LOG -> body?.findViewWithTag<ScrollView>(TERMINAL_TAG)?.getChildAt(0)
            FocusTarget.BACK -> activity.binding.endBack.takeIf { body != null && wide } ?: rows[anchor.key]
        }
    }

    /**
     * @param view Descendant of this scroll.
     * @return Top in content coordinates, independent of the current scroll offset.
     */
    private fun ScrollView.contentTop(view: View): Int = Rect().apply {
        view.getDrawingRect(this)
        offsetDescendantRectToMyCoords(view, this)
    }.top

    /**
     * @param y Requested scroll position.
     * @param target Control whose focus is being restored, if any.
     * @return [y] unless it would leave [target] fully out of view.
     */
    private fun ScrollView.reveal(y: Int, target: View?): Int {
        if (target == null) return y
        val top = contentTop(target)
        return if (top >= y + height || top + target.height <= y) top else y
    }

    /**
     * @param runs Records from the latest snapshot.
     * @return Whether this occurrence exists, reusing keys only for equal lists.
     */
    private fun HistorySelection.existsIn(runs: List<ConnectionRun>): Boolean =
        if (runs == preparedRuns) key in runKeys else resolve(runs) != null

    /**
     * Resolve a click against the latest snapshot, never against a captured row index.
     * @param key Occurrence key bound when the header was built.
     * @param header Origin of the scroll and focus anchors.
     */
    private fun selectRow(key: String, header: View) {
        val snapshot = MiraxApp.instance.session.snapshot()
        val tapped = HistorySelection(key)
        if (tapped.existsIn(snapshot.connectionRuns)) {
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
                if (top != null) listAnchor = ListAnchor(scroll.scrollY, key, top)
                resetDetailAnchors()
                selection = tapped
                val accessible = touchExploration && header.createAccessibilityNodeInfo().isAccessibilityFocused
                focusAnchor = FocusAnchor(key, FocusTarget.ROW, accessible).takeIf { accessible || header.isFocused }
                actionAnchors = true
            }
        }
        activity.navigation.render(snapshot)
    }

    /** Clear the selection and its position without rebuilding the list. */
    private fun clearSelection() {
        selection = null
        originTop = null
        detachDetail()
        resetDetailAnchors()
    }

    /** Remove inline content and drop the detail reference; navigation owns the end pane. */
    private fun detachDetail() {
        val shown = detailView ?: return
        if (!shown.wide) (shown.body.parent as? ViewGroup)?.removeView(shown.body)
        detailView = null
    }

    /** Start a different occurrence at the top of its detail and log. */
    private fun resetDetailAnchors() {
        detailOffset = null
        inlinePosition = false
        terminalY = 0
    }

    /**
     * A stable row with a fixed-size navigation marker.
     * @param run Record supplying the summary.
     * @param key Occurrence key bound to this row's click.
     * @param split Whether the row opens the end pane.
     * @param selected Whether this is the current occurrence.
     */
    private inner class HistoryHeader(run: ConnectionRun, key: String, private val split: Boolean, selected: Boolean) :
        LinearLayout(activity) {
        private val chevron = ImageView(context).apply {
            setImageDrawable(activity.getDrawable(R.drawable.ic_nav_back)?.mutate()?.apply { isAutoMirrored = split })
            imageTintList = ColorStateList.valueOf(activity.getColor(R.color.mirax_hint))
            if (split) rotation = 180f
        }

        init {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = settings.dp(48)
            setPaddingRelative(settings.dp(6), settings.dp(4), settings.dp(6), settings.dp(4))
            val summary = runSummary(run, heading = false)
            contentDescription = summary.contentDescription
            summary.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(summary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            chevron.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(chevron, LinearLayout.LayoutParams(settings.dp(16), settings.dp(24)).apply {
                marginStart = settings.dp(8)
            })
            isFocusable = true
            background = settings.settingsRowBackground()
            showSelection(selected)
            settings.clipRipple(this)
            setOnClickListener { selectRow(key, this) }
        }

        /** @return The button class name exposed to accessibility services for this history row. */
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

        /** @param selected Whether to show and announce the selected state without resizing the row. */
        fun showSelection(selected: Boolean) {
            isSelected = selected
            stateDescription = disclosureState(selected)
            if (!split) {
                chevron.rotation = if (selected) 90f else 270f
            }
        }
    }

    /**
     * @param run Record supplying the source, date and outcome.
     * @param heading Whether this is the end-pane heading instead of a row summary.
     * @return Summary shared by the list and detail.
     */
    private fun runSummary(run: ConnectionRun, heading: Boolean): LinearLayout {
        val host = run.remoteHost.ifBlank { text(R.string.history_unknown_host) }
        val date = dateFormat.format(Date(run.startedAtEpochMs))
        val result = text(if (run.succeeded) R.string.history_success else R.string.history_failure)
        return vertical().apply {
            if (!heading) contentDescription = "$host, $date, $result"
            addView(factText(host).apply {
                textSize = if (heading) 22f else 17f
                typeface = settings.weight(650)
                setLineSpacing(0f, 1f)
                isAccessibilityHeading = heading
            })
            addView(factText("", R.color.mirax_hint).apply {
                setLineSpacing(0f, 1f)
                setPadding(0, settings.dp(4), 0, 0)
                text = SpannableStringBuilder().append(date).append("  ·  ").apply {
                    val start = length
                    append(result)
                    setSpan(
                        ForegroundColorSpan(activity.getColor(if (run.succeeded) R.color.mirax_link else R.color.mirax_bad)),
                        start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    setSpan(TypefaceSpan(settings.weight(700)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(RelativeSizeSpan(13f / 14f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            })
        }
    }

    /**
     * @param record Matched occurrence to display.
     * @param selected Disclosure state for the same occurrence.
     * @return Shared detail content for either pane mode.
     */
    private fun buildDetail(record: ResolvedRun, selected: HistorySelection): LinearLayout = vertical().apply {
        val run = record.run
        addView(section(R.string.history_metadata))
        addView(facts(run.metadata, selected))
        addView(section(R.string.history_configuration))
        addView(facts(run.configuration, selected))
        addView(historyLogLink(record))
        detailView = DetailView(record, wide, this)
    }

    /**
     * @param record Occurrence shown in the detail.
     * @return A focusable row that opens the log page for the same occurrence.
     */
    private fun historyLogLink(record: ResolvedRun): LinearLayout = splitLink(text(R.string.history_log)) {
        val focused = focusOwner()?.takeIf { it.tag == LOG_TAG }
        rememberAnchors()
        if (focused != null) focusAnchor = FocusAnchor(record.key, FocusTarget.LOG, touchExploration)
        activity.navigation.openPage(Page.HISTORY_LOG)
    }

    /**
     * @param label Spoken and visible label of the row.
     * @param onClick Opens the row destination while preserving focusability.
     * @return A stable navigation row that stays centered with comfortable height.
     */
    private fun splitLink(label: String, onClick: () -> Unit): LinearLayout = object : LinearLayout(activity) {
        /** @return The button class name exposed to accessibility services for this split link. */
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
    }.apply {
        tag = LOG_TAG
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = settings.dp(48)
        contentDescription = label
        isFocusable = true
        background = settings.settingsRowBackground()
        setPaddingRelative(settings.dp(6), settings.dp(4), settings.dp(6), settings.dp(4))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = settings.dp(16) }
        settings.clipRipple(this)
        setOnClickListener { onClick() }
        addView(TextView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            text = label
            textSize = 15f
            typeface = settings.weight(600)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setLineSpacing(0f, 1.2f)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(ImageView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(activity.getDrawable(R.drawable.ic_nav_back)?.mutate()?.apply { isAutoMirrored = true })
            imageTintList = ColorStateList.valueOf(activity.getColor(R.color.mirax_hint))
            rotation = 180f
        }, LinearLayout.LayoutParams(settings.dp(16), settings.dp(24)).apply { marginStart = settings.dp(8) })
    }

    /**
     * @param snapshot Current history snapshot.
     * @return Standalone log page for the current selection, never sharing the detail terminal.
     */
    internal fun buildLogPage(snapshot: SessionSnapshot): LinearLayout {
        val column = settings.column()
        val record = currentRecord(snapshot) ?: return column.apply {
            addView(settings.pageTitle(text(R.string.history_title)).apply { isAccessibilityHeading = true })
            addView(settings.hint(text(R.string.history_empty)))
        }
        column.addView(runSummary(record.run, heading = true))
        column.addView(section(R.string.history_log))
        column.addView(settings.hint(text(R.string.history_log_hint)).apply {
            textSize = 13f
            setPadding(0, settings.dp(4), 0, settings.dp(8))
        })
        column.addView(historyLogScroller(record.run.log.ifBlank { text(R.string.fact_none) }, fillParent = true))
        return column
    }

    /** @return Current split or input focus before the log page takes over. */
    private fun focusOwner(): View? = activity.navigation.splitPreviousFocus ?: activity.currentFocus

    /**
     * @param rows Captured facts in display order.
     * @param selected Mode disclosure state for the displayed occurrence.
     * @return Facts that stack at large font sizes or in narrow space.
     */
    private fun facts(rows: List<ConnectionRunFact>, selected: HistorySelection): LinearLayout = vertical().apply {
        val stack = configuration.fontScale >= 1.45f || (!wide && configuration.screenWidthDp < 300)
        rows.forEachIndexed { index, (label, value) ->
            addView(LinearLayout(activity).apply {
                orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, if (index == rows.lastIndex) 0 else settings.dp(8))
                val name = factText(factLabel(label), R.color.mirax_muted)
                val formatted = factValue(label, value)
                val content = if (label == "standard modes") modesValue(formatted, selected) else factText(formatted)
                if (stack) {
                    addView(name)
                    addView(content)
                } else {
                    addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply {
                        marginEnd = settings.dp(12)
                    })
                    addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f))
                }
            })
        }
    }

    /**
     * @param formatted Newline-separated mode names.
     * @param selected Occurrence owning the disclosure.
     * @return Preview with a stable toggle when more than three modes are available.
     */
    private fun modesValue(formatted: String, selected: HistorySelection): View {
        val modes = selected.modes(formatted)
        if (modes.moreCount == 0) return factText(modes.preview)
        val more = activity.getString(R.string.history_standard_modes_more, modes.moreCount)
        val extra = factText(modes.extra)
        val toggle = object : AppCompatTextView(activity) {
            /** @return The button class name exposed to accessibility services for the mode disclosure. */
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }.apply {
            tag = MODES_TAG
            minHeight = settings.dp(48)
            minWidth = settings.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            textSize = 14f
            isFocusable = true
            setTextColor(activity.getColor(R.color.mirax_muted))
            setLineSpacing(0f, 1.45f)
            setPaddingRelative(settings.dp(6), 0, settings.dp(6), 0)
            background = settings.settingsRowBackground()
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
            if (current != null && current.existsIn(snapshot.connectionRuns)) {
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

    /**
     * @param content Log text to display verbatim.
     * @param fillParent Whether the terminal fills the page instead of a capped inline height.
     * @return Nested scroll with selectable text.
     */
    private fun historyLogScroller(content: String, fillParent: Boolean = false): ScrollView {
        val cap = settings.dp((configuration.screenHeightDp / 2).coerceIn(180, 280))
        return object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (fillParent) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }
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
            if (fillParent) {
                isFillViewport = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                )
            }
            addView(settings.logText(content).apply {
                minHeight = settings.dp(48)
                setHorizontallyScrolling(false)
            }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** @return An unframed vertical content group. */
    private fun vertical(): LinearLayout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    /**
     * @param res Title string resource.
     * @return Detail heading with the native frame spacing.
     */
    private fun section(res: Int): TextView = settings.frameLabel(text(res), topDp = 16).apply {
        isAccessibilityHeading = true
    }

    /**
     * @param value Fact label or content.
     * @param color Text color resource.
     * @return Wrapping text for the detail layout.
     */
    private fun factText(value: String, color: Int = R.color.mirax_on_surface): TextView = TextView(activity).apply {
        text = value
        textSize = 14f
        setTextColor(activity.getColor(color))
        setLineSpacing(0f, 1.45f)
    }

    /**
     * @param res String resource.
     * @return Text in the activity's locale.
     */
    private fun text(res: Int): String = activity.getString(res)

    /**
     * @param open Whether the record or mode list is disclosed.
     * @return Localized accessibility state.
     */
    private fun disclosureState(open: Boolean): String = text(if (open) R.string.history_expanded else R.string.history_collapsed)

    /**
     * @param label Stored fact name.
     * @return Localized label for known facts, or the original label.
     */
    private fun factLabel(label: String): String = when (label) {
        "broadcast name" -> text(R.string.fact_broadcast_name)
        "custom resolutions" -> text(R.string.fact_custom_resolutions)
        "standard modes" -> text(R.string.fact_standard_modes)
        "touch" -> text(R.string.fact_touch)
        "selected mode" -> text(R.string.fact_selected_mode)
        "outcome" -> text(R.string.fact_outcome)
        else -> label
    }

    /**
     * @param label Stored fact name.
     * @param value Original captured value.
     * @return Display text with known values localized and mode lists separated into lines.
     */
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
        const val LOG_TAG = "history-open-log"
    }
}
