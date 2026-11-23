/*
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, a fork of HyperDuo, released under the GNU
 * General Public License v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The clock's own format string: what it prints, and what its switches do to it.
 *
 * The vocabulary is the calendar's - the letters every other clock on the phone
 * already accepts - plus the module's own readings, which are not calendar fields:
 *
 * | Token | 含义 | Meaning |
 * | --- | --- | --- |
 * | `yyyy` `yy` | 年 | year |
 * | `MM` `M` | 月 | month |
 * | `dd` `d` | 日 | day of month |
 * | `HH` `H` | 时（24 小时） | hour, 24-hour |
 * | `hh` `h` | 时（12 小时） | hour, 12-hour |
 * | `mm` `m` | 分 | minute |
 * | `ss` `s` | 秒 | second |
 * | `a` | 上午 / 下午 | am / pm |
 * | `E` | 星期（`E` 周x / `EE` 星期x / `EEE` Thu / `EEEE` Thursday） | weekday |
 * | `L` | 农历 | lunar date |
 * | `W` | 天气 | weather (condition and temperature) |
 *
 * Spelling decisions worth stating, because they are the ones that surprise:
 *
 * - **`W` is the weather and `L` the lunar date.** They are this module's own
 *   readings, so they are spelled in the clock's alphabet beside the calendar fields
 *   rather than given a second syntax, and they use letters the platform never prints
 *   for a clock. `E` stays the weekday, which is what it means everywhere else.
 * - **The `E` run length can pin the weekday wording.** A single `E` follows the
 *   weekday format setting, so patterns written before this rule keep their wording;
 *   `EE` spells 星期x, `EEE` Thu and `EEEE` Thursday explicitly. The row reads an
 *   explicit run back, and writing a format rewrites the run (short Chinese returns to
 *   the single `E`). A longer run reads as full English.
 * - **`YYYY` and `DD` mean year and day.** Strictly they are week-year and
 *   day-of-year; a user copying the pattern they know from every other app means
 *   "2026-11-23", and honouring the strict reading would print a day-of-year instead -
 *   wrong every time, silently. The aliases are translated, never passed through.
 * - **Ordinary text is text.** Punctuation, CJK and any letter outside the table print
 *   as typed, so `YY | MM | DD` reads `26 | 11 | 23`. A word that *contains* a token
 *   letter must be quoted to stay a word: `'at' HH:mm`, `'week' HH:mm`; single quotes
 *   are the calendar's own escape and are shown verbatim.
 *
 * **Two views of one value.** The clock's content switches (date, weekday, lunar,
 * weather, seconds) and this string describe the same line, so they are kept in step
 * in both directions: [has] answers what the string already carries, and [withPiece]
 * is what a switch writes back. That is why the editing below is token-aware instead
 * of a plain text replace - toggling a switch must leave every other token, every
 * literal and every line break exactly where the user put it.
 */
internal object ClockPattern {

    /**
     * One reading a switch can put into the pattern or take out of it.
     *
     * [token] is what the switch inserts, [letters] are the letters that mean "already
     * there" when the pattern is read back.
     */
    enum class Piece(val token: String, val letters: String) {
        DATE("yyyy-MM-dd", "yMd"),
        WEEKDAY("E", "E"),
        LUNAR("L", "L"),
        WEATHER("W", "W"),
        SECONDS("ss", "s"),
    }

    /**
     * Stands in for a reading inside the platform pattern.
     *
     * A control character, quoted as a literal, so the platform formatter passes it
     * through instead of interpreting it - the substitutions happen after formatting,
     * when the calendar work is done.
     */
    private const val MARK_WEATHER = '\u0001'
    private const val MARK_LUNAR = '\u0002'
    private const val MARK_WEEKDAY_ZH_SHORT = '\u0003'
    private const val MARK_WEEKDAY_ZH_FULL = '\u0004'
    private const val MARK_WEEKDAY_EN_SHORT = '\u0005'
    private const val MARK_WEEKDAY_EN_FULL = '\u0006'

