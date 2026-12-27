package com.greenkidtv.app.data

import android.content.Context
import android.content.SharedPreferences

class ParentalControlManager(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("greenkid_parental_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_BLOCKED_VIDEOS = "blocked_video_ids"
        private const val KEY_PARENT_PIN = "parent_pin"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_WATCH_TIME_LIMIT_MINS = "watch_time_limit_mins"
        private const val KEY_TIMER_START_TIME_MS = "timer_start_time_ms"
        const val DEFAULT_FEED_URL = "https://github.com/manmah/KidsTube/blob/main/android/app/src/main/assets/sample-tv-feed.json"
    }

    fun getBlockedVideoIds(): Set<String> {
        return prefs.getStringSet(KEY_BLOCKED_VIDEOS, emptySet()) ?: emptySet()
    }

    fun blockVideo(videoId: String) {
        val current = getBlockedVideoIds().toMutableSet()
        current.add(videoId)
        prefs.edit().putStringSet(KEY_BLOCKED_VIDEOS, current).apply()
    }

    fun unblockVideo(videoId: String) {
        val current = getBlockedVideoIds().toMutableSet()
        current.remove(videoId)
        prefs.edit().putStringSet(KEY_BLOCKED_VIDEOS, current).apply()
    }

    fun isVideoBlocked(videoId: String): Boolean {
        return getBlockedVideoIds().contains(videoId)
    }

    fun verifyPin(input: String): Boolean {
        val savedPin = prefs.getString(KEY_PARENT_PIN, "1234") ?: "1234"
        return input == savedPin
    }

    fun setPin(pin: String) {
        prefs.edit().putString(KEY_PARENT_PIN, pin).apply()
    }

    fun getLanguage(): String {
        return prefs.getString(KEY_APP_LANGUAGE, "ar") ?: "ar"
    }

    fun setLanguage(lang: String) {
        prefs.edit().putString(KEY_APP_LANGUAGE, lang).apply()
    }

    fun isArabic(): Boolean {
        return getLanguage() == "ar"
    }

    fun setWatchTimeLimit(minutes: Int) {
        if (minutes <= 0) {
            prefs.edit()
                .putInt(KEY_WATCH_TIME_LIMIT_MINS, 0)
                .putLong(KEY_TIMER_START_TIME_MS, 0L)
                .apply()
        } else {
            prefs.edit()
                .putInt(KEY_WATCH_TIME_LIMIT_MINS, minutes)
                .putLong(KEY_TIMER_START_TIME_MS, System.currentTimeMillis())
                .apply()
        }
    }

    fun getWatchTimeLimitMins(): Int {
        return prefs.getInt(KEY_WATCH_TIME_LIMIT_MINS, 0)
    }

    fun getRemainingTimeMillis(): Long {
        val limitMins = getWatchTimeLimitMins()
        if (limitMins <= 0) return Long.MAX_VALUE // Unlimited

        val startTime = prefs.getLong(KEY_TIMER_START_TIME_MS, 0L)
        if (startTime <= 0L) return Long.MAX_VALUE

        val elapsed = System.currentTimeMillis() - startTime
        val limitMillis = limitMins * 60 * 1000L
        val remaining = limitMillis - elapsed
        return remaining.coerceAtLeast(0L)
    }

    fun isTimeUp(): Boolean {
        val limitMins = getWatchTimeLimitMins()
        if (limitMins <= 0) return false
        return getRemainingTimeMillis() <= 0L
    }
}
