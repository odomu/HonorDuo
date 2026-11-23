package io.github.odomu.honorduo

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.TextView
import io.github.odomu.honorduo.hook.statusbar.BarClockManager
import io.github.odomu.honorduo.hook.statusbar.StatusBarIconManager
import io.github.odomu.honorduo.model.ClockPattern
import io.github.odomu.honorduo.model.Prefs
import io.github.odomu.honorduo.model.StatusAppearance
import io.github.odomu.honorduo.ui.manager.SettingsStore
import io.github.odomu.honorduo.ui.render.GlyphInk
import io.github.odomu.honorduo.ui.render.WeatherIconDrawer
import io.github.odomu.honorduo.ui.view.BarClockView
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StatusBarRegressionTest {
    private fun renderer(ink: Int, style: Int = Prefs.CLOCK_STYLE_BALANCED): BarClockView {
        return BarClockView(RuntimeEnvironment.getApplication()).apply {
            setPadding(6, 2, 6, 2)
            apply(
                "12:34", "10/31", "星期六", "九月廿二", "晴", "23℃",
                Prefs.WEATHER_STYLE_ICON_TEXT, style, 400, ink,
                0, 0, 0, 0, 24f, 72, 0f, 0f, 2f, 2f, 240
            )
        }
    }

    @Test
    fun clockHonorsExactAndAtMostConstraintsWithPadding() {
        val view = renderer(Color.WHITE)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.EXACTLY)
        )
        assertEquals(240, view.measuredWidth)
        assertEquals(72, view.measuredHeight)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.AT_MOST)
        )
        assertTrue(view.measuredWidth <= 80)
        assertTrue(view.measuredHeight <= 72)
    }

    @Test
    fun colorChangeRepaintsDigitsWithoutChangingGeometry() {
        val view = renderer(Color.WHITE)
        val w = View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY)
        val h = View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.EXACTLY)
        view.measure(w, h)
        view.layout(0, 0, 240, 72)
        val before = view.geometryVersion
        val first = Bitmap.createBitmap(240, 72, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(first))
        view.apply(
            "12:34", "10/31", "星期六", "九月廿二", "晴", "23℃",
            Prefs.WEATHER_STYLE_ICON_TEXT, Prefs.CLOCK_STYLE_BALANCED, 400, Color.BLACK,
            0, 0, 0, 0, 24f, 72, 0f, 0f, 2f, 2f, 240
        )
        assertEquals(before, view.geometryVersion)
        val second = Bitmap.createBitmap(240, 72, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(second))
        var white = 0
        var black = 0
        for (y in 0 until 72) for (x in 0 until 240) {
            if (first.getPixel(x, y) == Color.WHITE) white++
            if (second.getPixel(x, y) == Color.BLACK) black++
        }
        assertTrue("white glyph ink must be painted", white > 100)
        assertEquals("same geometry must recolor the same opaque pixels", white, black)
    }

    @Test
    fun twoLineClockFitsTheBarBudgetAndOverflowsTheShorterBox() {
        val view = renderer(Color.WHITE)
        // The native clock's own box is shorter than the bar; 1.0.4 fitted the bar height.
        view.measure(
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(28, View.MeasureSpec.EXACTLY)
        )
        val height =
            BarClockView::class.java.getDeclaredField("blockHeight").apply { isAccessible = true }
        assertTrue("block must fit the bar height budget", height.getFloat(view) <= 72.01f)
        assertEquals("the view box still honours the parent", 28, view.measuredHeight)
        view.apply(
            "12:35", "10/31", "星期六", "九月廿二", "晴", "23℃",
            Prefs.WEATHER_STYLE_ICON_TEXT, Prefs.CLOCK_STYLE_BALANCED, 400, Color.BLACK,
            0, 0, 0, 0, 24f, 72, 0f, 0f, 2f, 2f, 240
        )
        assertTrue(
            "a later tick must keep the same budget instead of shrinking again",
            height.getFloat(view) <= 72.01f
        )
        assertEquals(28, view.measuredHeight)
    }

    @Test
    fun fixedLayoutHonoursWeatherSize() {
        fun blockWidth(weatherSize: Int): Float {
            val view = renderer(Color.WHITE).apply {
                apply(
                    "12:34", "10/31", "星期六", "九月廿二", "晴", "23℃",
                    Prefs.WEATHER_STYLE_ICON_TEXT, Prefs.CLOCK_STYLE_BALANCED, 400, Color.WHITE,
                    0, 0, 0, 0, 24f, 72, 0f, 0f, 2f, 2f, 1000,
                    dateSize = 74, weekdaySize = 74, weatherSize = weatherSize,
                )
            }
            view.measure(
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 1000, 72)
            return BarClockView::class.java.getDeclaredField("blockWidth")
                .apply { isAccessible = true }.getFloat(view)
        }
        val small = blockWidth(74)
        val large = blockWidth(100)
        assertTrue("weather size must widen the built-in row ($small -> $large)", large > small)
    }

    @Test
    fun nativeTextScrollDoesNotMoveCustomClockPixelsOrLeakCanvasTransform() {
        val renderer = renderer(Color.WHITE)
        renderer.measure(View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.EXACTLY))
        renderer.layout(0, 0, 240, 72)
        val expected = Bitmap.createBitmap(240, 72, Bitmap.Config.ARGB_8888)
        renderer.draw(Canvas(expected))
        val native = TextView(RuntimeEnvironment.getApplication())
        native.layout(0, 0, 240, 72)
        native.scrollTo(11, 9)
        val actual = Bitmap.createBitmap(240, 72, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(actual)
        canvas.translate(-11f, -9f)
        val before = android.graphics.Matrix().also { canvas.getMatrix(it) }
        BarClockManager.drawRenderer(native, renderer, canvas)
        val after = android.graphics.Matrix().also { canvas.getMatrix(it) }
        assertEquals(before, after)
        assertTrue("native single-line scrolling must not crop or shift the two-line clock", expected.sameAs(actual))
    }

    @Test
    fun aPatternLineBreakDrawsASecondLineUnderTheFirst() {
        val view = BarClockView(RuntimeEnvironment.getApplication()).apply {
            apply(
                "12:34\n11-23", "", "", "", "", "",
                Prefs.WEATHER_STYLE_TEXT, Prefs.CLOCK_STYLE_BALANCED, 400, Color.WHITE,
                0, 0, 0, 0, 24f, 72, 0f, 0f, 0f, 0f, 240,
            )
        }
        view.measure(
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 240, 72)
        val bitmap = Bitmap.createBitmap(240, 72, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        // Two lines of ink, separated by at least one empty row: counting bands rather
        // than pixels is what tells a stacked pattern from one line drawn twice.
        var bands = 0
        var inBand = false
        for (y in 0 until 72) {
            var ink = false
            for (x in 0 until 240) if (bitmap.getPixel(x, y) == Color.WHITE) { ink = true; break }
            if (ink && !inBand) bands++
            inBand = ink
        }
        assertEquals("one band of ink per pattern line", 2, bands)
    }

    @Test
    fun aPatternBlockKeepsItsWidthWhenOnlyTheDigitsChange() {
        val view = BarClockView(RuntimeEnvironment.getApplication())
        val widthSpec = View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.EXACTLY)
        fun blockWidth(): Float = BarClockView::class.java
            .getDeclaredField("blockWidth").apply { isAccessible = true }.getFloat(view)
        fun draw(time: String) = view.apply(
            time, "", "", "", "", "",
            Prefs.WEATHER_STYLE_TEXT, Prefs.CLOCK_STYLE_BALANCED, 400, Color.WHITE,
            0, 0, 0, 0, 24f, 72, 0f, 0f, 0f, 0f, 240,
        )
        draw("22:59\n11-23")
        view.measure(widthSpec, heightSpec)
        val first = blockWidth()
        // Same shape, different digits: the width is measured against 8s, so a minute
        // rollover must not re-measure the block and ask the bar to lay itself out.
        draw("11:00\n11-24")
        view.measure(widthSpec, heightSpec)
        assertEquals(first, blockWidth(), 0.01f)
    }

    @Test
    fun aSingleLinePatternObeysTheTopOffsetSlider() {
        fun render(offset: Float): Bitmap {
            val view = BarClockView(RuntimeEnvironment.getApplication()).apply {
                apply(
                    "12:34", "", "", "", "", "",
                    Prefs.WEATHER_STYLE_TEXT, Prefs.CLOCK_STYLE_BALANCED, 400, Color.WHITE,
                    0, 0, 0, 0, 24f, 72, offset, 0f, 0f, 0f, 240, patternLayout = true,
                )
            }
            view.measure(
                View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 240, 72)
            val bitmap = Bitmap.createBitmap(240, 72, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            return bitmap
        }
        // The single-line pattern must not fall back to the built-in two-row layout,
        // where the balanced style draws the line in the bottom row and the top offset
        // moves nothing.
        assertFalse(
            "the top offset must move a one-line pattern",
            render(-12f).sameAs(render(12f)),
        )
    }

    @Test
    fun firstEnablingThePatternSeedsItFromTheSwitches() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val store = SettingsStore(context)
        // The user tunes the built-in rows first, with the pattern still off.
        store.setClockDate(true)
        store.setClockWeekday(true)
        store.setClockDateFormat(Prefs.CLOCK_DATE_ZH_YMD)
        store.setClockPatternOn(true)
        var settings = store.read()
        assertEquals(
            "the switches the clock was showing are what the pattern spells",
            "HH:mm\nyyyy年M月d日 E",
            settings.clockPattern,
        )
        assertTrue(settings.clockDate)
        assertTrue(settings.clockWeekday)
        assertFalse(settings.clockLunar)
        assertFalse(settings.clockWeather)
        assertFalse(settings.clockSeconds)

        // The switches keep editing the dormant string even while the built-in rows
        // draw, so turning the pattern on cannot change the display.
        store.setClockPattern("HH:mm:ss W")
        store.setClockPatternOn(false)
        store.setClockWeather(false)
        assertEquals("HH:mm:ss", store.read().clockPattern)
        store.setClockPatternOn(true)
        settings = store.read()
        assertEquals("HH:mm:ss", settings.clockPattern)
        assertFalse("the switch edit reached the pattern", settings.clockWeather)
        assertTrue(settings.clockSeconds)
    }

    @Test
    fun switchesAndDateFormatEditThePatternWhileItIsOff() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val store = SettingsStore(context)
        store.setClockDate(true)
        store.setClockDateFormat(Prefs.CLOCK_DATE_SLASH_YMD)
        store.setClockPatternOn(true)
        assertEquals("HH:mm\nyyyy/MM/dd", store.read().clockPattern)

        store.setClockPatternOn(false)
        store.setClockDateFormat(Prefs.CLOCK_DATE_ZH_MD)
        store.setClockLunar(true)
        val off = store.read()
        assertEquals("HH:mm\nM月d日 L", off.clockPattern)
        assertEquals(Prefs.CLOCK_DATE_ZH_MD, off.clockDateFormat)
        assertTrue(off.clockLunar)

        store.setClockPatternOn(true)
        val on = store.read()
        assertEquals("the same line is shown after switching back on", off.clockPattern, on.clockPattern)
        assertTrue(on.clockLunar)
        assertEquals(Prefs.CLOCK_DATE_ZH_MD, on.clockDateFormat)
    }

    @Test
    fun theWeatherStyleReachesThePatternReading() {
        val glyph = WeatherIconDrawer.glyphFor("晴")
        fun label(style: Int) = WeatherIconDrawer.patternLabel("晴", "15°C", style)
        assertEquals("晴 15°C", label(Prefs.WEATHER_STYLE_TEXT))
        assertEquals("$glyph 15°C", label(Prefs.WEATHER_STYLE_SYMBOL))
        assertEquals("$glyph 晴 15°C", label(Prefs.WEATHER_STYLE_SYMBOL_TEXT))
        // A vector icon is a drawn marker, not a font glyph; the renderers replace it.
        assertEquals("${WeatherIconDrawer.PATTERN_ICON} 15°C", label(Prefs.WEATHER_STYLE_ICON))
        assertEquals(
            "${WeatherIconDrawer.PATTERN_ICON} 晴 15°C",
            label(Prefs.WEATHER_STYLE_ICON_TEXT),
        )
        assertEquals("15°C", WeatherIconDrawer.patternLabel("", "15°C", Prefs.WEATHER_STYLE_TEXT))
    }

    @Test
    fun secondsAndLunarSwitchesEditThePatternBothWays() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val store = SettingsStore(context)
        store.setClockDate(true)
        store.setClockPatternOn(true)
        assertEquals("HH:mm\nMM/dd", store.read().clockPattern)

        // Switch -> pattern, while the pattern is the renderer.
        store.setClockSeconds(true)
        store.setClockLunar(true)
        var settings = store.read()
        assertEquals("HH:mm:ss\nMM/dd L", settings.clockPattern)
        assertTrue(settings.clockSeconds)
        assertTrue(settings.clockLunar)

        // Pattern -> switch: removing the tokens clears the rows.
        store.setClockPattern("HH:mm\nMM/dd")
        settings = store.read()
        assertFalse(settings.clockSeconds)
        assertFalse(settings.clockLunar)

        // Switch -> pattern, while the built-in rows render: the dormant string is
        // edited too, so turning the pattern back on cannot change the line.
        store.setClockPatternOn(false)
        store.setClockSeconds(true)
        store.setClockLunar(true)
        settings = store.read()
        assertEquals("HH:mm:ss\nMM/dd L", settings.clockPattern)
        assertTrue(settings.clockSeconds)
        assertTrue(settings.clockLunar)
    }

    @Test
    fun weekdayFormatEditsItsPatternRunBothWays() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val store = SettingsStore(context)
        store.setClockWeekday(true)
        store.setClockPatternOn(true)
        assertEquals("HH:mm\nE", store.read().clockPattern)

        store.setClockWeekdayFormat(Prefs.CLOCK_WEEKDAY_ZH_FULL)
        var settings = store.read()
        assertEquals("HH:mm\nEE", settings.clockPattern)
        assertEquals(Prefs.CLOCK_WEEKDAY_ZH_FULL, settings.clockWeekdayFormat)

        store.setClockWeekdayFormat(Prefs.CLOCK_WEEKDAY_EN_SHORT)
        assertEquals("HH:mm\nEEE", store.read().clockPattern)
        store.setClockWeekdayFormat(Prefs.CLOCK_WEEKDAY_EN_FULL)
        assertEquals("HH:mm\nEEEE", store.read().clockPattern)
        // Short Chinese goes back to the single-E form, which follows the setting.
        store.setClockWeekdayFormat(Prefs.CLOCK_WEEKDAY_ZH_SHORT)
        assertEquals("HH:mm\nE", store.read().clockPattern)
        assertNull(ClockPattern.weekdayFormatOf(store.read().clockPattern))

        // Pattern -> row: the run length is the format.
        store.setClockPattern("HH:mm\nEE")
        settings = store.read()
        assertEquals(Prefs.CLOCK_WEEKDAY_ZH_FULL, settings.clockWeekdayFormat)
        assertTrue(settings.clockWeekday)

        // The built-in rows are off, but the dormant string still follows the row.
        store.setClockPatternOn(false)
        store.setClockWeekdayFormat(Prefs.CLOCK_WEEKDAY_EN_SHORT)
        settings = store.read()
        assertEquals("HH:mm\nEEE", settings.clockPattern)
        assertTrue(settings.clockWeekday)
    }

    @Test
    fun aDerivedPatternKeepsTheBuiltInRendererUntilAuthored() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val store = SettingsStore(context)
        store.setClockDate(true)
        store.setClockPatternOn(true)

        var settings = store.read()
        assertFalse("a seeded string is not a custom layout", settings.clockPatternAuthored)
        assertFalse(
            "custom mode must not change the built-in display",
            StatusAppearance.of(settings).clockPatternDraws,
        )
        // Confirming the dialog unchanged must stay on the built-in renderer.
        store.setClockPattern(settings.clockPattern)
        assertFalse(store.read().clockPatternAuthored)

        store.setClockPattern("HH:mm:ss\nMM/dd")
        settings = store.read()
        assertTrue("editing the string authors the layout", settings.clockPatternAuthored)
        assertTrue(StatusAppearance.of(settings).clockPatternDraws)
    }

    @Test
    fun oneTypefacePerWeightIsReused() {
        val regular = GlyphInk.typefaceFor(400)
        assertSame("a face built per frame is a native allocation", regular, GlyphInk.typefaceFor(400))
        assertNotSame("weights are different faces", regular, GlyphInk.typefaceFor(700))
    }

    @Test
    fun handBackConsumesRecordAndDoesNotReplayOldHostVisibility() {
        val host = View(RuntimeEnvironment.getApplication())
        StatusBarIconManager.hide(host)
        assertEquals(View.GONE, host.visibility)
        StatusBarIconManager.release(host)
        assertEquals(View.VISIBLE, host.visibility)
        host.visibility = View.INVISIBLE
        StatusBarIconManager.release(host)
        assertEquals(View.INVISIBLE, host.visibility)
        StatusBarIconManager.hide(host)
        StatusBarIconManager.handBackAll()
        assertEquals(View.INVISIBLE, host.visibility)
    }
}