    /**
     * Role markers around a reading in a styled line.
     *
     * `\uE010` + role + text + `\uE011`. The renderer uses the role to choose the
     * ancillary size (weather, weekday, lunar), so a pattern line can mix the clock's
     * size with its own caption sizes. Plain output never carries them.
     */
    internal const val ROLE_OPEN = '\uE010'
    internal const val ROLE_CLOSE = '\uE011'
    internal const val ROLE_WEATHER = 'W'
    internal const val ROLE_LUNAR = 'L'
    internal const val ROLE_WEEKDAY = 'E'

    /**
     * One span of a styled line; role `'\u0000'` is the line's base text.
     *
     * Both the status-bar view and the settings preview draw the same marked string,
     * so the split lives here rather than in a parser per renderer.
     */
    internal data class RoleRun(val text: String, val role: Char)

    /**
     * Splits a styled line into role runs; a plain line is one base run.
     *
     * Role markers only wrap weather, lunar and weekday readings, so the common
     * time/date-only line returns without allocating a list walk per marker.
     */
    internal fun roleRuns(line: String): List<RoleRun> {
        if (line.indexOf(ROLE_OPEN) < 0) return listOf(RoleRun(line, '\u0000'))
        val runs = ArrayList<RoleRun>(4)
        var plainStart = 0
        var i = 0
        while (i < line.length) {
            if (line[i] == ROLE_OPEN && i + 1 < line.length) {
                val role = line[i + 1]
                val close = line.indexOf(ROLE_CLOSE, i + 2)
                if (close >= 0) {
                    if (plainStart < i) {
                        runs.add(RoleRun(line.substring(plainStart, i), '\u0000'))
                    }
                    runs.add(RoleRun(line.substring(i + 2, close), role))
                    i = close + 1
                    plainStart = i
                    continue
                }
            }
            i++
        }
        if (plainStart < line.length) {
            runs.add(RoleRun(line.substring(plainStart), '\u0000'))
        }
        if (runs.isEmpty()) runs.add(RoleRun("", '\u0000'))
        return runs
    }

    /**
     * The size of one run as a share of the clock's time size.
     *
     * The first line's base text is the time size; every later line is a caption, so
     * an unmarked date/lunar run follows the date scale there. Marked readings always
     * use their own scale, on either line.
     */
    internal fun roleScale(
        role: Char,
        lineIndex: Int,
        dateScale: Float,
        weekdayScale: Float,
        weatherScale: Float,
    ): Float = when (role) {
        ROLE_WEATHER -> weatherScale
        ROLE_WEEKDAY -> weekdayScale
        ROLE_LUNAR -> dateScale
        else -> if (lineIndex == 0) 1f else dateScale
    }

    /** The two characters a keyboard without an Enter key types for a line break. */
    private const val LINE_ESCAPE = "\\n"

    /** The calendar letters the clock actually reads; every other ASCII letter is text. */
    private const val CLOCK_LETTERS = "yMdHhmsaE"

    /** What a line is left with when a switch empties it. */
    private const val TIME_ONLY = "HH:mm"

    /** What a date is separated by when it is stripped back out of a line. */
    private const val DATE_SEPARATORS = "-/.,·"

    /** The unit characters a date may carry; they go with it when it is removed. */
    private const val DATE_UNITS = "年月日号"

    /**
     * The translated pattern and the formatter built from it, kept between calls.
     *
     * A `SimpleDateFormat` compiles its pattern on construction, and the clock asks for
     * a line on every measure pass of the native view as well as on every tick. Building
     * one per call would put a pattern compile and a locale lookup into the status bar's
     * layout path; this keeps it to one per change of the pattern, and none at all while
     * the line is being re-measured.
     */
    private var cachedSource: String? = null
    private var cachedPlatform: String? = null
    private var cachedLocale: Locale? = null
    private var cachedFormat: SimpleDateFormat? = null

    /** A pattern the platform rejected, remembered so it is not re-parsed every call. */
    private var cachedBroken = false

    /** The pattern in force: a blank field reads as the shipped example. */
    fun effective(pattern: String): String =
        pattern.trim().ifEmpty { Prefs.DEF_CLOCK_PATTERN }

