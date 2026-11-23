package io.github.odomu.honorduo.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import io.github.odomu.honorduo.hook.statusbar.BarClockManager
import io.github.odomu.honorduo.hook.statusbar.ClockTicker
import io.github.odomu.honorduo.model.ClockPattern
import io.github.odomu.honorduo.model.Prefs
import io.github.odomu.honorduo.ui.render.GlyphInk
import io.github.odomu.honorduo.ui.render.WeatherIconDrawer
import io.github.odomu.honorduo.ui.render.geometry.RectGeometry
import kotlin.math.ceil
import kotlin.math.max

internal class BarClockView(context: Context) : View(context) {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        /** Scratch object reused for every fontMetrics query; avoids per-call allocation. */
        private val fontMetrics = android.graphics.Paint.FontMetrics()

        /** Scratch for tight text bounds; drawing runs on the main thread only. */
        private val bounds = Rect()

        /** Cached result of [weatherLabel]; invalidated whenever weather fields change. */
        private var cachedWeatherLabel: String? = null

        /**
         * The condition parsed once: the vector icon and the symbol both need it, and
         * both are asked for on every frame the bar redraws.
         */
        private var cachedWeatherType: WeatherIconDrawer.WeatherType? = null
        private var cachedWeatherGlyph: String? = null

        /** The symbol's advance at the size it was last measured with. */
        private var glyphAdvance = 0f
        private var glyphAdvanceFor = 0f

        /** The whole clock text as given, line breaks included; [time] is its first line. */
        private var rawTime = ""

        /**
         * Whether the text came from a pattern rather than the built-in rows.
         *
         * A one-line pattern has the same data as a clock with only the time on, but it
         * is still the pattern's layout: its first line takes the top offset and the
         * clock's size. Without this flag the single-line case fell into the two-row
         * layout, where the "top offset" slider could move nothing at all.
         */
        private var patternLayout = false

        /**
         * The clock's lines: one for a plain time, more when a pattern asks for them.
         *
         * Split here rather than by the caller because the view is what has to lay them
         * out; a caller handing over a string with a newline in it would otherwise draw
         * that newline as a missing glyph.
         */
        private var lines: List<String> = emptyList()

        private var time = ""
        private var date = ""
        private var weekday = ""
        private var lunar = ""
        private var weatherCondition = ""
        private var weatherTemp = ""
        private var weatherStyle = Prefs.DEF_CLOCK_WEATHER_STYLE
        private var clockStyle = Prefs.DEF_CLOCK_STYLE
        private var weatherColor = 0
        private var weight = Prefs.DEF_CLOCK_WEIGHT
        private var ink = 0
        private var weekdayColor = 0
        private var dateColor = 0
        private var lunarColor = 0

        /**
         * Per-character colours of the time, by index in the drawn string; `0` = unset.
         *
         * Assigned after [apply] rather than compared inside it: `apply` skips a call that
         * changes nothing else, and an array cannot be compared with `==` in that early-out.
         */
        var digitColors: IntArray = IntArray(0)
        var geometryVersion: Long = 0
            private set



        private var baseSize = 0f
        private var maxHeight = 0
        private var measuredContentHeight: Int? = null
        private var topOffsetX = 0f
        private var bottomOffsetX = 0f
        private var lunarGap = 0f
        private var rowGap = 0f

        private var timeSize = 0f
        private var lineSize = 0f
        private var blockWidth = 0f
        private var blockHeight = 0f

        /**
         * The time with its digits widened to `8`, for measuring the block's width.
         *
         * Built when the text arrives, not in `solve()`: the view re-solves on every
         * measure pass, and a builder there would allocate a string per pass for a run
         * that has not changed.
         */
        private var timeSample = ""

        /** The same, one per pattern line. */
        private var lineSamples: Array<String> = emptyArray()

        /** Each pattern line's real advance, measured once per solve for centring. */
        private var lineWidths: FloatArray = FloatArray(0)

        /**
         * Advances of the drawn time, one per character, for the coloured-digits path.
         *
         * Measuring a character per frame is what the per-character draw used to cost;
         * the run only changes with the text, its size or its face, so it is measured
         * once per change and reused.
         */
        private var advanceText = ""
        private var advanceSize = 0f
        private var advanceWeight = 0
        private var advanceGeneration = -1
        private var advances: FloatArray = FloatArray(0)

        /**
         * The font generation the current layout was measured with.
         *
         * A custom font changes every advance while the text, size and weight stay the
         * same; without this the memoized solve would keep the old face's widths under
         * the new face's glyphs.
         */
        private var typefaceGeneration = -1

        /** Date/lunar, weekday and weather sizes as shares of the time's size. */
        private var dateScale = Prefs.DEF_CLOCK_AUX_SIZE / 100f
        private var weekdayScale = Prefs.DEF_CLOCK_AUX_SIZE / 100f
        private var weatherScale = Prefs.DEF_CLOCK_AUX_SIZE / 100f

        /** The weather caption's width at the final weather size, replaced on every solve. */
        private var weatherWidthPx = 0f

