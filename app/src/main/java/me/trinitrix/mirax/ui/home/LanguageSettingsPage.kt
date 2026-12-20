package me.trinitrix.mirax.ui.home

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.data.standby.theme.StandbyLanguage
import me.trinitrix.mirax.session.LanguagePreference
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.SettingsIntent
import me.trinitrix.mirax.ui.standby.settings.LanguagePersistenceException
import me.trinitrix.mirax.ui.standby.settings.StandbySettingsPanelModel
import me.trinitrix.mirax.ui.standby.settings.StandbySettingsSubmission

/** Language page: radio choices bound to the confirmed language persistence flow. */
internal class LanguageSettingsPage(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsPage, SettingsStyleApi by style {
    override fun signature(page: Page, snapshot: SessionSnapshot): String = Page.LANGUAGE.name

    internal var languageChoiceGroup: LinearLayout? = null
    internal var languageReady = false
    private var languageInputEnabled = true
    private var languageBindingRevision = 0L
    private var languageRestoreJob: Job? = null
    private val languageSubmission = StandbySettingsSubmission(
        dispatcher = Dispatchers.Main,
        render = ::renderLanguageChoice,
        setInputEnabled = ::setLanguageInputEnabled,
        logFailure = { Log.e("MainActivity", "Cannot persist language preference", it) },
    )

    internal fun bindPreference() {
        languageReady = false
        val revision = ++languageBindingRevision
        languageSubmission.bind(
            scope = activity.lifecycleScope,
            onStateChanged = { model ->
                val session = MiraxApp.instance.session
                session.handle(SettingsIntent.SetLanguagePreference(model.language.toSessionPreference()))
                val current = session.snapshot()
                if (activity.appliedAppLanguage == current.appLanguage) activity.navigation.render(current)
            },
            onLocaleChange = {
                activity.applyResolvedLanguage(MiraxApp.instance.session.snapshot().appLanguage)
            },
            onError = { failure ->
                if (failure !is LanguagePersistenceException || failure.uncertain) {
                    languageReady = false
                    renderLanguageChoice(languageSubmission.confirmed)
                }
                Toast.makeText(activity, R.string.standby_settings_language_failed, Toast.LENGTH_SHORT).show()
            },
        )
        languageRestoreJob = activity.lifecycleScope.launch {
            try {
                val choice = MiraxApp.instance.standbyLanguageGateway.currentChoice()
                coroutineContext.ensureActive()
                if (revision != languageBindingRevision || !activity.activityStarted || !activity.isCurrentInstance()) return@launch
                languageReady = true
                languageSubmission.updateConfirmed(languageSubmission.confirmed.withLanguage(choice))
                val session = MiraxApp.instance.session
                val preference = choice.toSessionPreference()
                if (session.snapshot().languagePreference != preference) {
                    session.handle(SettingsIntent.SetLanguagePreference(preference))
                }
                val current = session.snapshot()
                if (activity.appliedAppLanguage == current.appLanguage) {
                    activity.navigation.render(current)
                } else {
                    activity.applyResolvedLanguage(current.appLanguage)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e("MainActivity", "Cannot restore language preference", failure)
                if (revision == languageBindingRevision && activity.activityStarted && activity.isCurrentInstance()) {
                    languageReady = false
                    renderLanguageChoice(languageSubmission.confirmed)
                    Toast.makeText(activity, R.string.standby_settings_language_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    internal fun unbindPreference() {
        languageBindingRevision++
        languageRestoreJob?.cancel()
        languageRestoreJob = null
        languageSubmission.unbind()
        languageReady = false
    }

    private fun setLanguageInputEnabled(enabled: Boolean) {
        languageInputEnabled = enabled
        renderLanguageChoice(languageSubmission.confirmed)
    }

    /** @param model Confirmed language model from the persistence flow. */
    private fun renderLanguageChoice(model: StandbySettingsPanelModel) {
        val group = languageChoiceGroup ?: return
        bindLanguageRows(group, model.language.toSessionPreference())
    }

    /**
     * Rebinds native radio state without invoking the language write path.
     *
     * @param group Existing language options.
     * @param selected Confirmed language preference.
     */
    private fun bindLanguageRows(group: LinearLayout, selected: LanguagePreference) {
        for (index in 0 until group.childCount) {
            val option = group.getChildAt(index) as? RadioButton ?: continue
            option.isEnabled = languageReady && languageInputEnabled
            val checked = languageReady && option.tag == selected.name
            if (option.isChecked != checked) option.isChecked = checked
        }
    }

    private fun StandbyLanguage?.toSessionPreference(): LanguagePreference = when (this) {
        StandbyLanguage.TRADITIONAL_CHINESE -> LanguagePreference.TRADITIONAL_CHINESE
        StandbyLanguage.ENGLISH -> LanguagePreference.ENGLISH
        null -> LanguagePreference.FOLLOW_SYSTEM
    }

    /**
     * @param snapshot Initial language preference.
     * @return The language choices wired to persistence and locale handoff.
     */
    override fun build(page: Page, snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.settings_language_title)).apply { isAccessibilityHeading = true })
        val group = RadioGroup(activity).apply {
            tag = "language"
            orientation = LinearLayout.VERTICAL
        }
        for (preference in LanguagePreference.entries) {
            group.addView(RadioButton(activity).apply {
                tag = preference.name
                text = languageLabel(preference)
                styleChoiceChip(this)
                isFocusable = true
                layoutParams = RadioGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(8) }
                setOnClickListener {
                    if (style.updatingControls || !languageReady ||
                        preference == MiraxApp.instance.session.snapshot().languagePreference
                    ) return@setOnClickListener
                    val choice = when (preference) {
                        LanguagePreference.FOLLOW_SYSTEM -> null
                        LanguagePreference.TRADITIONAL_CHINESE -> StandbyLanguage.TRADITIONAL_CHINESE
                        LanguagePreference.ENGLISH -> StandbyLanguage.ENGLISH
                    }
                    languageSubmission.submit(
                        languageSubmission.confirmed.withLanguage(choice),
                        changesLocale = true,
                    ) {
                        MiraxApp.instance.standbyLanguageGateway.selectLanguage(choice)
                    }
                }
            })
        }
        languageChoiceGroup = group
        bindLanguageRows(group, snapshot.languagePreference)
        addView(group)
    }

    /**
     * Rebinds the confirmed selection without replacing the focused choice.
     *
     * @param root Existing language page.
     * @param snapshot Latest language preference.
     */
    override fun update(root: View, page: Page, snapshot: SessionSnapshot) {
        contentColumn(root).findViewWithTag<LinearLayout>("language")?.let { bindLanguageRows(it, snapshot.languagePreference) }
    }
}
