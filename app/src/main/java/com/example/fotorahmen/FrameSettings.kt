package com.example.fotorahmen

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.preference.PreferenceManager
import java.util.Calendar
import kotlin.math.abs

/** Momentaufnahme aller Einstellungen des Bilderrahmens. */
class FrameSettings private constructor(prefs: SharedPreferences) {

    /** Alle gewählten Ordner (Reihenfolge wie hinzugefügt). */
    val folders: List<Uri> = readFolders(prefs)

    val videosEnabled: Boolean = prefs.getBoolean(KEY_VIDEOS, true)
    val videoSound: Boolean = prefs.getBoolean(KEY_VIDEO_SOUND, false)
    /** Maximale Abspieldauer eines Videos, 0 = vollständig abspielen. */
    val videoMaxMs: Long = prefs.getString(KEY_VIDEO_MAX, "0")!!.toLong() * 1000

    val intervalMs: Long = prefs.getString(KEY_INTERVAL, "10")!!.toLong() * 1000
    val fadeMs: Long = prefs.getString(KEY_FADE, "1000")!!.toLong()
    val order: String = prefs.getString(KEY_ORDER, ORDER_RANDOM)!!
    val fill: Boolean = prefs.getString(KEY_SCALE, "fit") == "fill"

    val range: String = prefs.getString(KEY_RANGE, RANGE_ALL)!!
    val rangeFrom: Long = prefs.getLong(KEY_RANGE_FROM, defaultRangeFrom())
    val rangeTo: Long = prefs.getLong(KEY_RANGE_TO, startOfDay(System.currentTimeMillis()))

    val showDate: Boolean = prefs.getBoolean(KEY_SHOW_DATE, true)
    val showClock: Boolean = prefs.getBoolean(KEY_SHOW_CLOCK, false)

    /** Geste zum Aus-/Einschalten des Bildschirms: none, tap, light, both. */
    val screenGesture: String = prefs.getString(KEY_SCREEN_GESTURE, GESTURE_TAP)!!
    val tapGestureEnabled: Boolean = screenGesture == GESTURE_TAP || screenGesture == GESTURE_BOTH
    val lightGestureEnabled: Boolean = screenGesture == GESTURE_LIGHT || screenGesture == GESTURE_BOTH
    val lightSensitivity: String = prefs.getString(KEY_LIGHT_SENSITIVITY, SENSITIVITY_MEDIUM)!!

    val nightEnabled: Boolean = prefs.getBoolean(KEY_NIGHT_ENABLED, false)
    val nightStart: Int = prefs.getInt(KEY_NIGHT_START, DEFAULT_NIGHT_START)
    val nightEnd: Int = prefs.getInt(KEY_NIGHT_END, DEFAULT_NIGHT_END)

    /** Ändert sich, wenn die Wiedergabeliste neu aufgebaut werden muss. */
    val playlistSignature = "$order|$range|$rangeFrom|$rangeTo|$videosEnabled"

