package com.jun.galweather

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "설정"
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(android.R.id.content, SettingsFragment())
                .commit()
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.prefs, rootKey)

            findPreference<EditTextPreference>(Prefs.KEY_API_KEY)?.apply {
                setOnBindEditTextListener {
                    it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
                    if (p.text.isNullOrBlank()) "아직 없음 — Google AI Studio에서 무료로 발급" else "입력됨 (••••${p.text!!.takeLast(4)})"
                }
            }
            findPreference<EditTextPreference>(Prefs.KEY_HIDDEN)?.summaryProvider =
                Preference.SummaryProvider<EditTextPreference> { p ->
                    if (p.text.isNullOrBlank()) "없음 (쉼표로 구분해서 입력)" else p.text
                }

            findPreference<PreferenceCategory>("galleries")?.let { cat ->
                for (g in Galleries.ALL) {
                    cat.addPreference(SwitchPreferenceCompat(requireContext()).apply {
                        key = g.enabledPrefKey
                        title = g.name
                        summary = g.id
                        setDefaultValue(true)
                        isIconSpaceReserved = false
                        setOnPreferenceChangeListener { _, _ ->
                            // 저장된 뒤에 반영되도록 한 박자 늦게
                            view?.post { CollectWorker.sync(requireContext()) }
                            true
                        }
                    })
                }
            }
            findPreference<Preference>(Prefs.KEY_NOTIFY)?.setOnPreferenceChangeListener { _, v ->
                if (v != "none" && Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                }
                true
            }
            findPreference<Preference>("api_help")?.setOnPreferenceClickListener {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
                true
            }
            findPreference<Preference>("battery")?.setOnPreferenceClickListener {
                requestBatteryExemption()
                true
            }
        }

        override fun onResume() {
            super.onResume()
            val pm = requireContext().getSystemService(PowerManager::class.java)
            val exempt = pm.isIgnoringBatteryOptimizations(requireContext().packageName)
            findPreference<Preference>("battery")?.summary =
                if (exempt) "설정됨 — 백그라운드 수집이 안정적으로 돌아가" else "눌러서 설정 (안 하면 수집이 밀리거나 멈출 수 있어)"
        }

        @SuppressLint("BatteryLife")
        private fun requestBatteryExemption() {
            val ctx = requireContext()
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                )
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }
}
