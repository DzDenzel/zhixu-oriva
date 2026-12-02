package com.oriva.app.brand

import androidx.compose.ui.graphics.toArgb
import com.oriva.design.InkPalettes
import com.oriva.design.ThemeMode
import com.oriva.design.ThemeStyle
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** BUG-103：启动底色 = 所选主题页面底色；墨序跟随系统不设启动主题。 */
class SplashThemeTest {
    private val xml = File("src/main/res/values-v31/oriva_splash_themes.xml").readText()

    private fun splashColor(styleName: String): Int {
        val m = Regex("""<style name="${Regex.escape(styleName)}"[^>]*>\s*<item name="android:windowSplashScreenBackground">#([0-9A-Fa-f]{6})</item>""").find(xml)
        assertNotNull("missing $styleName", m)
        return (0xFF000000.toInt()) or m!!.groupValues[1].toInt(16)
    }

    @Test fun splashBackgroundMatchesThemeGround() {
        val cases = listOf(
            "Theme.Oriva.Splash.InkLight" to InkPalettes.inkLight,
            "Theme.Oriva.Splash.InkDark" to InkPalettes.inkDark,
            "Theme.Oriva.Splash.Celadon" to InkPalettes.celadon,
            "Theme.Oriva.Splash.Dusk" to InkPalettes.dusk,
            "Theme.Oriva.Splash.Bauhaus" to InkPalettes.bauhaus,
            "Theme.Oriva.Splash.Atlas" to InkPalettes.atlas,
            "Theme.Oriva.Splash.Phosphor" to InkPalettes.phosphor,
        )
        cases.forEach { (name, palette) -> assertEquals(name, palette.ground.toArgb(), splashColor(name)) }
    }

    @Test fun everyChoiceHasAStyleExceptInkFollowingSystem() {
        assertNull(SplashThemeSync.styleFor(ThemeStyle.INK, ThemeMode.SYSTEM))
        ThemeMode.entries.filter { it != ThemeMode.SYSTEM }.forEach { assertNotNull(SplashThemeSync.styleFor(ThemeStyle.INK, it)) }
        ThemeStyle.entries.filter { it != ThemeStyle.INK }.forEach { style ->
            ThemeMode.entries.forEach { mode -> assertNotNull(SplashThemeSync.styleFor(style, mode)) }
        }
    }

    @Test fun keysDistinguishInkModesOnly() {
        assertEquals("ink-system", SplashThemeSync.keyFor(ThemeStyle.INK, ThemeMode.SYSTEM))
        assertEquals("ink-dark", SplashThemeSync.keyFor(ThemeStyle.INK, ThemeMode.DARK))
        assertEquals("atlas", SplashThemeSync.keyFor(ThemeStyle.ATLAS, ThemeMode.LIGHT))
        assertEquals("atlas", SplashThemeSync.keyFor(ThemeStyle.ATLAS, ThemeMode.DARK))
    }
}
