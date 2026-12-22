package kr.blogspot.charlie0301.wimple

import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Texts can be read on what they stand on (WCAG AA, 4.5:1). The amounts in blue on the
 * grey cards had 1.8:1, the green ones 2.1:1.
 */
@RunWith(RobolectricTestRunner::class)
class DesignColorsTest {

    private fun color(id: Int) = ContextCompat.getColor(RuntimeEnvironment.getApplication(), id)

    private fun checkAll() {
        val name = RuntimeEnvironment.getApplication().resources::getResourceEntryName
        val amounts = listOf(R.color.text_blue, R.color.text_red, R.color.text_green)
        val pairs = amounts.map { it to R.color.md_theme_surface } +
            amounts.map { it to R.color.md_theme_surface_variant } +
            listOf(
                R.color.md_theme_on_surface to R.color.md_theme_surface,
                R.color.md_theme_on_surface_variant to R.color.md_theme_surface,
                R.color.md_theme_on_surface_variant to R.color.md_theme_surface_variant,
                R.color.md_theme_primary to R.color.md_theme_surface,
                R.color.md_theme_primary to R.color.md_theme_surface_variant,
                R.color.md_theme_on_primary to R.color.md_theme_primary,
                R.color.md_theme_on_secondary to R.color.md_theme_secondary,
                R.color.md_theme_on_primary_container to R.color.md_theme_primary_container,
                R.color.md_theme_on_secondary_container to R.color.md_theme_secondary_container,
                R.color.md_theme_on_tertiary_container to R.color.md_theme_tertiary_container,
                R.color.md_theme_on_error_container to R.color.md_theme_error_container,
                R.color.md_theme_on_success_container to R.color.md_theme_success_container,
                R.color.md_theme_on_warning_container to R.color.md_theme_warning_container,
                R.color.md_theme_on_liabilities_container to R.color.md_theme_liabilities_container,
                R.color.text_red to R.color.header_left,
                R.color.text_blue to R.color.header_right,
                R.color.md_theme_error to R.color.md_theme_surface,
                R.color.text_white to R.color.state_attention
            )
        val bad = pairs.mapNotNull { (ink, paper) ->
            val ratio = ColorUtils.calculateContrast(color(ink), color(paper))
            if (ratio < 4.5) "${name(ink)} on ${name(paper)}: %.2f".format(ratio) else null
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun textsAreReadable() = checkAll()

    @Test
    @Config(qualifiers = "night")
    fun textsAreReadable_inTheDark() {
        assertTrue("the dark palette is in use", ColorUtils.calculateLuminance(color(R.color.md_theme_surface)) < 0.05)
        checkAll()
    }
}
