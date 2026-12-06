package com.example.fotorahmen

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.DateFormat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import java.util.Calendar
import java.util.Date

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Einstellungen"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(android.R.id.content, SettingsFragment())
                .commit()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        private val prefs: SharedPreferences get() = preferenceManager.sharedPreferences!!

        private val pickFolder =
            registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri == null) return@registerForActivityResult
                val ctx = requireContext()
                ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val folders = FrameSettings.load(ctx).folders
                if (uri !in folders) FrameSettings.saveFolders(ctx, folders + uri)
                rebuildFolderList()
            }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)

            click(KEY_ADD_FOLDER) { pickFolder.launch(null) }
            click(FrameSettings.KEY_RANGE_FROM) { pickDate(FrameSettings.KEY_RANGE_FROM) }
            click(FrameSettings.KEY_RANGE_TO) { pickDate(FrameSettings.KEY_RANGE_TO) }
            click(FrameSettings.KEY_NIGHT_START) { pickTime(FrameSettings.KEY_NIGHT_START) }
            click(FrameSettings.KEY_NIGHT_END) { pickTime(FrameSettings.KEY_NIGHT_END) }

            findPreference<ListPreference>(FrameSettings.KEY_RANGE)!!.setOnPreferenceChangeListener { _, value ->
                updateCustomRangeVisibility(value as String)
                true
            }
            findPreference<ListPreference>(FrameSettings.KEY_SCREEN_GESTURE)!!.setOnPreferenceChangeListener { _, value ->
                updateGestureVisibility(value as String)
                true
            }
            findPreference<ListPreference>(FrameSettings.KEY_LIGHT_SENSITIVITY)!!.setOnPreferenceChangeListener { _, value ->
                lightTest.setSensitivity(value as String)
                true
            }
            if (!LightWaveDetector(requireContext(), onWave = {}).isAvailable) {
                // Ohne Lichtsensor nur Tippen anbieten
                findPreference<ListPreference>(FrameSettings.KEY_SCREEN_GESTURE)!!.apply {
                    entries = arrayOf(entries[0], entries[1])
                    entryValues = arrayOf(entryValues[0], entryValues[1])
                }
            }

            rebuildFolderList()
            updateSummaries()
        }

        private fun updateGestureVisibility(gesture: String) {
            val light = gesture == FrameSettings.GESTURE_LIGHT || gesture == FrameSettings.GESTURE_BOTH
            findPreference<Preference>(FrameSettings.KEY_LIGHT_SENSITIVITY)!!.isVisible = light
            findPreference<Preference>(KEY_LIGHT_TEST)!!.isVisible = light
            if (light && isResumed) startLightTest() else lightTest.stop()
        }

        // ------------------------------------------------ Sensor-Test (Live-Anzeige)

        private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
        private var lastLux = 0f
        private var lowestLux = Float.MAX_VALUE
        private var lowestSince = 0L
        private var waveDetectedUntil = 0L
        private var lastUiUpdate = 0L

        private val lightTest by lazy {
            LightWaveDetector(
                requireContext(),
                onLux = { lux -> onTestLux(lux) },
                onWave = {
                    waveDetectedUntil = android.os.SystemClock.elapsedRealtime() + 3_000
                    updateLightTestSummary(force = true)
                },
            )
        }

        private fun startLightTest() {
            lightTest.setSensitivity(FrameSettings.load(requireContext()).lightSensitivity)
            lightTest.start()
            findPreference<Preference>(KEY_LIGHT_TEST)!!.summary = "Warte auf Messwerte vom Lichtsensor …"
        }

        private fun onTestLux(lux: Float) {
            val now = android.os.SystemClock.elapsedRealtime()
            lastLux = lux
            if (now - lowestSince > 3_000) {
                lowestLux = lux
                lowestSince = now
            }
            lowestLux = minOf(lowestLux, lux)
            updateLightTestSummary(force = false)
        }

        private fun updateLightTestSummary(force: Boolean) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (!force && now - lastUiUpdate < 150) return
            lastUiUpdate = now
            val pref = findPreference<Preference>(KEY_LIGHT_TEST) ?: return
            val status = when {
                now < waveDetectedUntil -> "✔ Wischgeste erkannt!"
                lastLux < LightWaveDetector.MIN_LUX -> "Zu dunkel für die Wischgeste – mehr Licht nötig."
                else -> "Hand kurz über den Sensor neben der Frontkamera bewegen."
            }
            pref.summary = "Aktuell: ${lastLux.toInt()} lx  ·  niedrigster Wert (3 s): ${lowestLux.toInt()} lx\n$status"
            if (now < waveDetectedUntil) uiHandler.postDelayed({ updateLightTestSummary(force = true) }, 3_100)
        }

        override fun onResume() {
            super.onResume()
            val s = FrameSettings.load(requireContext())
            if (s.lightGestureEnabled) startLightTest()
        }

        override fun onPause() {
            super.onPause()
            lightTest.stop()
            uiHandler.removeCallbacksAndMessages(null)
        }

        /** Zeigt jeden gewählten Ordner als Eintrag; Antippen bietet „Entfernen“ an. */
        private fun rebuildFolderList() {
            val category = findPreference<PreferenceCategory>(KEY_FOLDERS_CATEGORY)!!
            for (i in category.preferenceCount - 1 downTo 0) {
                val p = category.getPreference(i)
                if (p.key != KEY_ADD_FOLDER) category.removePreference(p)
            }
            val ctx = requireContext()
            val granted = ctx.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }
            FrameSettings.load(ctx).folders.forEachIndexed { index, uri ->
                category.addPreference(Preference(ctx).apply {
                    key = "folder_$index"
                    isPersistent = false
                    isIconSpaceReserved = false
                    order = index
                    title = folderLabel(uri)
                    summary = if (uri in granted) "Tippen zum Entfernen" else "Kein Zugriff mehr – bitte entfernen und neu hinzufügen"
                    setOnPreferenceClickListener { confirmRemove(uri); true }
                })
            }
        }

        private fun confirmRemove(uri: Uri) {
            AlertDialog.Builder(requireContext())
                .setTitle("Ordner entfernen?")
                .setMessage(folderLabel(uri))
                .setNegativeButton("Abbrechen", null)
                .setPositiveButton("Entfernen") { _, _ ->
                    val ctx = requireContext()
                    FrameSettings.saveFolders(ctx, FrameSettings.load(ctx).folders - uri)
                    runCatching {
                        ctx.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    rebuildFolderList()
                }
                .show()
        }

        private fun click(key: String, action: () -> Unit) {
            findPreference<Preference>(key)!!.setOnPreferenceClickListener { action(); true }
        }

        private fun updateSummaries() {
            val s = FrameSettings.load(requireContext())
            val dateFormat = DateFormat.getLongDateFormat(requireContext())
            findPreference<Preference>(FrameSettings.KEY_RANGE_FROM)!!.summary = dateFormat.format(Date(s.rangeFrom))
            findPreference<Preference>(FrameSettings.KEY_RANGE_TO)!!.summary = dateFormat.format(Date(s.rangeTo))
            findPreference<Preference>(FrameSettings.KEY_NIGHT_START)!!.summary = formatTime(s.nightStart)
            findPreference<Preference>(FrameSettings.KEY_NIGHT_END)!!.summary = formatTime(s.nightEnd)
            updateCustomRangeVisibility(s.range)
            updateGestureVisibility(s.screenGesture)
        }

        private fun updateCustomRangeVisibility(range: String) {
            val custom = range == FrameSettings.RANGE_CUSTOM
            findPreference<Preference>(FrameSettings.KEY_RANGE_FROM)!!.isVisible = custom
            findPreference<Preference>(FrameSettings.KEY_RANGE_TO)!!.isVisible = custom
        }

        /** "primary:DCIM/Camera" → "DCIM/Camera" */
        private fun folderLabel(uri: Uri): String {
            val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return uri.toString()
            val path = id.substringAfter(':', id)
            return path.ifEmpty { "Gesamter Speicher" }
        }

        private fun formatTime(minutes: Int): String {
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, minutes / 60)
                set(Calendar.MINUTE, minutes % 60)
            }
            return DateFormat.getTimeFormat(requireContext()).format(cal.time)
        }

        private fun pickDate(key: String) {
            val s = FrameSettings.load(requireContext())
            val cal = Calendar.getInstance().apply {
                timeInMillis = if (key == FrameSettings.KEY_RANGE_FROM) s.rangeFrom else s.rangeTo
            }
            DatePickerDialog(requireContext(), { _, y, m, d ->
                val picked = Calendar.getInstance().apply { clear(); set(y, m, d) }.timeInMillis
                val edit = prefs.edit().putLong(key, picked)
                // "Von" darf nicht nach "Bis" liegen und umgekehrt.
                if (key == FrameSettings.KEY_RANGE_FROM && picked > s.rangeTo) edit.putLong(FrameSettings.KEY_RANGE_TO, picked)
                if (key == FrameSettings.KEY_RANGE_TO && picked < s.rangeFrom) edit.putLong(FrameSettings.KEY_RANGE_FROM, picked)
                edit.apply()
                updateSummaries()
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
        }

        private fun pickTime(key: String) {
            val s = FrameSettings.load(requireContext())
            val current = if (key == FrameSettings.KEY_NIGHT_START) s.nightStart else s.nightEnd
            TimePickerDialog(requireContext(), { _, h, m ->
                prefs.edit().putInt(key, h * 60 + m).apply()
                updateSummaries()
            }, current / 60, current % 60, DateFormat.is24HourFormat(requireContext())).show()
        }

        companion object {
            private const val KEY_FOLDERS_CATEGORY = "folders_category"
            private const val KEY_ADD_FOLDER = "add_folder"
            private const val KEY_LIGHT_TEST = "light_test"
        }
    }
}
