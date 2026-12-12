package app.tsukaima.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.tsukaima.ui.chat.components.DarkSpell
import app.tsukaima.ui.chat.components.SpellColors
import app.tsukaima.ui.chat.components.WarmSpell
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The palettes' text and icon pairs against WCAG AA (D1, r1-ui-07, r1-a11y-07): 4.5:1 for text, 3:1 for icons and
 * large text (1.4.3, 1.4.11). The pairs are the ones the screens draw: the inks and the semantic colours on the three
 * surfaces, the inks on the user bubble (accentWash) and on a selected row (accentSelected), on-accent on the filled
 * accent, code ink in the code well, the toast's cream on ink. A token change that drops one under AA fails here with
 * the pair's name and ratio.
 */
class PaletteContrastTest {

    private class Check(val name: String, val fg: Color, val bg: Color, val min: Double)

    /** WCAG 2.x contrast ratio: (lighter + 0.05) / (darker + 0.05) over relative luminance. */
    private fun ratio(a: Color, b: Color): Double {
        val la = a.luminance().toDouble()
        val lb = b.luminance().toDouble()
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun pairs(c: TsukaimaColors, accentText: Double): List<Check> = buildList {
        val surfaces = listOf("surfacePage" to c.surfacePage, "surfaceRaised" to c.surfaceRaised, "surfaceSunken" to c.surfaceSunken)
        val texts = listOf("ink1" to c.ink1, "ink2" to c.ink2, "ink3" to c.ink3, "ok" to c.ok, "danger" to c.danger, "warn" to c.warn)
        for ((bgName, bg) in surfaces) {
            for ((fgName, fg) in texts) add(Check("$fgName on $bgName", fg, bg, TEXT))
            add(Check("accent on $bgName", c.accent, bg, accentText))
        }
        // The user bubble: its text, attachment names, the Queued / Steer / offline captions; the phone-access card's link.
        for ((fgName, fg) in listOf("ink1" to c.ink1, "ink2" to c.ink2, "ink3" to c.ink3, "accentPressed" to c.accentPressed)) {
            add(Check("$fgName on accentWash", fg, c.accentWash, TEXT))
        }
        add(Check("accent icon on accentWash", c.accent, c.accentWash, ICON))
        add(Check("ink1 on accentSelected", c.ink1, c.accentSelected, TEXT))
        add(Check("onAccent on accent", c.onAccent, c.accent, accentText))
        add(Check("onAccent on accentPressed", c.onAccent, c.accentPressed, TEXT))
        add(Check("codeInk on codeBg", c.codeInk, c.codeBg, TEXT))
        add(Check("surfacePage on ink1 (toast)", c.surfacePage, c.ink1, TEXT))
    }

    private fun assertAa(theme: String, pairs: List<Check>) {
        val failing = pairs.map { it to ratio(it.fg, it.bg) }.filter { (p, r) -> r < p.min }
        assertTrue(
            "$theme pairs under AA: " + failing.joinToString { (p, r) -> "${p.name} %.2f < %.1f".format(r, p.min) },
            failing.isEmpty(),
        )
    }

    @Test
    fun everyTextAndIconPairOfTheDarkPaletteMeetsAa() = assertAa("Dark", pairs(DarkColors, accentText = TEXT))

    /**
     * The light accent itself stays the handoff's #7C6FCF (TokensTest pins it): as text and under white it reaches the
     * 3:1 of large text and icons. Every other light pair meets the full 4.5:1.
     */
    @Test
    fun everyTextAndIconPairOfTheLightPaletteMeetsAa() = assertAa("Light", pairs(LightColors, accentText = ICON))

    private fun assertSpellShows(theme: String, spell: SpellColors, page: Color) {
        val faint = (listOf("gold" to spell.gold, "glint" to spell.glint) + spell.rainbow.mapIndexed { i, c -> "rainbow[$i]" to c })
            .map { (n, c) -> n to ratio(c, page) }
            .filter { (_, r) -> r < ICON }
        assertTrue("$theme spell colours under 3:1 on the page: $faint", faint.isEmpty())
    }

    /** D7 (r2-r2-ui-12): the reasoning pick's sparks, shimmer and rainbow show on cream, not only on the dark page. */
    @Test
    fun theWarmSpellShowsOnTheCreamPage() = assertSpellShows("Warm", WarmSpell, LightColors.surfacePage)

    @Test
    fun theDarkSpellShowsOnTheDarkPage() = assertSpellShows("Dark", DarkSpell, DarkColors.surfacePage)

    private companion object {
        const val TEXT = 4.5
        const val ICON = 3.0
    }
}
