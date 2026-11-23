/*
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, a fork of HyperDuo, released under the GNU
 * General Public License v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo

import io.github.odomu.honorduo.model.ClockPattern
import io.github.odomu.honorduo.model.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The clock's format string: what it prints, and what the switches do to it.
 *
 * Both halves matter. The printing is where a user's spelling can be silently wrong -
 * `YYYY-MM-DD` is week-year and day-of-year to Java - and the editing is where a switch
 * can silently eat the rest of a line, so each has its own cases below.
 */
class ClockPatternTest {

    private val at: Date = Calendar.getInstance().apply {
        set(2026, Calendar.NOVEMBER, 23, 14, 30, 5)
        set(Calendar.MILLISECOND, 0)
    }.time

    private fun format(
        pattern: String,
        weekday: String = "",
        lunar: String = "",
        weather: String = "",
    ): String = ClockPattern.format(at, pattern, weekday, lunar, weather, Locale.SIMPLIFIED_CHINESE)

    @Test
    fun theRowsOwnExampleReadsAsADate() {
        assertEquals("2026-11-23", format("YYYY-MM-DD"))
    }

    @Test
    fun theCalendarLettersAreThePlatforms() {
        assertEquals("2026/11/23 14:30", format("yyyy/MM/dd HH:mm"))
        assertEquals("14:30:05", format("HH:mm:ss"))
        assertEquals("2026年11月23日", format("yyyy年M月d日"))
    }

    @Test
    fun theModulesOwnTokensAreReadingsNotCalendarFields() {
        assertEquals("☀ 26°C 十月初三 周一", format("W L E", "周一", "十月初三", "☀ 26°C"))
    }

    @Test
    fun anEmptyReadingTakesItsTokenAndTheGapWithIt() {
        assertEquals("14:30", format("HH:mm W"))
    }

    @Test
    fun quotesPrintTheLetterInsteadOfTheReading() {
        assertEquals("W 14:30", format("'W' HH:mm"))
    }

    @Test
    fun aBlankFieldFallsBackToTheShippedExample() {
        assertEquals("14:30\n2026-11-23", format("   "))
    }

    @Test
    fun halfATypedQuoteDoesNotThrow() {
        // The row is typed into character by character, so an open quote is a state the
        // clock passes through; the formatter closes it rather than rejecting the line.
        assertEquals("abc", format("'abc"))
    }

    @Test
    fun aLineBreakStartsASecondLine() {
        assertEquals("14:30\n23-11", format("HH:mm\ndd-MM"))
    }

    @Test
    fun theTypedEscapeIsTheSameLineBreak() {
        // A keyboard without an Enter key still has to be able to ask for the second
        // line, so the two-character form means exactly what the real break means.
        assertEquals(format("HH:mm\ndd-MM"), format("HH:mm\\ndd-MM"))
    }

    @Test
    fun separatorsAndAliasesPrintAsTyped() {
        // `|` is not a pattern letter, so it is literal text; `YY`/`DD` are the
        // week-year/day-of-year aliases translated to the fields the user meant.
        assertEquals("26 | 11 | 23", format("YY | MM | DD"))
    }

    @Test
    fun aLetterTheClockDoesNotUseIsTextNotABrokenPattern() {
        // The platform reserves every ASCII letter; quoting the ones the clock does
        // not read is what keeps ordinary text from rejecting the whole pattern.
        assertEquals("foo 14:30", format("foo HH:mm"))
        assertEquals("2026 年 11 月", format("yyyy 年 MM 月"))
    }

    @Test
    fun aSwitchReadsTheTokensThatAreReallyThere() {
        val shipped = Prefs.DEF_CLOCK_PATTERN
        assertTrue(ClockPattern.has(shipped, ClockPattern.Piece.DATE))
        assertFalse(ClockPattern.has(shipped, ClockPattern.Piece.WEATHER))
        assertFalse(ClockPattern.has(shipped, ClockPattern.Piece.SECONDS))
        assertTrue(ClockPattern.has("HH:mm:ss", ClockPattern.Piece.SECONDS))
        assertTrue(ClockPattern.has("MM月dd日 E", ClockPattern.Piece.WEEKDAY))
        assertTrue(ClockPattern.has("L", ClockPattern.Piece.LUNAR))
    }

    @Test
    fun aQuotedLetterIsTextNotAReading() {
        assertFalse(ClockPattern.has("HH:mm 'W'", ClockPattern.Piece.WEATHER))
    }