    /**
     * Formats [now] through [pattern].
     *
     * @param weekday the weekday text for the single-`E` run, which follows the
     *   weekday format setting; also the fallback for the longer runs when
     *   [weekdayAt] is null.
     * @param weekdayAt the weekday text for run lengths `2` (full Chinese), `3`
     *   (short English) and `4` (full English). The single-`E` run keeps [weekday]
     *   so existing patterns do not change wording when this token semantics arrived.
     */
    @Synchronized
    fun format(
        now: Date,
        pattern: String,
        weekday: String,
        lunar: String,
        weather: String,
        locale: Locale = Locale.getDefault(),
        weekdayAt: ((Int) -> String)? = null,
        styled: Boolean = false,
    ): String {
        // One place decides what a line break is, so the formatter, the view and the
        // row all agree: a real newline, or the two characters a one-line keyboard can
        // type instead.
        val laidOut = effective(pattern).replace(LINE_ESCAPE, "\n")
        val formatter = formatterFor(laidOut, locale)
            // A pattern the platform cannot read is shown as typed rather than blanked:
            // the row is a text field, and a blank clock reads as a bug.
            ?: return laidOut
        val text = formatter.format(now)
        var out = substitute(
            text, MARK_WEATHER, weather, if (styled) ROLE_WEATHER else null,
        )
        out = substitute(
            out, MARK_LUNAR, lunar, if (styled) ROLE_LUNAR else null,
        )
        out = substitute(out, MARK_WEEKDAY_ZH_SHORT, weekday, if (styled) ROLE_WEEKDAY else null)
        out = substitute(
            out, MARK_WEEKDAY_ZH_FULL, weekdayAt?.invoke(2) ?: weekday,
            if (styled) ROLE_WEEKDAY else null,
        )
        out = substitute(
            out, MARK_WEEKDAY_EN_SHORT, weekdayAt?.invoke(3) ?: weekday,
            if (styled) ROLE_WEEKDAY else null,
        )
        out = substitute(
            out, MARK_WEEKDAY_EN_FULL, weekdayAt?.invoke(4) ?: weekday,
            if (styled) ROLE_WEEKDAY else null,
        )
        return tidy(out)
    }

    /** Whether [pattern] already carries [piece]. */
    fun has(pattern: String, piece: Piece): Boolean {
        var found = false
        forEachToken(effective(pattern)) { letter, _, _ ->
            if (piece.letters.indexOf(letter) >= 0) found = true
        }
        return found
    }

    /**
     * [pattern] with [piece] added or removed, everything else left as it was.
     *
     * The one entry point for the switches: adding appends - or, for the date, leads -
     * and removing takes the token out together with the separator that only existed
     * to hold it, so a switch can be flipped on and off without leaving "2026-11-23
     * - " behind.
     */
    fun withPiece(pattern: String, piece: Piece, wanted: Boolean): String {
        val source = effective(pattern)
        if (has(source, piece) == wanted) return source
        val edited = if (wanted) insertPiece(source, piece) else stripPiece(source, piece)
        // A clock with nothing on it is not a state worth storing: a blank field reads
        // as the shipped example, so the token just removed would come straight back.
        return trimEmptyLines(tidy(edited)).ifEmpty { TIME_ONLY }
    }

    /**
     * The `E` run a weekday format stands for.
     *
     * The run is the pattern's own spelling of the wording, exactly as the date
     * expression is its spelling of the date shape: `E` short Chinese, `EE` full
     * Chinese, `EEE` short English, `EEEE` full English. Repeating the letter is what
     * lets the row read the choice back out of the string.
     */
    fun weekdayTokenFor(formatType: Int): String = when (formatType) {
        Prefs.CLOCK_WEEKDAY_ZH_FULL -> "EE"
        Prefs.CLOCK_WEEKDAY_EN_SHORT -> "EEE"
        Prefs.CLOCK_WEEKDAY_EN_FULL -> "EEEE"
        else -> "E"
    }

    /** The weekday format a run length stands for; longer than four reads as full English. */
    fun weekdayFormatForRun(run: Int): Int = when {
        run >= 4 -> Prefs.CLOCK_WEEKDAY_EN_FULL
        run == 3 -> Prefs.CLOCK_WEEKDAY_EN_SHORT
        run == 2 -> Prefs.CLOCK_WEEKDAY_ZH_FULL
        else -> Prefs.CLOCK_WEEKDAY_ZH_SHORT
    }