        /**
         * The advance of each piece as it is drawn, measured in `solve()`.
         *
         * `onDraw` centres every row, and it used to measure the same three or four
         * strings there - once per frame, for text that only changes on the tick.
         */
        private var realTimeW = 0f
        private var dateW = 0f
        private var weekdayW = 0f
        private var lunarW = 0f


        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }


        /**
         * The time, one glyph at a time, so each glyph can take its own colour.
         *
         * One `drawText` cannot: a paint has a single colour. Advances come from the same
         * paint, so the run measures exactly like the plain draw it replaces. A glyph is
         * a code point, not a `Char`: splitting a surrogate pair draws two halves of one
         * emoji, which is exactly how a weather symbol used to turn into a box.
         */
        private fun drawTimeAt(canvas: Canvas, x: Float, baseline: Float, inkFallback: Int) {
            if (time.isEmpty()) return
            // Nobody picked a colour for a digit: one draw call instead of one per
            // glyph. The per-character path exists for the colour picker, and a
            // pattern can put a whole date on this line, so the common case matters.
            if (!hasPickedDigitColor()) {
                paint.color = inkFallback
                canvas.drawText(time, x, baseline, paint)
                return
            }
            val run = advancesFor(time, paint.textSize)
            var cursor = x
            var i = 0
            while (i < time.length) {
                val units = Character.charCount(time.codePointAt(i))
                val picked = if (i < digitColors.size) digitColors[i] else 0
                paint.color = if (picked != 0) picked else inkFallback
                canvas.drawText(time, i, i + units, cursor, baseline, paint)
                cursor += run[i]
                i += units
            }
        }

        /** Whether any position actually carries a colour, not just the array's length. */
        private fun hasPickedDigitColor(): Boolean {
            for (color in digitColors) if (color != 0) return true
            return false
        }

        /**
         * Per-glyph advances of [text] at [size], measured once and kept.
         *
         * The coloured-digits path needs each glyph's advance anyway, and measuring it
         * there meant one `measureText` per glyph per frame; the run only moves when the
         * text, its size or its weight does. Measured per code point so a surrogate pair
         * is one advance for the whole glyph.
         */
        private fun advancesFor(text: String, size: Float): FloatArray {
            val generation = GlyphInk.fontGeneration()
            if (text == advanceText && size == advanceSize && weight == advanceWeight &&
                generation == advanceGeneration
            ) {
                if (advances.size == text.length) return advances
            }
            val run = FloatArray(text.length)
            paint.textSize = size
            var i = 0
            while (i < text.length) {
                val units = Character.charCount(text.codePointAt(i))
                run[i] = paint.measureText(text, i, i + units)
                i += units
            }
            advances = run
            advanceText = text
            advanceSize = size
            advanceWeight = weight
            advanceGeneration = generation
            return run
        }

        fun apply(
            time: String, date: String, weekday: String, lunar: String,
            weatherCondition: String, weatherTemp: String,
            weatherStyle: Int, clockStyle: Int,
            weight: Int, ink: Int,
            weekdayColor: Int, dateColor: Int, lunarColor: Int, weatherColor: Int,
            baseSize: Float, maxHeight: Int,
            topOffsetX: Float, bottomOffsetX: Float,
            lunarGap: Float, rowGap: Float,
            availableWidth: Int,
            patternLayout: Boolean = false,
            dateSize: Int = Prefs.DEF_CLOCK_AUX_SIZE,
            weekdaySize: Int = Prefs.DEF_CLOCK_AUX_SIZE,
            weatherSize: Int = Prefs.DEF_CLOCK_AUX_SIZE,
        ) {
            val generation = GlyphInk.fontGeneration()
            if (this.rawTime == time && this.date == date && this.weekday == weekday &&
                this.lunar == lunar && this.weatherCondition == weatherCondition &&
                this.weatherTemp == weatherTemp && this.weatherStyle == weatherStyle &&
                this.clockStyle == clockStyle && this.weight == weight &&
                this.ink == ink && this.weekdayColor == weekdayColor &&
                this.dateColor == dateColor && this.lunarColor == lunarColor &&
                this.weatherColor == weatherColor &&
                this.baseSize == baseSize && (maxHeight <= 0 || this.maxHeight == maxHeight) &&
                this.topOffsetX == topOffsetX && this.bottomOffsetX == bottomOffsetX &&
                this.lunarGap == lunarGap && this.rowGap == rowGap &&
                this.dateScale == dateSize / 100f &&
                this.weekdayScale == weekdaySize / 100f &&
                this.weatherScale == weatherSize / 100f &&
                this.patternLayout == patternLayout &&
                generation == typefaceGeneration
            ) {
                return
            }
            if (generation != typefaceGeneration) {
                typefaceGeneration = generation
                // Sized advances and the weather glyph's width were measured with the
                // face that just went away; both are keyed on the generation now, but
                // the glyph width also has to be dropped here because its key is size.
                advanceGeneration = -1
                glyphAdvanceFor = 0f
            }
            dateScale = dateSize / 100f
            weekdayScale = weekdaySize / 100f
            weatherScale = weatherSize / 100f
            this.patternLayout = patternLayout
            this.dataVersion++
            this.rawTime = time
            this.lines = splitLines(time)
            this.time = lines.firstOrNull().orEmpty()
            // Measured strings belong to the text that produced them: built here, so the
            // solve that runs on every measure pass only measures and compares.
            this.timeSample = widestSampleOf(this.time)
            // A multi-line text is always a pattern, and a single-line pattern also
            // goes through the pattern layout; both need one widened sample per line.
            if (patternLayout || lines.size > 1) {
                if (lineSamples.size != lines.size) {
                    lineSamples = Array(lines.size) { "" }
                    lineWidths = FloatArray(lines.size)
                }
                for (i in lines.indices) lineSamples[i] = widestSampleOf(lines[i])
                lineWidths.fill(0f)
            }
            this.date = date
            this.weekday = weekday
            this.lunar = lunar
            if (this.weatherCondition != weatherCondition || this.weatherTemp != weatherTemp ||
                this.weatherStyle != weatherStyle) {
                cachedWeatherLabel = null
                cachedWeatherType = null
                cachedWeatherGlyph = null
                glyphAdvanceFor = 0f
            }
            this.weatherCondition = weatherCondition
            this.weatherTemp = weatherTemp
            this.weatherStyle = weatherStyle
            this.clockStyle = clockStyle
            this.weight = weight
            this.ink = ink
            this.weekdayColor = weekdayColor
            this.dateColor = dateColor
            this.lunarColor = lunarColor
            this.weatherColor = weatherColor
            this.baseSize = baseSize
            // A zero height is "not resolved yet", not a zero-height bar: keeping the last
            // real one is what stops the clamp from flapping on the frame a rotation or a
            // shade pull leaves the bar unmeasured.
            if (maxHeight > 0) this.maxHeight = maxHeight
            this.topOffsetX = topOffsetX
            this.bottomOffsetX = bottomOffsetX
            this.lunarGap = lunarGap
            this.rowGap = rowGap
            val targetW = if (availableWidth > 0) {
                (availableWidth - paddingLeft - paddingRight).coerceAtLeast(0)
            } else {
                (resources.displayMetrics.widthPixels * BarClockManager.BAR_CLOCK_WIDTH_SHARE).toInt() - paddingLeft - paddingRight
            }
            val oldW = ceil(blockWidth).toInt()
            val oldH = ceil(blockHeight).toInt()
            solve(targetW, measuredContentHeight ?: maxHeight)
            val newW = ceil(blockWidth).toInt()
            val newH = ceil(blockHeight).toInt()
            if (oldW != newW || oldH != newH) {
                geometryVersion++
                requestLayout()
            }
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val availW = MeasureSpec.getSize(widthMeasureSpec)
            val contentW = (availW - paddingLeft - paddingRight).coerceAtLeast(0)
            // 1.0.4 fitted the block to the bar height. The native clock's own box is
            // shorter (it sits below the contents' top padding), so fitting to that box
            // shrank and clipped the first row. Keep the bar height as the budget and let
            // the block overflow its box, which the parents allow.
            val contentH = if (maxHeight > 0) {
                maxHeight
            } else {
                (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
            }
            measuredContentHeight = contentH
            solve(contentW, contentH)
            val wantedW = ceil(blockWidth).toInt() + paddingLeft + paddingRight
            val wantedH = ceil(blockHeight).toInt() + paddingTop + paddingBottom
            setMeasuredDimension(
                resolveSize(max(1, wantedW), widthMeasureSpec),
                resolveSize(max(1, wantedH), heightMeasureSpec),
            )
        }

        /** True for the styles that draw the module's own vector icon. */
        private fun vectorWeather(): Boolean = Prefs.isVectorWeatherStyle(weatherStyle)

        /** True for the styles that use the system's weather glyph instead. */
        private fun symbolWeather(): Boolean = Prefs.isSymbolWeatherStyle(weatherStyle)

        /**
         * The symbol's advance at [size], measured once per size.
         *
         * The caption is drawn at one size for as long as the block is solved for it, so
         * a measure per frame would be measuring the same glyph over and over.
         */
        private fun glyphAdvance(glyph: String, size: Float): Float {
            if (size == glyphAdvanceFor && glyphAdvance > 0f) return glyphAdvance
            paint.textSize = size
            glyphAdvance = paint.measureText(glyph)
            glyphAdvanceFor = size
            return glyphAdvance
        }

        /** The weather caption as drawn: result cached until weather fields change. */
        private fun weatherLabel(): String {
            cachedWeatherLabel?.let { return it }
            val result = when {
                weatherTemp.isEmpty() -> ""
                Prefs.isTempOnlyWeatherStyle(weatherStyle) -> weatherTemp
                weatherCondition.isNotEmpty() -> "$weatherCondition $weatherTemp"
                else -> weatherTemp
            }
            cachedWeatherLabel = result
            return result
        }

        private fun weatherWidth(sz: Float): Float {
            val txt = weatherLabel()
            if (txt.isEmpty()) return 0f
            paint.textSize = sz
            val iconW = when {
                vectorWeather() -> sz * RectGeometry.WEATHER_ICON_SCALE + sz * 0.25f
                symbolWeather() -> paint.measureText(WeatherIconDrawer.glyphFor(weatherCondition)) + sz * 0.25f
                else -> 0f
            }
            return iconW + paint.measureText(txt)
        }

        /**
         * The last layout the block was solved for, and the version of the data it saw.
         *
         * The bar lays this view out far more often than the clock changes: a shade pull,
         * a row rebuild, an animation all measure it again with the same budget. Solving
         * is a dozen `measureText` calls and a few font-metric queries, so an unchanged
         * input returns before any of that.
         */
        private var solvedVersion = -1
        private var solvedWidth = Int.MIN_VALUE
        private var solvedHeight = Int.MIN_VALUE

        /** Bumped whenever a field the block's layout depends on is assigned. */
        private var dataVersion = 0

        private fun solve(availW: Int, availH: Int = maxHeight) {
            if (dataVersion == solvedVersion && availW == solvedWidth && availH == solvedHeight) return
            solvedVersion = dataVersion
            solvedWidth = availW
            solvedHeight = availH
            computeLayout(availW, availH)
        }

        private fun computeLayout(availW: Int, availH: Int) {
            if (lines.isEmpty() || baseSize <= 0f || lines.all { it.isEmpty() }) {
                timeSize = 0f
                lineSize = 0f
                blockWidth = 0f
                blockHeight = 0f
                return
            }
            paint.typeface = GlyphInk.typefaceFor(weight)
            // A pattern is its own layout even when it has one line: its first line
            // takes the clock's size and the top offset. Multi-line text is always a
            // pattern, so the newline check also covers callers that do not pass the flag.
            if (patternLayout || lines.size > 1) {
                solveLines(availW, availH)
                return
            }
            var scale = 1f
            val isBalanced = clockStyle == Prefs.CLOCK_STYLE_BALANCED
            // A row's height follows its tallest piece: the date/weekday/weather sizes
            // are independent, so a 100% weekday must not be clipped by the 74% date.
            val topFactor = if (isBalanced) {
                maxOf(dateScale, weekdayScale, weatherScale)
            } else {
                maxOf(1f, weatherScale)
            }
            val bottomFactor = if (isBalanced) {
                maxOf(1f, dateScale)
            } else {
                maxOf(dateScale, weekdayScale)
            }
            // A row that exists is measured and drawn; one whose every piece is switched
            // off takes no space at all, so the surviving row grows into what it freed.
            val hasTopRow = if (isBalanced) {
                date.isNotEmpty() || weekday.isNotEmpty() || weatherTemp.isNotEmpty()
            } else {
                true
            }
            val hasBottomRow = if (isBalanced) {
                true
            } else {
                date.isNotEmpty() || lunar.isNotEmpty() || weekday.isNotEmpty()
            }

            val topFull = if (hasTopRow) fullLineHeight(baseSize * topFactor) else 0f
            val topAdvance = if (hasTopRow) lineHeight(baseSize * topFactor) else 0f
            val bottomFull = if (hasBottomRow) fullLineHeight(baseSize * bottomFactor) else 0f
            val fixedGap = if (hasTopRow && hasBottomRow) rowGap else 0f
            val naturalTextHeight = when {
                hasTopRow && hasBottomRow -> max(topFull, topAdvance + bottomFull)
                hasTopRow -> topFull
                hasBottomRow -> bottomFull
                else -> 0f
            }
            val naturalHeight = naturalTextHeight + fixedGap
            val room = availH.coerceAtLeast(0).toFloat()
            if (naturalHeight > room && naturalTextHeight > 0f) {
                scale = ((room - fixedGap).coerceAtLeast(0f) / naturalTextHeight).coerceAtMost(1f)
            }
            val budget = if (availW > 0) {
                availW.toFloat()
            } else {
                resources.displayMetrics.widthPixels * BarClockManager.BAR_CLOCK_WIDTH_SHARE
            }
            timeSize = baseSize * scale
            lineSize = timeSize * dateScale
            val weekdaySz = timeSize * weekdayScale
            val weatherSz = timeSize * weatherScale

            val step = gap(lineSize)
            val wordStep = wordGap(lineSize)
            var widest = 0f
            if (isBalanced) {
                if (hasTopRow) {
                    paint.textSize = lineSize
                    val dtW = if (date.isEmpty()) 0f else paint.measureText(date)
                    paint.textSize = weekdaySz
                    val wkW = if (weekday.isEmpty()) 0f else paint.measureText(weekday)
                    val wtW = weatherWidth(weatherSz)
                    widest = max(widest, rowWidth3(dtW, wkW, wtW, wordStep))
                }
                if (hasBottomRow) {
                    paint.textSize = lineSize
                    val lnW = if (lunar.isEmpty()) 0f else paint.measureText(lunar)
                    paint.textSize = timeSize
                    val tmW = paint.measureText(timeSample)
                    widest = max(widest, rowWidth2(lnW, tmW, step))
                }
            } else {
                if (hasTopRow) {
                    paint.textSize = timeSize
                    val tmW = paint.measureText(timeSample)
                    val wtW = weatherWidth(weatherSz)
                    widest = max(widest, rowWidth2(tmW, wtW, step))
                }
                if (hasBottomRow) {
                    paint.textSize = lineSize
                    val dtW = if (date.isEmpty()) 0f else paint.measureText(date)
                    val lnW = if (lunar.isEmpty()) 0f else paint.measureText(lunar)
                    paint.textSize = weekdaySz
                    val wkW = if (weekday.isEmpty()) 0f else paint.measureText(weekday)
                    val dateLunarGap = max(lunarGap, wordStep)
                    var botW = dtW
                    if (lnW > 0f) {
                        if (botW > 0f) botW += dateLunarGap
                        botW += lnW
                    }
                    if (wkW > 0f) {
                        if (botW > 0f) botW += wordStep
                        botW += wkW
                    }
                    widest = max(widest, botW)
                }
            }
            if (budget > 0 && widest > budget) {
                val s2 = budget / widest
                timeSize *= s2
                lineSize *= s2
                widest = budget
            }
            blockWidth = widest
            // Every advance `onDraw` centres with, at the sizes the block was finally
            // fitted to: measured once here rather than once per frame there.
            paint.textSize = timeSize
            realTimeW = paint.measureText(time)
            paint.textSize = lineSize
            dateW = if (date.isEmpty()) 0f else paint.measureText(date)
            paint.textSize = timeSize * weekdayScale
            weekdayW = if (weekday.isEmpty()) 0f else paint.measureText(weekday)
            lunarW = if (lunar.isEmpty()) 0f else paint.measureText(lunar)
            weatherWidthPx = if (weatherTemp.isEmpty()) 0f else weatherWidth(timeSize * weatherScale)
            val finalTopFactor = if (isBalanced) {
                maxOf(dateScale, weekdayScale, weatherScale)
            } else {
                maxOf(1f, weatherScale)
            }
            val finalBottomFactor = if (isBalanced) {
                maxOf(1f, dateScale)
            } else {
                maxOf(dateScale, weekdayScale)
            }
            val finalTopAdvance = if (hasTopRow) lineHeight(timeSize * finalTopFactor) else 0f
            val finalTopFull = if (hasTopRow) fullLineHeight(timeSize * finalTopFactor) else 0f
            val finalBottomFull = if (hasBottomRow) fullLineHeight(timeSize * finalBottomFactor) else 0f
            val finalGap = if (hasTopRow && hasBottomRow) rowGap else 0f
            blockHeight = when {
                hasTopRow && hasBottomRow -> max(finalTopFull, finalTopAdvance + finalGap + finalBottomFull)
                hasTopRow -> finalTopFull
                hasBottomRow -> finalBottomFull
                else -> 0f
            }
        }

        /**
         * One row's ink width: the measured parts plus one gap between each adjacent
         * pair, so an empty part costs nothing instead of leaving a stray gap.
         *
         * Three scalars rather than a `FloatArray`: a row holds two or three pieces, and
         * this runs inside `onDraw`, where an array per row per frame is an allocation
         * nobody asked for.
         */
        private fun rowWidth2(a: Float, b: Float, step: Float): Float =
            rowWidth3(a, b, 0f, step)

        private fun rowWidth3(a: Float, b: Float, c: Float, step: Float): Float {
            var sum = 0f
            var drawn = 0
            if (a > 0f) {
                sum = a
                drawn = 1
            }
            if (b > 0f) {
                if (drawn > 0) sum += step
                sum += b
                drawn++
            }
            if (c > 0f) {
                if (drawn > 0) sum += step
                sum += c
            }
            return sum
        }

        private fun widestSampleOf(text: String): String {
            if (text.isEmpty()) return text
            val sb = StringBuilder(text.length)
            for (ch in text) sb.append(if (ch.isDigit()) '8' else ch)
            return sb.toString()
        }

        private fun lineHeight(size: Float): Float {
            if (size <= 0f) return 0f
            paint.textSize = size
            paint.getFontMetrics(fontMetrics)
            return (fontMetrics.descent - fontMetrics.ascent) * BarClockManager.BAR_CLOCK_LINE_SPACING
        }
        private fun fullLineHeight(size: Float): Float {
            if (size <= 0f) return 0f
            paint.textSize = size
            paint.getFontMetrics(fontMetrics)
            return fontMetrics.descent - fontMetrics.ascent
        }

        private fun gap(size: Float): Float = size * BarClockManager.BAR_CLOCK_GAP

        private fun wordGap(size: Float): Float = size * BarClockManager.BAR_CLOCK_WORD_GAP

        /**
         * The clock text as its lines, with trailing empty lines dropped.
         *
         * A trailing break is how a typed pattern ends when the user hit Enter one time
         * too many; keeping the empty line would reserve its height and push the whole
         * block down for a line that has nothing on it.
         */
        private fun splitLines(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            val parts = text.split('\n')
            var end = parts.size
            while (end > 0 && parts[end - 1].isEmpty()) end--
            return if (end == 0) emptyList() else parts.subList(0, end)
        }

        /**
         * The block height for the pattern's lines at [first] and [caption] sizes.
         *
         * The first line's box overlaps the one beneath it by the same
         * [BarClockManager.BAR_CLOCK_LINE_SPACING] the two-row clock has always used.
         * Advancing by the full font height instead put the caption about a seventh of
         * the clock's height lower than the built-in layout, which is the "new spacing"
         * the pattern was not supposed to introduce.
         */
        private fun patternTextHeight(first: Float, caption: Float): Float {
            if (lines.isEmpty()) return 0f
            if (lines.size == 1) return fullLineHeight(first)
            var height = 0f
            for (i in 0 until lines.lastIndex) {
                height += lineHeight(if (i == 0) first else caption)
            }
            height += fullLineHeight(caption)
            return max(height, fullLineHeight(first))
        }

        /** The size of one run; ancillary roles use their own share of the time size. */
        private fun runSize(role: Char, lineIndex: Int): Float =
            timeSize * ClockPattern.roleScale(role, lineIndex, dateScale, weekdayScale, weatherScale)

        /** A whole styled line's width, role sizes and icon widths included. */
        private fun styledLineWidth(line: String, lineIndex: Int): Float {
            var width = 0f
            for (run in ClockPattern.roleRuns(line)) {
                width += patternLineWidth(run.text, runSize(run.role, lineIndex))
            }
            return width
        }

        /**
         * The width of a pattern line, with [WeatherIconDrawer.PATTERN_ICON] measured
         * as the vector icon rather than as a missing glyph.
         */
        private fun patternLineWidth(text: String, size: Float): Float =
            WeatherIconDrawer.patternWidth(paint, text, size)

        /** One text segment of a pattern line, honouring per-digit colours on line one. */
        private fun drawPatternRun(
            canvas: Canvas,
            text: String,
            offset: Int,
            x: Float,
            baseline: Float,
            inkColor: Int,
            colored: Boolean,
        ) {
            if (text.isEmpty()) return
            if (!colored || !hasPickedDigitColor()) {
                paint.color = inkColor
                canvas.drawText(text, x, baseline, paint)
                return
            }
            var cursor = x
            var i = 0
            while (i < text.length) {
                val units = Character.charCount(text.codePointAt(i))
                val index = offset + i
                val picked = if (index < digitColors.size) digitColors[index] else 0
                paint.color = if (picked != 0) picked else inkColor
                canvas.drawText(text, i, i + units, cursor, baseline, paint)
                cursor += paint.measureText(text, i, i + units)
                i += units
            }
        }

        /** The vector icon where `W` stood, sized and centred like the built-in caption. */
        private fun drawPatternIcon(canvas: Canvas, x: Float, baseline: Float, size: Float, color: Int) {
            paint.getTextBounds("0", 0, 1, bounds)
            val inkCentre = baseline + (bounds.top + bounds.bottom) * 0.5f
            val iconSize = size * RectGeometry.WEATHER_ICON_SCALE
            val type = cachedWeatherType
                ?: WeatherIconDrawer.parseWeatherType(weatherCondition).also { cachedWeatherType = it }
            WeatherIconDrawer.drawWeatherIcon(
                canvas,
                type,
                x,
                inkCentre - iconSize * 0.5f,
                iconSize,
                color,
            )
        }

        /**
         * Draws a pattern line that carries the vector weather marker.
         *
         * The marker is not a glyph: it is replaced by [drawPatternIcon] and costs the
         * icon's width, so measuring and centring use the same geometry as drawing.
         */
        private fun drawPatternLine(
            canvas: Canvas,
            text: String,
            startX: Float,
            baseline: Float,
            size: Float,
            inkColor: Int,
            colored: Boolean,
        ) {
            paint.textSize = size
            val iconColor = if (weatherColor != 0) weatherColor else inkColor
            var x = startX
            var start = 0
            var at = text.indexOf(WeatherIconDrawer.PATTERN_ICON)
            while (at >= 0) {
                val segment = text.substring(start, at)
                drawPatternRun(canvas, segment, start, x, baseline, inkColor, colored)
                x += paint.measureText(segment)
                drawPatternIcon(canvas, x, baseline, size, iconColor)
                x += size * RectGeometry.WEATHER_ICON_SCALE
                start = at + 1
                at = text.indexOf(WeatherIconDrawer.PATTERN_ICON, start)
            }
            val tail = text.substring(start)
            drawPatternRun(canvas, tail, start, x, baseline, inkColor, colored)
        }

        /**
         * Fits a multi-line pattern into the bar: the first line at the clock's size, the
         * rest at the caption's, all of them narrowed together when the widest overflows.
         */
        private fun solveLines(availW: Int, availH: Int) {
            val gaps = rowGap * (lines.size - 1)
            val auxMax = maxOf(dateScale, weekdayScale, weatherScale)
            val textHeight = patternTextHeight(baseSize, baseSize * auxMax)
            val room = availH.coerceAtLeast(0).toFloat()
            val scale = if (textHeight + gaps > room && textHeight > 0f) {
                ((room - gaps).coerceAtLeast(0f) / textHeight).coerceAtMost(1f)
            } else {
                1f
            }
            timeSize = baseSize * scale
            lineSize = timeSize * dateScale
            // Two measurements per line, both taken from the strings built in apply():
            // the widened one decides the block's width - so it does not follow
            // "9:05" -> "19:05" and ask the bar to lay itself out again - and the real
            // one is what the line is centred on when it is drawn.
            val widths = if (lineWidths.size == lines.size) lineWidths else FloatArray(lines.size).also { lineWidths = it }
            var widest = 0f
            for (i in lines.indices) {
                widths[i] = styledLineWidth(lines[i], i)
                val sampleWidth = styledLineWidth(lineSamples.getOrElse(i) { "" }, i)
                if (sampleWidth > widest) widest = sampleWidth
            }
            val budget = if (availW > 0) {
                availW.toFloat()
            } else {
                resources.displayMetrics.widthPixels * BarClockManager.BAR_CLOCK_WIDTH_SHARE
            }
            if (budget > 0 && widest > budget) {
                val narrow = budget / widest
                timeSize *= narrow
                lineSize *= narrow
                widest = budget
                // The drawn lines shrink with the block, so the advances used to centre
                // them have to shrink by the same factor or every line drifts left.
                for (i in widths.indices) widths[i] *= narrow
            }
            blockWidth = widest
            blockHeight = patternTextHeight(timeSize, timeSize * auxMax) + gaps
        }

        /**
         * Draws a multi-line pattern, centred line by line.
         *
         * Only the first line goes through [drawTimeAt]: per-character colours are indexed
         * by a position in the time, and a caption line has no such positions to give. The
         * rest are drawn in the clock's ink.
         */
        private fun drawLines(canvas: Canvas, inkColor: Int) {
            val innerLeft = paddingLeft.toFloat()
            val innerWidth = (width - paddingLeft - paddingRight).toFloat()
            val innerHeight = (height - paddingTop - paddingBottom).toFloat()
            var top = paddingTop + (max(innerHeight, blockHeight) - blockHeight) / 2f
            paint.textAlign = Paint.Align.LEFT
            for (i in lines.indices) {
                val text = lines[i]
                val runs = ClockPattern.roleRuns(text)
                val baseSize = if (i == 0) timeSize else lineSize
                paint.textSize = baseSize
                paint.getFontMetrics(fontMetrics)
                val baseBaseline = top - fontMetrics.ascent
                paint.getTextBounds("0", 0, 1, bounds)
                val baseCentre = baseBaseline + (bounds.top + bounds.bottom) * 0.5f
                // The two row offsets keep their meaning: the first line is nudged by the
                // top one and every caption by the bottom one, which is the same pair of
                // sliders the two-row clock has always offered.
                val nudge = if (i == 0) topOffsetX else bottomOffsetX
                // Advanced measured in solveLines, not here: a measure per line per
                // frame for a string that only changes on the tick is wasted work.
                val advance = if (i < lineWidths.size) lineWidths[i] else styledLineWidth(text, i)
                var x = innerLeft + (innerWidth - advance) / 2f + nudge
                var lineMax = baseSize
                for (run in runs) {
                    val size = runSize(run.role, i)
                    if (size > lineMax) lineMax = size
                    paint.textSize = size
                    paint.getTextBounds("0", 0, 1, bounds)
                    val baseline = baseCentre - (bounds.top + bounds.bottom) * 0.5f
                    val width = patternLineWidth(run.text, size)
                    if (run.text.isNotEmpty()) {
                        val colored = i == 0 && run.role == '\u0000'
                        if (run.text.indexOf(WeatherIconDrawer.PATTERN_ICON) >= 0) {
                            drawPatternLine(canvas, run.text, x, baseline, size, inkColor, colored)
                        } else {
                            drawPatternRun(canvas, run.text, 0, x, baseline, inkColor, colored)
                        }
                    }
                    x += width
                }
                top += lineHeight(lineMax)
                if (i < lines.lastIndex) top += rowGap
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (lines.isEmpty() || timeSize <= 0f) return
            paint.typeface = GlyphInk.typefaceFor(weight)
            val currentInk = ink
            if (patternLayout || lines.size > 1) {
                drawLines(canvas, currentInk)
                return
            }
            val wkDrawColor = if (weekdayColor != 0) weekdayColor else currentInk
            val dtDrawColor = if (dateColor != 0) dateColor else currentInk
            val lnDrawColor = if (lunarColor != 0) lunarColor else currentInk
            val wtDrawColor = if (weatherColor != 0) weatherColor else currentInk

            fun drawWeatherAt(startX: Float, yBaseline: Float, sz: Float) {
                val txt = weatherLabel()
                if (txt.isEmpty()) return
                var x = startX
                paint.textSize = sz
                // Centre on a digit's box, not on the whole caption's: the "°" reaches
                // higher than the numerals, and centring the mixed string pushed the
                // numerals (and this icon) below the time's digits.
                paint.getTextBounds("0", 0, 1, bounds)
                val inkCentre = yBaseline + (bounds.top + bounds.bottom) * 0.5f
                when {
                    vectorWeather() -> {
                        val iconSz = sz * RectGeometry.WEATHER_ICON_SCALE
                        val type = cachedWeatherType
                            ?: WeatherIconDrawer.parseWeatherType(weatherCondition).also { cachedWeatherType = it }
                        WeatherIconDrawer.drawWeatherIcon(
                            canvas, type, x, inkCentre - iconSz * 0.5f, iconSz, wtDrawColor,
                        )
                        x += iconSz + sz * 0.25f
                    }
                    symbolWeather() -> {
                        // A glyph sits on the text baseline, so it needs no centring of
                        // its own: the font's own metrics place it beside the numbers.
                        val glyph = cachedWeatherGlyph
                            ?: WeatherIconDrawer.glyphFor(weatherCondition).also { cachedWeatherGlyph = it }
                        paint.color = wtDrawColor
                        canvas.drawText(glyph, x, yBaseline, paint)
                        x += glyphAdvance(glyph, sz) + sz * 0.25f
                    }
                }
                paint.color = wtDrawColor
                canvas.drawText(txt, x, yBaseline, paint)
            }

            val isBalanced = clockStyle == Prefs.CLOCK_STYLE_BALANCED
            // A row's height follows its tallest piece: the date/weekday/weather sizes
            // are independent, so a 100% weekday must not be clipped by the 74% date.
            val topFactor = if (isBalanced) {
                maxOf(dateScale, weekdayScale, weatherScale)
            } else {
                maxOf(1f, weatherScale)
            }
            val bottomFactor = if (isBalanced) {
                maxOf(1f, dateScale)
            } else {
                maxOf(dateScale, weekdayScale)
            }
            val hasTopRow = if (isBalanced) {
                date.isNotEmpty() || weekday.isNotEmpty() || weatherTemp.isNotEmpty()
            } else {
                true
            }
            val hasBottomRow = if (isBalanced) {
                true
            } else {
                date.isNotEmpty() || lunar.isNotEmpty() || weekday.isNotEmpty()
            }

            val topSize = timeSize * topFactor
            val bottomSize = timeSize * bottomFactor
            val dateSz = lineSize
            val weekdaySz = timeSize * weekdayScale
            val weatherSz = timeSize * weatherScale
            val topAdvance = if (hasTopRow) lineHeight(topSize) else 0f
            val topFull = if (hasTopRow) fullLineHeight(topSize) else 0f
            val bottomFull = if (hasBottomRow) fullLineHeight(bottomSize) else 0f
            val rowGapPx = if (hasTopRow && hasBottomRow) rowGap else 0f
            val totalH = when {
                hasTopRow && hasBottomRow -> max(topFull, topAdvance + rowGapPx + bottomFull)
                hasTopRow -> topFull
                hasBottomRow -> bottomFull
                else -> 0f
            }
            val innerLeft = paddingLeft.toFloat()
            val innerW = (width - paddingLeft - paddingRight).toFloat()
            val step = gap(lineSize)
            val wordStep = wordGap(lineSize)

            // Each row is centred in the box on its own, so a row that lost a piece
            // stays centred instead of hanging off the left; the two offsets nudge a
            // row away from that centred position rather than setting its origin.
            // Each row is centred in the box on its own, so a row that lost a piece
            // stays centred instead of hanging off the left; the two offsets nudge a
            // row away from that centred position rather than setting its origin.
            // A capsule animation can shrink the clock's box for a frame or two. Centring
            // a taller block in a shorter box pushed the first row above the bar's top
            // edge, where the window clipped it. The block is centred only while it fits;
            // otherwise it starts at the content top so the first row stays intact.
            val innerTop = paddingTop.toFloat()
            val innerHeight = (height - paddingTop - paddingBottom).toFloat()
            var rowTop = innerTop + (max(innerHeight, totalH) - totalH) / 2f
            paint.textAlign = Paint.Align.LEFT

            if (hasTopRow) {
                if (isBalanced) {
                    paint.textSize = topSize
                    val wtW = weatherWidthPx
                    var x = innerLeft + (innerW - rowWidth3(dateW, weekdayW, wtW, wordStep)) / 2f + topOffsetX
                    val baseline = rowTop - run { paint.getFontMetrics(fontMetrics); fontMetrics.ascent }
                    paint.textSize = topSize
                    paint.getTextBounds("0", 0, 1, bounds)
                    val refCentre = baseline + (bounds.top + bounds.bottom) * 0.5f
                    fun baselineFor(sz: Float): Float {
                        paint.textSize = sz
                        paint.getTextBounds("0", 0, 1, bounds)
                        return refCentre - (bounds.top + bounds.bottom) * 0.5f
                    }
                    if (date.isNotEmpty()) {
                        paint.color = dtDrawColor
                        paint.textSize = dateSz
                        canvas.drawText(date, x, baselineFor(dateSz), paint)
                        x += dateW + wordStep
                    }
                    if (weekday.isNotEmpty()) {
                        paint.color = wkDrawColor
                        paint.textSize = weekdaySz
                        canvas.drawText(weekday, x, baselineFor(weekdaySz), paint)
                        x += weekdayW + wordStep
                    }
                    drawWeatherAt(x, baselineFor(weatherSz), weatherSz)
                } else {
                    paint.textSize = timeSize
                    val wtW = weatherWidthPx
                    var x = innerLeft + (innerW - rowWidth2(realTimeW, wtW, step)) / 2f + topOffsetX
                    val baseline = rowTop - run { paint.getFontMetrics(fontMetrics); fontMetrics.ascent }
                    // Centre the caption on the digits' ink, not on the font box: the
                    // box reserves descender space the digits never use, so centring on
                    // it left the caption sitting low under the time.
                    paint.textSize = timeSize
                    paint.getTextBounds("0", 0, 1, bounds)
                    val timeInkCentre = baseline + (bounds.top + bounds.bottom) * 0.5f
                    val label = weatherLabel()
                    var captionBaseline = baseline
                    if (label.isNotEmpty()) {
                        paint.textSize = weatherSz
                        paint.getTextBounds("0", 0, 1, bounds)
                        captionBaseline = timeInkCentre - (bounds.top + bounds.bottom) * 0.5f
                    }
                    paint.textSize = timeSize
                    paint.color = currentInk
                    drawTimeAt(canvas, x, baseline, currentInk)
                    x += realTimeW + step
                    drawWeatherAt(x, captionBaseline, weatherSz)
                }
                rowTop += topAdvance + rowGapPx
            }

            if (hasBottomRow) {
                if (isBalanced) {
                    // Measure each piece at the size it is drawn at: the lunar is a
                    // lineSize caption beside a timeSize clock, and measuring it at the
                    // clock's size over-booked width and pushed the whole row left.
                    var x = innerLeft + (innerW - rowWidth2(lunarW, realTimeW, step)) / 2f + bottomOffsetX
                    val timeBaseline = rowTop - run { paint.getFontMetrics(fontMetrics); fontMetrics.ascent }
                    if (lunar.isNotEmpty()) {
                        // Centre on each string's own ink: CJK glyphs reach below the
                        // baseline further than digits, so a digit-box centre left the
                        // lunar visibly lower than the time beside it.
                        paint.textSize = timeSize
                        paint.getTextBounds(time, 0, time.length, bounds)
                        val timeCentre = timeBaseline + (bounds.top + bounds.bottom) * 0.5f
                        paint.textSize = lineSize
                        paint.getTextBounds(lunar, 0, lunar.length, bounds)
                        val lunarBaseline = timeCentre - (bounds.top + bounds.bottom) * 0.5f
                        paint.color = lnDrawColor
                        canvas.drawText(lunar, x, lunarBaseline, paint)
                        x += lunarW + step
                    }
                    paint.textSize = timeSize
                    paint.color = currentInk
                    drawTimeAt(canvas, x, timeBaseline, currentInk)
                } else {
                    paint.textSize = bottomSize
                    val dateLunarGap = max(lunarGap, wordStep)
                    var rowW = dateW
                    if (lunarW > 0f) {
                        if (rowW > 0f) rowW += dateLunarGap
                        rowW += lunarW
                    }
                    if (weekdayW > 0f) {
                        if (rowW > 0f) rowW += wordStep
                        rowW += weekdayW
                    }
                    var x = innerLeft + (innerW - rowW) / 2f + bottomOffsetX
                    val baseline = rowTop - run { paint.getFontMetrics(fontMetrics); fontMetrics.ascent }
                    paint.textSize = bottomSize
                    paint.getTextBounds("0", 0, 1, bounds)
                    val refCentre = baseline + (bounds.top + bounds.bottom) * 0.5f
                    fun baseFor(sz: Float): Float {
                        paint.textSize = sz
                        paint.getTextBounds("0", 0, 1, bounds)
                        return refCentre - (bounds.top + bounds.bottom) * 0.5f
                    }
                    if (date.isNotEmpty()) {
                        paint.color = dtDrawColor
                        paint.textSize = dateSz
                        canvas.drawText(date, x, baseFor(dateSz), paint)
                        x += dateW + (if (lunar.isNotEmpty()) dateLunarGap else wordStep)
                    }
                    if (lunar.isNotEmpty()) {
                        paint.color = lnDrawColor
                        paint.textSize = dateSz
                        canvas.drawText(lunar, x, baseFor(dateSz), paint)
                        x += lunarW + wordStep
                    }
                    if (weekday.isNotEmpty()) {
                        paint.color = wkDrawColor
                        paint.textSize = weekdaySz
                        canvas.drawText(weekday, x, baseFor(weekdaySz), paint)
                    }
                }
            }
        }
    }