    @Test
    fun switchingTheDateOffTakesItsWholeExpressionWithIt() {
        assertEquals("HH:mm", ClockPattern.withPiece("HH:mm\nyyyy-MM-dd", ClockPattern.Piece.DATE, false))
        assertEquals("HH:mm", ClockPattern.withPiece("HH:mm yyyy年M月d日", ClockPattern.Piece.DATE, false))
    }

    @Test
    fun aSwitchThatEmptiesTheLineLeavesTheTime() {
        // Blank would read back as the shipped example, which puts the token the user
        // just removed right back on the clock.
        assertEquals("HH:mm", ClockPattern.withPiece("yyyy-MM-dd", ClockPattern.Piece.DATE, false))
    }

    @Test
    fun switchingTheDateBackOnLeadsTheLine() {
        assertEquals("yyyy-MM-dd HH:mm", ClockPattern.withPiece("HH:mm", ClockPattern.Piece.DATE, true))
    }

    @Test
    fun theOtherReadingsTrailTheLineTheyBelongTo() {
        assertEquals("HH:mm E", ClockPattern.withPiece("HH:mm", ClockPattern.Piece.WEEKDAY, true))
        assertEquals("HH:mm W", ClockPattern.withPiece("HH:mm", ClockPattern.Piece.WEATHER, true))
        assertEquals("HH:mm", ClockPattern.withPiece("HH:mm W", ClockPattern.Piece.WEATHER, false))
    }

    @Test
    fun aReadingRemovedFromTheMiddleDoesNotWeldItsNeighbours() {
        assertEquals("HH:mm yyyy", ClockPattern.withPiece("HH:mm E yyyy", ClockPattern.Piece.WEEKDAY, false))
        assertEquals("14:30 2026-11-23", ClockPattern.withPiece("14:30 2026-11-23 E", ClockPattern.Piece.WEEKDAY, false))
    }

    @Test
    fun secondsJoinTheTimeInsteadOfTrailingIt() {
        assertEquals("HH:mm:ss", ClockPattern.withPiece("HH:mm", ClockPattern.Piece.SECONDS, true))
        assertEquals("HH:mm", ClockPattern.withPiece("HH:mm:ss", ClockPattern.Piece.SECONDS, false))
    }

    @Test
    fun editingLeavesEveryOtherTokenAndLiteralWhereItWas() {
        val kept = "'W' HH:mm\nMM月dd日 E"
        val off = ClockPattern.withPiece(kept, ClockPattern.Piece.WEEKDAY, false)
        assertEquals("'W' HH:mm\nMM月dd日", off)
        assertFalse(ClockPattern.has(off, ClockPattern.Piece.WEATHER))
        assertEquals(kept, ClockPattern.withPiece(off, ClockPattern.Piece.WEEKDAY, true))
    }

    @Test
    fun aDateFormatPresetRewritesOnlyTheDateExpression() {
        assertEquals(
            "HH:mm E\nyyyy/MM/dd",
            ClockPattern.withDateFormat("HH:mm E\nyyyy-MM-dd", Prefs.CLOCK_DATE_SLASH_YMD),
        )
        assertEquals(
            "HH:mm\nM月d日 E",
            ClockPattern.withDateFormat("HH:mm\nMM/dd E", Prefs.CLOCK_DATE_ZH_MD),
        )
        assertEquals(
            "yyyy年M月d日 HH:mm",
            ClockPattern.withDateFormat("yyyy-MM-dd HH:mm", Prefs.CLOCK_DATE_ZH_YMD),
        )
    }

    @Test
    fun aDateFormatPresetLeavesOtherReadingsAndLiteralsAlone() {
        val kept = "'W' HH:mm\nMM/dd W L"
        assertEquals(
            "'W' HH:mm\nM月d日 W L",
            ClockPattern.withDateFormat(kept, Prefs.CLOCK_DATE_ZH_MD),
        )
    }

    @Test
    fun aPatternWithoutADateIsNotGivenOne() {
        assertEquals("HH:mm E", ClockPattern.withDateFormat("HH:mm E", Prefs.CLOCK_DATE_SLASH_YMD))
    }

    @Test
    fun theDateFormatRowReadsThePatternsOwnSpellingBack() {
        assertEquals(
            Prefs.CLOCK_DATE_ZH_YMD,
            ClockPattern.dateFormatOf("HH:mm\nyyyy年M月d日 E"),
        )
        assertEquals(
            Prefs.CLOCK_DATE_SLASH_YMD,
            ClockPattern.dateFormatOf("HH:mm yyyy/MM/dd"),
        )
        assertNull("no preset owns a custom spelling", ClockPattern.dateFormatOf("HH:mm dd.MM.yyyy"))
        assertNull("a pattern without a date has no date format", ClockPattern.dateFormatOf("HH:mm E"))
    }