    /** The substitution marker for a weekday run of [run] letters. */
    private fun weekdayMarkFor(run: Int): Char = when (weekdayFormatForRun(run)) {
        Prefs.CLOCK_WEEKDAY_ZH_FULL -> MARK_WEEKDAY_ZH_FULL
        Prefs.CLOCK_WEEKDAY_EN_SHORT -> MARK_WEEKDAY_EN_SHORT
        Prefs.CLOCK_WEEKDAY_EN_FULL -> MARK_WEEKDAY_EN_FULL
        else -> MARK_WEEKDAY_ZH_SHORT
    }

    /**
     * The weekday format [pattern] carries explicitly, or `null`.
     *
     * A single `E` is the legacy "follow the weekday setting" form, so it returns null
     * and the row shows the stored setting; two to four letters are the explicit
     * formats. The longest run decides a hand-written mixed pattern, which the editor
     * never produces.
     */
    fun weekdayFormatOf(pattern: String): Int? {
        var longest = 0
        forEachToken(effective(pattern)) { letter, start, end ->
            if (letter == 'E' && end - start > longest) longest = end - start
        }
        return if (longest >= 2) weekdayFormatForRun(longest) else null
    }

    /**
     * [pattern] with every weekday run rewritten to [formatType]'s length.
     *
     * Quoted literals are left alone: `'E'` is the letter, not the reading. Other
     * tokens and text keep their place.
     */
    fun withWeekdayFormat(pattern: String, formatType: Int): String {
        val source = effective(pattern)
        val token = weekdayTokenFor(formatType)
        val out = StringBuilder(source.length + 4)
        var edited = false
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c == '\'') {
                val start = i
                i = quoteEnd(source, i)
                out.append(source, start, i)
                continue
            }
            if (c == 'E') {
                var end = i
                while (end < source.length && source[end] == 'E') end++
                out.append(token)
                edited = true
                i = end
                continue
            }
            out.append(c)
            i++
        }
        return if (edited) out.toString() else source
    }

    /**
     * The pattern that prints what the content switches currently put on the clock.
     *
     * Used when the pattern is switched on and the user has never authored one: the
     * switches are what the clock was showing the moment before, so the pattern has to
     * carry them rather than replace them with the shipped example. The order is the
     * same one the quick presets use - time (and weather) first, date/weekday/lunar
     * under it.
     */
    fun fromSwitches(
        date: Boolean,
        weekday: Boolean,
        lunar: Boolean,
        weather: Boolean,
        seconds: Boolean,
        dateFormatType: Int,
        weekdayFormatType: Int,
    ): String {
        val time = if (seconds) "HH:mm:ss" else "HH:mm"
        val first = if (weather) "$time W" else time
        val second = buildList {
            if (date) add(dateExpressionFor(dateFormatType))
            if (lunar) add("L")
            if (weekday) add(weekdayTokenFor(weekdayFormatType))
        }.joinToString(" ")
        return if (second.isEmpty()) first else "$first\n$second"
    }

    /**
     * The date expression a preset stands for, in the clock's own vocabulary.
     *
     * The four date formats the module already offers, spelled as pattern tokens rather
     * than as `SimpleDateFormat` instances: the pattern is what the clock reads, so a
     * preset has to become part of the string instead of a second setting beside it.
     */
    fun dateExpressionFor(formatType: Int): String = when (formatType) {
        Prefs.CLOCK_DATE_SLASH_YMD -> "yyyy/MM/dd"
        Prefs.CLOCK_DATE_ZH_MD -> "M月d日"
        Prefs.CLOCK_DATE_ZH_YMD -> "yyyy年M月d日"
        else -> "MM/dd"
    }

    /**
     * The preset index whose expression is exactly what [pattern] carries, or `null`.
     *
     * The reverse of [dateExpressionFor], for the row that has to show the pattern's
     * own choice after the string was edited. A spelling no preset owns returns `null`
     * rather than the nearest one: showing "月/日" for "M月d日" would misreport the clock.
     */
    fun dateFormatOf(pattern: String): Int? {
        val source = effective(pattern)
        val range = dateExpressionRange(source) ?: return null
        return when (source.substring(range)) {
            "MM/dd" -> Prefs.CLOCK_DATE_SLASH_MD
            "yyyy/MM/dd" -> Prefs.CLOCK_DATE_SLASH_YMD
            "M月d日" -> Prefs.CLOCK_DATE_ZH_MD
            "yyyy年M月d日" -> Prefs.CLOCK_DATE_ZH_YMD
            else -> null
        }
    }

    /**
     * [pattern] with its date expression rewritten to [formatType]'s spelling.
     *
     * The date format row and the pattern are two views of one line, so choosing a
     * format while the pattern is in force has to change what the pattern prints. The
     * whole expression is replaced - its own separators and unit characters included -
     * while every other token and literal keeps its place.
     *
     * A pattern without a date is returned unchanged: there is no expression to rewrite,
     * and adding one would be the date switch's job, not this row's.
     */
    fun withDateFormat(pattern: String, formatType: Int): String {
        val source = effective(pattern)
        val range = dateExpressionRange(source) ?: return source
        val edited = source.replaceRange(range, dateExpressionFor(formatType))
        return tidy(edited)
    }

    /**
     * The span of the date expression in [source], or `null` when it carries none.
     *
     * Starts at the first unquoted `y`/`M`/`d` and runs while the characters still
     * belong to that expression: date letters, the separators and unit characters a
     * date may carry, and the spaces between them. It stops at the first other token
     * (`E`, `W`, `L`, `HH`) or literal, so `HH:mm yyyy-MM-dd E` keeps its weekday.
     */
    private fun dateExpressionRange(source: String): IntRange? {
        var start = -1
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c == '\'') {
                i = quoteEnd(source, i)
                continue
            }
            if (c == 'y' || c == 'M' || c == 'd') {
                start = i
                break
            }
            i++
        }
        if (start < 0) return null
        var end = start
        while (end < source.length) {
            val c = source[end]
            if (c == 'y' || c == 'M' || c == 'd' || c in DATE_UNITS) {
                end++
                continue
            }
            if (c in DATE_SEPARATORS || c == ' ') {
                var next = end
                while (next < source.length &&
                    (source[next] == ' ' || source[next] in DATE_SEPARATORS)
                ) {
                    next++
                }
                if (next < source.length &&
                    (source[next] == 'y' || source[next] == 'M' ||
                        source[next] == 'd' || source[next] in DATE_UNITS)
                ) {
                    end = next
                    continue
                }
            }
            break
        }
        return start until end
    }

    /**
     * The formatter for [source] in [locale], reusing the last one when neither moved.
     *
     * Returns `null` for a pattern the platform rejects; the failure is remembered until
     * the pattern changes, because re-parsing a broken pattern on every tick would throw -
     * and build the exception - for as long as it stays on screen.
     */
    private fun formatterFor(source: String, locale: Locale): SimpleDateFormat? {
        if (source != cachedSource) {
            cachedSource = source
            cachedPlatform = toPlatformPattern(source)
            cachedFormat = null
            cachedBroken = false
        }
        if (cachedBroken) return null
        val existing = cachedFormat
        if (existing != null && cachedLocale == locale) return existing
        val created = try {
            SimpleDateFormat(cachedPlatform ?: toPlatformPattern(source), locale)
        } catch (_: Throwable) {
            cachedBroken = true
            null
        }
        cachedLocale = locale
        cachedFormat = created
        return created
    }

    private fun insertPiece(source: String, piece: Piece): String = when (piece) {
        // A date leads the line, the way it does on the clock this module replaces.
        Piece.DATE -> prependPiece(source, piece.token)
        Piece.SECONDS -> insertSeconds(source)
        // The rest are readings that trail the line they are read with.
        else -> appendPiece(source, piece.token)
    }

    private fun prependPiece(source: String, token: String): String {
        val breakAt = source.indexOf('\n')
        val first = if (breakAt < 0) source else source.substring(0, breakAt)
        val rest = if (breakAt < 0) "" else source.substring(breakAt)
        val head = if (first.isBlank()) token else token + " " + first.trimStart()
        return head + rest
    }

    private fun appendPiece(source: String, token: String): String {
        val base = source.trimEnd()
        return if (base.isEmpty()) token else base + " " + token
    }

    /** Seconds join the time they belong to: `HH:mm` becomes `HH:mm:ss`. */
    private fun insertSeconds(source: String): String {
        val breakAt = source.indexOf('\n')
        val firstEnd = if (breakAt < 0) source.length else breakAt
        var at = -1
        forEachToken(source) { letter, _, end ->
            if (at < 0 && letter == 'm' && end <= firstEnd) at = end
        }
        if (at < 0) return prependPiece(source, "HH:mm:ss")
        return source.substring(0, at) + ":ss" + source.substring(at)
    }

    private fun stripPiece(source: String, piece: Piece): String {
        val eatBefore: (Char) -> Boolean = when (piece) {
            Piece.SECONDS -> { c -> c == ':' }
            Piece.DATE -> { c -> c == ' ' || c in DATE_SEPARATORS }
            else -> { c -> c == ' ' }
        }
        // Only the date has separators of its own to take with it. Every other piece
        // takes the space in *front* of it and nothing behind: eating both would weld
        // its neighbours together ("HH:mm E yyyy" would lose a space it still needs).
        val eatAfter: (Char) -> Boolean = when (piece) {
            Piece.DATE -> { c -> c in DATE_SEPARATORS || c in DATE_UNITS }
            else -> { _ -> false }
        }
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c == '\'') {
                // A quoted literal is text, never a token: copy it whole.
                val start = i
                i = quoteEnd(source, i)
                out.append(source, start, i)
                continue
            }
            if (c.isLetter() && piece.letters.indexOf(c) >= 0) {
                var end = i
                while (end < source.length && source[end] == c) end++
                // The separator in front of the field existed for the field.
                if (out.isNotEmpty() && eatBefore(out[out.length - 1])) out.setLength(out.length - 1)
                while (end < source.length && eatAfter(source[end])) end++
                i = end
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /**
     * Translates the clock's alphabet into the platform one.
     *
     * Quoted literals are copied verbatim - a user who wants the letter `W` rather
     * than the weather writes `'W'`, exactly as everywhere else - so only letters
     * outside quotes are rewritten. A quote left open is closed here rather than
     * thrown: the formatter rejects an unterminated literal, and the row is typed into
     * character by character, so half a quote is a state a user passes through.
     *
     * A letter the clock does not use is quoted, not passed through: the platform
     * treats every ASCII letter as reserved, so an unquoted `t` in ordinary text used
     * to make the formatter reject the whole pattern and print it raw. Fixed text is
     * therefore allowed without escaping - only a word that collides with a token
     * (`at`, `week`) needs single quotes.
     */
    private fun toPlatformPattern(source: String): String {
        val out = StringBuilder(source.length + 8)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                c == '\'' -> {
                    val start = i
                    val end = quoteEnd(source, i)
                    // A literal the user has not finished typing is closed here; the
                    // platform rejects an unterminated one, and every keystroke of the
                    // row passes through this state.
                    if (!isQuoteClosed(source, start, end)) {
                        out.append(source, start, end).append('\'')
                    } else {
                        out.append(source, start, end)
                    }
                    i = end
                }
                c.isLetter() -> {
                    var end = i
                    while (end < source.length && source[end] == c) end++
                    val run = end - i
                    when (c) {
                        'W' -> out.append('\'').append(MARK_WEATHER).append('\'')
                        'L' -> out.append('\'').append(MARK_LUNAR).append('\'')
                        'E' -> out.append('\'').append(weekdayMarkFor(run)).append('\'')
                        // The two aliases every user types; see the class note.
                        'Y' -> out.append("y".repeat(run))
                        'D' -> out.append("d".repeat(run))
                        in CLOCK_LETTERS -> out.append(c.toString().repeat(run))
                        // Ordinary text, not a field: quote the whole word so the
                        // platform prints it instead of rejecting the pattern. Adjacent
                        // one-letter quotes would escape each other's quotes, which is
                        // how "foo" used to come out as f'o'o.
                        else -> {
                            var literal = end
                            while (literal < source.length && isLiteralLetter(source[literal])) {
                                literal++
                            }
                            out.append('\'').append(source, i, literal).append('\'')
                            i = literal
                            continue
                        }
                    }
                    i = end
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /**
     * The index just past the quoted literal that starts at [start].
     *
     * A doubled quote is an escaped one and stays part of the same literal, which is
     * the platform's own rule; the literal is left exactly as written so the platform
     * reads it the same way this file does.
     */
    private fun quoteEnd(source: String, start: Int): Int {
        var i = start + 1
        while (i < source.length) {
            if (source[i] == '\'') {
                if (i + 1 < source.length && source[i + 1] == '\'') {
                    i += 2
                    continue
                }
                return i + 1
            }
            i++
        }
        // Unterminated: the caller closes it rather than handing the platform a literal
        // it rejects.
        return source.length
    }

    /** Whether the literal that starts at [start] and ends at [end] was closed. */
    private fun isQuoteClosed(source: String, start: Int, end: Int): Boolean =
        end > start + 1 && source[end - 1] == '\''

    /**
     * A letter that is text rather than a field.
     *
     * The aliases are excluded as well as the clock's own letters: `Y` and `D` still
     * mean year and day even inside a word, and `W`/`L` are the module's readings.
     */
    private fun isLiteralLetter(c: Char): Boolean =
        c.isLetter() && c !in CLOCK_LETTERS && c != 'W' && c != 'L' && c != 'Y' && c != 'D'

    /** Calls [action] for every letter run that is a token, skipping quoted literals. */
    private inline fun forEachToken(source: String, action: (letter: Char, start: Int, end: Int) -> Unit) {
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c == '\'') {
                i = quoteEnd(source, i)
                continue
            }
            if (c.isLetter()) {
                var end = i
                while (end < source.length && source[end] == c) end++
                action(c, i, end)
                i = end
                continue
            }
            i++
        }
    }

    private fun substitute(text: String, mark: Char, reading: String, role: Char? = null): String {
        if (reading.isEmpty()) return dropMark(text, mark)
        val value = if (role == null) reading else "$ROLE_OPEN$role$reading$ROLE_CLOSE"
        return text.replace(mark.toString(), value)
    }

    /**
     * Removes a token whose reading is empty, together with the space that set it
     * apart from its neighbours.
     *
     * Without this a clock with no weather data would keep the gap where the token
     * was, and the line would drift left of centre for a reason nothing on screen
     * explains.
     */
    private fun dropMark(text: String, mark: Char): String {
        var out = text
        while (true) {
            val at = out.indexOf(mark)
            if (at < 0) return out
            val start = if (at > 0 && out[at - 1] == ' ') at - 1 else at
            val end = if (at + 1 < out.length && out[at + 1] == ' ') at + 2 else at + 1
            out = out.removeRange(start, end)
        }
    }

    /**
     * One space between words, none at either end; a dropped token leaves both behind.
     *
     * Per line, not over the whole text: a line's trailing space is nothing, but a line
     * break is not a space, and collapsing across one would join the lines.
     */
    private fun tidy(text: String): String {
        if (text.isEmpty()) return text
        if (text.indexOf('\n') < 0) return tidyLine(text)
        val out = StringBuilder(text.length)
        var first = true
        for (line in text.split('\n')) {
            if (!first) out.append('\n')
            first = false
            out.append(tidyLine(line))
        }
        return out.toString()
    }

    /**
     * Drops empty lines from either end.
     *
     * A switch that empties the line it owned has to leave the clock with one line
     * less, not with a blank one: the blank would be stored, shown in the field and
     * counted as a line by the editor, for content that no longer exists.
     */
    private fun trimEmptyLines(text: String): String {
        if (text.indexOf('\n') < 0) return text
        val parts = text.split('\n').toMutableList()
        while (parts.isNotEmpty() && parts.first().isEmpty()) parts.removeAt(0)
        while (parts.isNotEmpty() && parts.last().isEmpty()) parts.removeAt(parts.lastIndex)
        return parts.joinToString("\n")
    }

    /** [tidy] for one line. */
    private fun tidyLine(text: String): String {
        if (text.isEmpty()) return text
        val out = StringBuilder(text.length)
        var pendingSpace = false
        for (c in text) {
            if (c == ' ' || c == '\t') {
                pendingSpace = true
                continue
            }
            if (pendingSpace && out.isNotEmpty()) out.append(' ')
            pendingSpace = false
            out.append(c)
        }
        return out.toString()
    }
}
