/*
 * Copyright (C) 2026 yixing233 and HyperDuo contributors
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, a fork of HyperDuo, released under the GNU
 * General Public License v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo.hook.statusbar

import android.content.Context
import android.icu.util.ChineseCalendar
import android.os.Handler
import android.os.Looper
import io.github.odomu.honorduo.hook.core.SystemUiHook
import io.github.odomu.honorduo.hook.tracker.BarVisibility
import io.github.odomu.honorduo.hook.tracker.ScreenStateTracker.addListener
import io.github.odomu.honorduo.hook.tracker.ScreenStateTracker.isScreenOn
import io.github.odomu.honorduo.model.ClockPattern
import io.github.odomu.honorduo.model.ModuleConfig
import io.github.odomu.honorduo.model.Prefs
import io.github.odomu.honorduo.model.StatusAppearance
import io.github.odomu.honorduo.model.StatusState
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import android.text.format.DateFormat as AndroidDateFormat

/**
 * The time of day the capsule arrangement draws, and the repaint that keeps it
 * current.
 *
 * Nothing else in the module needs to know the time: every other reading
 * arrives as an event - a battery broadcast, a signal level, an ink change - and
 * repaints what moved. A clock has no such event; it is correct exactly until the
 * minute rolls over, so something has to wake on that boundary.
 *
 * Two decisions worth stating:
 *
 * - **Aligned to the minute boundary, not a flat 60 s.** A fixed delay from
 *   whenever the module started would leave the displayed minute changing a
 *   fraction of a second after the real one, drifting further every tick.
 * - **Nothing is formatted unless the time is on screen.** The ticker runs once
 *   per process, but each tick asks what is drawn first, so an install on any
 *   other style pays one cheap check a minute rather than a format and a repaint.
 */
internal object ClockTicker {

    private val main = Handler(Looper.getMainLooper())

    private var started = false

    private var timeFormat: DateFormat? = null

    private var is24Hour = true

    /** Rebuilt only when the system locale or 24-hour setting moves. */
    private var secondsFormat: SimpleDateFormat? = null
    private var secondsPattern = ""
    private var secondsLocale: Locale? = null

    private val ZH_DAYS = arrayOf("日", "一", "二", "三", "四", "五", "六")

    private val LUNAR_MONTHS = arrayOf(
        "正月", "二月", "三月", "四月", "五月", "六月", "七月", "八月", "九月", "十月", "冬月", "腊月",
    )
    private val LUNAR_DAYS = arrayOf(
        "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十",
    )

    // The date formats take their numerals and separators from the system locale, so they are
    // rebuilt when that locale changes rather than captured once: a static SimpleDateFormat
    // built from `Locale.getDefault()` keeps formatting in the locale the process started in.
    private var dateLocale: Locale = Locale.getDefault()
    private var FMT_SLASH_YMD = SimpleDateFormat("yyyy/MM/dd", dateLocale)
    private var FMT_ZH_MD = SimpleDateFormat("M月d日", dateLocale)
    private var FMT_ZH_YMD = SimpleDateFormat("yyyy年M月d日", dateLocale)
    private var FMT_DEF_MD = SimpleDateFormat("MM/dd", dateLocale)

    /** Rebuilds the locale-dependent date formats if the system locale moved under us. */
    @Synchronized
    private fun refreshDateFormats() {
        val locale = Locale.getDefault()
        if (locale == dateLocale) return
        dateLocale = locale
        FMT_SLASH_YMD = SimpleDateFormat("yyyy/MM/dd", locale)
        FMT_ZH_MD = SimpleDateFormat("M月d日", locale)
        FMT_ZH_YMD = SimpleDateFormat("yyyy年M月d日", locale)
        FMT_DEF_MD = SimpleDateFormat("MM/dd", locale)
    }