    @Test
    fun enablingThePatternSpellsTheSwitchesThatWereShowing() {
        assertEquals(
            "HH:mm\nMM/dd",
            ClockPattern.fromSwitches(
                date = true, weekday = false, lunar = false,
                weather = false, seconds = false,
                dateFormatType = Prefs.CLOCK_DATE_SLASH_MD,
                weekdayFormatType = Prefs.CLOCK_WEEKDAY_ZH_SHORT,
            ),
        )
        val full = ClockPattern.fromSwitches(
            date = true, weekday = true, lunar = true,
            weather = true, seconds = true,
            dateFormatType = Prefs.CLOCK_DATE_ZH_YMD,
            weekdayFormatType = Prefs.CLOCK_WEEKDAY_EN_FULL,
        )
        assertEquals("HH:mm:ss W\nyyyy年M月d日 L EEEE", full)
        assertEquals(Prefs.CLOCK_WEEKDAY_EN_FULL, ClockPattern.weekdayFormatOf(full))
        assertTrue(ClockPattern.has(full, ClockPattern.Piece.DATE))
        assertTrue(ClockPattern.has(full, ClockPattern.Piece.WEEKDAY))
        assertTrue(ClockPattern.has(full, ClockPattern.Piece.LUNAR))
        assertTrue(ClockPattern.has(full, ClockPattern.Piece.WEATHER))
        assertTrue(ClockPattern.has(full, ClockPattern.Piece.SECONDS))
    }

    @Test
    fun aClockWithNothingButTimeSeedsOneLine() {
        assertEquals(
            "HH:mm",
            ClockPattern.fromSwitches(
                date = false, weekday = false, lunar = false,
                weather = false, seconds = false,
                dateFormatType = Prefs.CLOCK_DATE_SLASH_MD,
                weekdayFormatType = Prefs.CLOCK_WEEKDAY_ZH_SHORT,
            ),
        )
        assertEquals(
            "HH:mm\nL E",
            ClockPattern.fromSwitches(
                date = false, weekday = true, lunar = true,
                weather = false, seconds = false,
                dateFormatType = Prefs.CLOCK_DATE_SLASH_MD,
                weekdayFormatType = Prefs.CLOCK_WEEKDAY_ZH_SHORT,
            ),
        )
    }

    @Test
    fun theWeekdayRunEncodesItsFormat() {
        assertNull("a single E follows the weekday setting", ClockPattern.weekdayFormatOf("HH:mm\nE"))
        assertEquals(Prefs.CLOCK_WEEKDAY_ZH_FULL, ClockPattern.weekdayFormatOf("HH:mm\nEE"))
        assertEquals(Prefs.CLOCK_WEEKDAY_EN_SHORT, ClockPattern.weekdayFormatOf("HH:mm\nEEE"))
        assertEquals(Prefs.CLOCK_WEEKDAY_EN_FULL, ClockPattern.weekdayFormatOf("HH:mm\nEEEE"))
        assertEquals(
            "HH:mm\nEE",
            ClockPattern.withWeekdayFormat("HH:mm\nE", Prefs.CLOCK_WEEKDAY_ZH_FULL),
        )
        assertEquals(
            "HH:mm\nEEE EEE",
            ClockPattern.withWeekdayFormat(
                "HH:mm\nE E",
                Prefs.CLOCK_WEEKDAY_EN_SHORT,
            ),
        )
        assertNull("a quoted E is text", ClockPattern.weekdayFormatOf("HH:mm 'E'"))
    }

    @Test
    fun styledOutputSplitsIntoRoleRuns() {
        val rendered = ClockPattern.format(
            at, "HH:mm W E L", "周一", "十月初三", "晴 26°C",
            Locale.SIMPLIFIED_CHINESE, styled = true,
        )
        val runs = ClockPattern.roleRuns(rendered)
        assertEquals(
            listOf(ClockPattern.ROLE_WEATHER, ClockPattern.ROLE_WEEKDAY, ClockPattern.ROLE_LUNAR),
            runs.mapNotNull { run -> run.role.takeIf { it != '\u0000' } },
        )
        assertEquals("14:30 ", runs.first().text)
        assertEquals("晴 26°C", runs.first { it.role == ClockPattern.ROLE_WEATHER }.text)
        assertEquals("周一", runs.first { it.role == ClockPattern.ROLE_WEEKDAY }.text)
        assertEquals("十月初三", runs.first { it.role == ClockPattern.ROLE_LUNAR }.text)
    }
}