    /** Liegt ein Aufnahmezeitpunkt im eingestellten Zeitraum? */
    fun matches(takenAt: Long, now: Long = System.currentTimeMillis()): Boolean {
        fun monthsAgo(n: Int) = Calendar.getInstance().apply {
            timeInMillis = startOfDay(now)
            add(Calendar.MONTH, -n)
        }.timeInMillis
        return when (range) {
            RANGE_LAST_MONTH -> takenAt >= monthsAgo(1)
            RANGE_LAST_3_MONTHS -> takenAt >= monthsAgo(3)
            RANGE_LAST_YEAR -> takenAt >= monthsAgo(12)
            RANGE_THIS_YEAR -> takenAt >= Calendar.getInstance().apply {
                timeInMillis = startOfDay(now)
                set(Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
            RANGE_ON_THIS_DAY -> isAroundThisDay(takenAt, now)
            RANGE_CUSTOM -> takenAt >= rangeFrom && takenAt < rangeTo + DAY_MS
            else -> true
        }
    }

    /** „An diesem Tag“: gleicher Kalendertag (±3 Tage) in irgendeinem Jahr. */
    private fun isAroundThisDay(takenAt: Long, now: Long): Boolean {
        val today = Calendar.getInstance().apply { timeInMillis = startOfDay(now) }
        val photo = Calendar.getInstance().apply { timeInMillis = startOfDay(takenAt) }
        // Foto ins aktuelle Jahr (sowie Vor-/Folgejahr wegen Jahreswechsel) verschieben und Abstand messen.
        return (-1..1).any { offset ->
            val shifted = (photo.clone() as Calendar).apply { set(Calendar.YEAR, today.get(Calendar.YEAR) + offset) }
            abs(shifted.timeInMillis - today.timeInMillis) <= ON_THIS_DAY_TOLERANCE_DAYS * DAY_MS + DAY_MS / 2
        }
    }

    /** Ist gerade Nachtruhe? Unterstützt Zeiträume über Mitternacht (z. B. 22:00–07:00). */
    fun isNight(now: Calendar = Calendar.getInstance()): Boolean {
        if (!nightEnabled || nightStart == nightEnd) return false
        val minute = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return if (nightStart < nightEnd) minute in nightStart until nightEnd
        else minute >= nightStart || minute < nightEnd
    }

    companion object {
        const val KEY_FOLDERS = "folders"
        private const val KEY_LEGACY_FOLDER = "folder"
        const val KEY_VIDEOS = "videos_enabled"
        const val KEY_VIDEO_SOUND = "video_sound"
        const val KEY_VIDEO_MAX = "video_max"
        const val KEY_INTERVAL = "interval"
        const val KEY_FADE = "fade"
        const val KEY_ORDER = "order"
        const val KEY_SCALE = "scale"
        const val KEY_RANGE = "range"
        const val KEY_RANGE_FROM = "range_from"
        const val KEY_RANGE_TO = "range_to"
        const val KEY_SHOW_DATE = "show_date"
        const val KEY_SHOW_CLOCK = "show_clock"
        const val KEY_SCREEN_GESTURE = "screen_gesture"
        const val KEY_LIGHT_SENSITIVITY = "light_sensitivity"
        const val GESTURE_NONE = "none"
        const val GESTURE_TAP = "tap"
        const val GESTURE_LIGHT = "light"
        const val GESTURE_BOTH = "both"
        const val SENSITIVITY_LOW = "low"
        const val SENSITIVITY_MEDIUM = "medium"
        const val SENSITIVITY_HIGH = "high"
        const val KEY_NIGHT_ENABLED = "night_enabled"
        const val KEY_NIGHT_START = "night_start"
        const val KEY_NIGHT_END = "night_end"

        const val ORDER_RANDOM = "random"
        const val ORDER_NEWEST = "newest"
        const val ORDER_OLDEST = "oldest"

        const val RANGE_ALL = "all"
        const val RANGE_LAST_MONTH = "last_month"
        const val RANGE_LAST_3_MONTHS = "last_3_months"
        const val RANGE_LAST_YEAR = "last_year"
        const val RANGE_THIS_YEAR = "this_year"
        const val RANGE_ON_THIS_DAY = "on_this_day"
        const val RANGE_CUSTOM = "custom"

        const val DEFAULT_NIGHT_START = 22 * 60
        const val DEFAULT_NIGHT_END = 7 * 60
        const val DAY_MS = 24L * 60 * 60 * 1000
        private const val ON_THIS_DAY_TOLERANCE_DAYS = 3

        fun load(context: Context): FrameSettings {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            migrateLegacyFolder(context, prefs)
            return FrameSettings(prefs)
        }

        /** Übernimmt den einzelnen Ordner aus früheren App-Versionen in die Ordnerliste. */
        private fun migrateLegacyFolder(context: Context, prefs: SharedPreferences) {
            if (prefs.contains(KEY_FOLDERS)) return
            val old = prefs.getString(KEY_LEGACY_FOLDER, null)
                ?: context.getSharedPreferences("fotorahmen", Context.MODE_PRIVATE).getString("folder", null)
                ?: return
            prefs.edit().putString(KEY_FOLDERS, old).remove(KEY_LEGACY_FOLDER).apply()
        }

        private fun readFolders(prefs: SharedPreferences): List<Uri> =
            prefs.getString(KEY_FOLDERS, null).orEmpty()
                .lines().filter { it.isNotBlank() }.distinct().map(Uri::parse)

        fun saveFolders(context: Context, folders: List<Uri>) {
            PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putString(KEY_FOLDERS, folders.distinct().joinToString("\n"))
                .apply()
        }

        fun startOfDay(millis: Long): Long = Calendar.getInstance().apply {
            timeInMillis = millis
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        fun defaultRangeFrom(): Long = Calendar.getInstance().apply {
            timeInMillis = startOfDay(System.currentTimeMillis())
            add(Calendar.YEAR, -1)
        }.timeInMillis
    }
}