    // Weekdays spelled in English are locale constants, not the system locale's words.
    private val FMT_EN_SHORT = SimpleDateFormat("EEE", Locale.ENGLISH)
    private val FMT_EN_FULL = SimpleDateFormat("EEEE", Locale.ENGLISH)
    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext ?: context
        timeFormat = AndroidDateFormat.getTimeFormat(app)
        is24Hour = AndroidDateFormat.is24HourFormat(app)
        addListener { screenOn ->
            main.post {
                if (screenOn) {
                    main.removeCallbacks(tickRunnable)
                    main.post(tickRunnable)
                } else {
                    main.removeCallbacks(tickRunnable)
                }
            }
        }
        BarVisibility.addListener { shown ->
            if (shown && isScreenOn) {
                main.removeCallbacks(tickRunnable)
                main.post(tickRunnable)
            }
        }
        main.post(tickRunnable)
    }

    fun formatDate(now: Date, format: Int): String {
        refreshDateFormats()
        val fmt = when (format) {
            Prefs.CLOCK_DATE_SLASH_YMD -> FMT_SLASH_YMD
            Prefs.CLOCK_DATE_ZH_MD -> FMT_ZH_MD
            Prefs.CLOCK_DATE_ZH_YMD -> FMT_ZH_YMD
            else -> FMT_DEF_MD
        }
        return synchronized(fmt) { fmt.format(now) }
    }

    fun formatWeekday(now: Date, format: Int): String {
        val cal = Calendar.getInstance().apply { time = now }
        val dayOfWeek = cal.get(Calendar.DAY_OF_WEEK)
        val idx = (dayOfWeek - 1).coerceIn(0, 6)
        return when (format) {
            Prefs.CLOCK_WEEKDAY_ZH_SHORT -> "周" + ZH_DAYS[idx]
            Prefs.CLOCK_WEEKDAY_ZH_FULL -> "星期" + ZH_DAYS[idx]
            Prefs.CLOCK_WEEKDAY_EN_SHORT -> synchronized(FMT_EN_SHORT) { FMT_EN_SHORT.format(now) }
            Prefs.CLOCK_WEEKDAY_EN_FULL -> synchronized(FMT_EN_FULL) { FMT_EN_FULL.format(now) }
            else -> "周" + ZH_DAYS[idx]
        }
    }

    fun formatLunar(now: Date): String {
        return try {
            val cal = ChineseCalendar()
            cal.time = now
            val month = cal.get(ChineseCalendar.MONTH)
            val day = cal.get(ChineseCalendar.DAY_OF_MONTH)
            val isLeap = cal.get(ChineseCalendar.IS_LEAP_MONTH) == 1
            val m = if (month in LUNAR_MONTHS.indices) LUNAR_MONTHS[month] else "${month + 1}月"
            val d = if (day in 1..30) LUNAR_DAYS[day - 1] else "${day}日"
            (if (isLeap) "闰" else "") + m + d
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * `[time, date, weekday, lunar]` for the module's bar clock; an entry is empty when it was
     * not asked for. `lunar` defaults to false so callers that don't need it skip the
     * `ChineseCalendar` allocation entirely.
     *
     * A non-blank [pattern] takes the whole line: it is the user's own format, and the
     * date, weekday and lunar rows are tokens inside it rather than separate pieces
     * drawn beside it. The other three entries are then empty - there is nothing left
     * for them to say, and the view lays out whatever it is given.
     */
    @JvmStatic
    fun barTexts(
        date: Boolean,
        weekday: Boolean,
        dateFormatType: Int = Prefs.DEF_CLOCK_DATE_FORMAT,
        weekdayFormatType: Int = Prefs.DEF_CLOCK_WEEKDAY_FORMAT,
        lunar: Boolean = false,
        pattern: String = "",
        weather: String = "",
    ): Array<String> {
        val now = Calendar.getInstance().time
        if (pattern.isNotBlank()) {
            return arrayOf(formatPattern(now, pattern, weekdayFormatType, weather, styled = true), "", "", "")
        }
        return arrayOf(
            format(now),
            if (date) formatDate(now, dateFormatType) else "",
            if (weekday) formatWeekday(now, weekdayFormatType) else "",
            if (lunar) formatLunar(now) else "",
        )
    }

    // The clock's own text, kept until the tick or an input moves.
    //
    // The bar re-measures on every relayout and every config change, and each of those
    // asks for this line; formatting there would rebuild a string that has not changed,
    // through a formatter that would also have to be rebuilt. The bucket is the tick the
    // caller schedules on - a second when seconds are drawn, otherwise a minute - so a
    // re-measure inside the same tick costs a handful of comparisons and nothing else.
    private var cachedTexts: Array<String>? = null
    private var cachedBucket = Long.MIN_VALUE
    private var cachedDate = false
    private var cachedWeekday = false
    private var cachedDateFormat = Int.MIN_VALUE
    private var cachedWeekdayFormat = Int.MIN_VALUE
    private var cachedClockSeconds = false
    private var cachedPatternSeconds = false
    private var cachedLunar = false
    private var cachedPattern: String? = null
    private var cachedWeather: String? = null

    /** [barTexts] for one appearance, re-formatted only when the tick or an input moved. */
    @JvmStatic
    fun barTextsFor(a: StatusAppearance, weather: String): Array<String> {
        val pattern = if (a.clockPatternDraws) a.clockPatternText else ""
        val period = if (a.clockSeconds || a.clockPatternHasSeconds) 1_000L else 60_000L
        val bucket = System.currentTimeMillis() / period
        val cached = cachedTexts
        if (cached != null && bucket == cachedBucket &&
            a.clockDate == cachedDate && a.clockWeekday == cachedWeekday &&
            a.clockDateFormat == cachedDateFormat && a.clockWeekdayFormat == cachedWeekdayFormat &&
            a.clockSeconds == cachedClockSeconds &&
            a.clockPatternHasSeconds == cachedPatternSeconds &&
            a.clockLunar == cachedLunar && pattern == cachedPattern && weather == cachedWeather
        ) {
            return cached
        }
        val texts = barTexts(
            a.clockDate, a.clockWeekday, a.clockDateFormat, a.clockWeekdayFormat, a.clockLunar,
            pattern = pattern,
            weather = weather,
        )
        cachedTexts = texts
        cachedBucket = bucket
        cachedDate = a.clockDate
        cachedWeekday = a.clockWeekday
        cachedDateFormat = a.clockDateFormat
        cachedWeekdayFormat = a.clockWeekdayFormat
        cachedClockSeconds = a.clockSeconds
        cachedPatternSeconds = a.clockPatternHasSeconds
        cachedLunar = a.clockLunar
        cachedPattern = pattern
        cachedWeather = weather
        return texts
    }

    /**
     * One line of clock text from the user's own pattern.
     *
     * The lunar date and weekday are read here only when the pattern carries their
     * tokens: they are conversions this file already owns, and the weekday's wording
     * comes from the pattern's `E` run (a single `E` follows the weekday format
     * setting, while `EE` 星期x, `EEE` Thu and `EEEE` Thursday spell their formats
     * explicitly and let the row read the choice back).
     */
    fun formatPattern(
        now: Date,
        pattern: String,
        weekdayFormatType: Int,
        weather: String,
        styled: Boolean = false,
    ): String {
        val text = ClockPattern.effective(pattern)
        val wantsWeekday = ClockPattern.has(text, ClockPattern.Piece.WEEKDAY)
        val wantsLunar = ClockPattern.has(text, ClockPattern.Piece.LUNAR)
        return ClockPattern.format(
            now,
            text,
            if (wantsWeekday) formatWeekday(now, weekdayFormatType) else "",
            if (wantsLunar) formatLunar(now) else "",
            weather,
            weekdayAt = if (wantsWeekday) {
                { run -> formatWeekday(now, ClockPattern.weekdayFormatForRun(run)) }
            } else {
                null
            },
            styled = styled,
        )
    }

    /** Formats and repaints now, so a just-placed clock is not blank for a minute. */
    fun refresh() {
        try {
            publishNow()
        } catch (_: Throwable) {
        }
    }

    private val tickRunnable = Runnable { tick() }

    private fun tick() {
        if (!isScreenOn) return
        var delay = MAX_LATENESS_MS
        try {
            if (BarVisibility.shown && !StatusBarRowManager.suppressed && timeFormat != null && usesClock()) publishNow()
            // Recomputed either way: the style can be switched at any moment and
            // the next tick should already be aligned to the boundary.
            delay = millisToNextMinute()
        } catch (_: Throwable) {
            // keep ticking
        } finally {
            // In a finally, deliberately: a ticker that died on one bad frame
            // would leave the clock frozen for the life of the process.
            main.postDelayed(tickRunnable, delay.coerceAtLeast(1L))
        }
    }

    /**
     * Whether anything on screen wants the time.
     *
     * Asks the same rule the suppression asks, so the renderer drawing the time
     * and the hook hiding the bar's own copy cannot disagree.
     */
    private fun usesClock(): Boolean = ModuleConfig.appearance().hidesStatusClock()

    /**
     * The time in the user's own locale format.
     *
     * `getTimeFormat` rather than a pattern of this module's own: the bar's
     * clock follows the system setting, and a second clock that disagreed with
     * every other one on the phone would read as a bug.
     */
    private fun seconds(): Boolean = ModuleConfig.appearance().clockSeconds

    private fun format(now: Date): String {
        if (!seconds()) {
            return timeFormat?.format(now).orEmpty()
        }
        // A separate pattern rather than a flag on the locale formatter: the system
        // format is "the time without seconds", and there is no portable way to ask it
        // for one more field. The 24-hour choice is still the system's.
        val pattern = if (is24Hour) "HH:mm:ss" else "h:mm:ss"
        val locale = Locale.getDefault()
        var fmt = secondsFormat
        if (fmt == null || pattern != secondsPattern || locale != secondsLocale) {
            fmt = SimpleDateFormat(pattern, locale)
            secondsFormat = fmt
            secondsPattern = pattern
            secondsLocale = locale
        }
        return synchronized(fmt) { fmt.format(now) }
    }

    /** Milliseconds from now to the top of the next minute. */
    private fun millisToNextMinute(): Long {
        val now = Calendar.getInstance()
        val elapsed = now.get(Calendar.SECOND) * 1000L + now.get(Calendar.MILLISECOND)
        return MINUTE_MS - elapsed
    }

    /**
     * Publishes the glyph's time, minutes only: "show seconds" is a bar-clock feature
     * and never reaches the glyph, which has no room for two more digits.
     */
    private fun publishNow() {
        val now = Calendar.getInstance().time
        val a = ModuleConfig.appearance()
        StatusState.sClockDate = formatDate(now, a.clockDateFormat)
        StatusState.sClockWeekday = formatWeekday(now, a.clockWeekdayFormat)
        StatusState.sClockLunar = formatLunar(now)
        if (timeFormat == null) return
        val format = timeFormat ?: return
        val time = format.format(now)
        StatusState.sClockText = time
        SystemUiHook.invalidateHosts()
    }

    /** The longest a tick may be late before the boundary is recomputed. */
    private const val MAX_LATENESS_MS = 60_000L
    private const val MINUTE_MS = 60_000L
}
