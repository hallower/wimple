package kr.blogspot.charlie0301.wimple

import android.os.Bundle
import android.os.Message
import android.widget.Toast
import androidx.preference.CheckBoxPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.Preference.OnPreferenceChangeListener
import androidx.preference.Preference.OnPreferenceClickListener
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.model.Section

/**
 * "일반" sub-screen of the host settings two-pane layout. Owns logout, section switcher,
 * floating-button picker, and biometric toggle. Receives [CommandID.GET_ALL_SECTION_RECEIVED]
 * via [SettingsHostFragment] to populate the section list once the server response arrives.
 */
class GeneralSettingsFragment : PreferenceFragmentCompat(), IWimpleFragment {

    private val wimple = WimpleImpl.getInstance()
    private lateinit var listSections: ListPreference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        wimple.getAllSections(true)

        addPreferencesFromResource(R.xml.settings_general)

        listSections = findPreference("preference_sections")!!
        run {
            val placeholder = arrayOf<CharSequence>("Please wait for seconds")
            listSections.entries = placeholder
            listSections.entryValues = placeholder
            listSections.setValueIndex(0)
        }

        val listPages = findPreference<MultiSelectListPreference>("preference_floating_button")!!
        run {
            val entries = arrayOf(
                resources.getString(R.string.title_transaction_insert_fragment),
                resources.getString(R.string.title_transaction_list_fragment),
                resources.getString(R.string.drawer_menu_financial_state),
                resources.getString(R.string.title_saving),
                resources.getString(R.string.title_debt),
                resources.getString(R.string.drawer_menu_income_expense),
                resources.getString(R.string.title_income),
                resources.getString(R.string.title_expense)
            )
            val entryValues = arrayOf(
                "1menu_transaction_insert",
                "2menu_transaction_list",
                "3menu_financial_overview",
                "4menu_saving",
                "5menu_debt",
                "6menu_income_expense_overview",
                "7menu_income",
                "8menu_expense"
            )
            listPages.entries = entries
            listPages.entryValues = entryValues
            listPages.onPreferenceChangeListener = OnPreferenceChangeListener { _, _ ->
                // Once the choice is stored.
                view?.post { (activity as? WimpleActivity)?.refreshFloatingButton() }
                true
            }
        }

        findPreference<ListPreference>(ThemeMode.KEY)?.onPreferenceChangeListener =
            OnPreferenceChangeListener { _, newValue ->
                // Once the choice is stored: applying it redraws this very screen.
                view?.post { ThemeMode.apply(newValue as String) }
                true
            }

        findPreference<Preference>("preference_logout")?.onPreferenceClickListener = OnPreferenceClickListener {
            val ctx = context ?: return@OnPreferenceClickListener false
            startActivity(SessionActions.logout(ctx))
            requireActivity().finish()
            false
        }

        findPreference<CheckBoxPreference>("pref_enableBiometricSignIn")?.onPreferenceChangeListener =
            OnPreferenceChangeListener { preference, newValue ->
                val host = activity ?: return@OnPreferenceChangeListener false
                val toBe = newValue as Boolean
                val appContext = host.applicationContext
                // The change is applied by hand once the owner has proven who they are.
                AppLock.authenticate(host, getString(R.string.biometric_option_description)) { outcome ->
                    when (outcome) {
                        is AppLock.Outcome.Passed -> {
                            // The owner just proved who they are: turning the lock on must
                            // not send them back through it on the next screen.
                            AppLock.markUnlocked()
                            (preference as CheckBoxPreference).isChecked = toBe
                        }
                        // A phone with no lock at all cannot guard anything: the lock may
                        // always be turned off there, and never turned on.
                        is AppLock.Outcome.NoDeviceLock ->
                            if (toBe) {
                                Toast.makeText(appContext, R.string.app_lock_needs_device_lock, Toast.LENGTH_LONG).show()
                            } else {
                                (preference as CheckBoxPreference).isChecked = false
                            }
                        is AppLock.Outcome.Failed ->
                            Toast.makeText(appContext, outcome.reason, Toast.LENGTH_SHORT).show()
                    }
                }
                false
            }
    }

    override fun handleMessage(msg: Message) {
        if (!isAdded || context == null) return

        when (msg.what) {
            CommandID.GET_ALL_SECTION_RECEIVED -> {
                @Suppress("UNCHECKED_CAST") val list = msg.obj as Collection<Section>
                if (list.isEmpty()) return

                val entries = arrayOfNulls<String>(list.size)
                val entryValues = arrayOfNulls<String>(list.size)
                var idx = 0
                list.forEachIndexed { index, section ->
                    entries[index] = section.title
                    if (wimple.defaultSectionID != null && section.id.compareTo(wimple.defaultSectionID) == 0) {
                        idx = index
                    }
                    entryValues[index] = section.id
                }

                listSections.entries = entries
                listSections.entryValues = entryValues
                listSections.setValueIndex(idx)
                listSections.onPreferenceChangeListener = OnPreferenceChangeListener { _, newValue ->
                    if (newValue.toString().compareTo(listSections.value) == 0) {
                        return@OnPreferenceChangeListener false
                    }
                    val selectedIdx = listSections.findIndexOfValue(newValue.toString())
                    if (selectedIdx == -1) return@OnPreferenceChangeListener false

                    val ctx = context ?: return@OnPreferenceChangeListener false
                    startActivity(SessionActions.switchSection(ctx, newValue.toString(), listSections.entries[selectedIdx].toString()))
                    requireActivity().finish()
                    false
                }
            }

            CommandID.POST_PAYMENT_RESPONSE_RECEIVED -> {
                val ok = msg.arg1 == 1
                val resId = if (ok) R.string.settings_sms_send_success else R.string.settings_sms_send_failed
                Toast.makeText(context, resources.getString(resId), Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun setActivityInstance(instance: WimpleActivity) {
        // No-op: sub-fragments don't track the WimpleActivity directly; the host owns it.
    }
}
