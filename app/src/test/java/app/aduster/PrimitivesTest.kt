package app.aduster

import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Constraints
import app.aduster.ui.common.InputKind
import app.aduster.ui.common.fitScale
import app.aduster.ui.common.indeterminateSpan
import app.aduster.ui.common.stackValue
import app.aduster.ui.common.valueRoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimitivesTest {
    /** With animations off, the indeterminate bar sits statically across the middle of the track. */
    @Test
    fun busyBarShowsWithAnimationsOff() {
        val still = indeterminateSpan(-0.35f, moving = false)
        assertTrue(still.endInclusive - still.start > 0.2f)
        val start = indeterminateSpan(-0.35f, moving = true)
        assertEquals("moving, the sweep starts off the track", 0f, start.endInclusive - start.start, 0f)
        val mid = indeterminateSpan(0.5f, moving = true)
        assertEquals(0.35f, mid.endInclusive - mid.start, 1e-6f)
    }

    /** Addresses and searches disable autocorrect and capitals; each field sets its IME action. */
    @Test
    fun fieldsTakeTheKeyboardOfWhatTheyHold() {
        val address = InputKind.ADDRESS.keyboard
        assertEquals(KeyboardType.Uri, address.keyboardType)
        assertFalse(address.autoCorrectEnabled == true)
        assertEquals(KeyboardCapitalization.None, address.capitalization)
        assertEquals(ImeAction.Done, address.imeAction)
        val search = InputKind.SEARCH.keyboard
        assertFalse(search.autoCorrectEnabled == true)
        assertEquals(ImeAction.Search, search.imeAction)
        assertEquals(KeyboardCapitalization.Sentences, InputKind.NAME.keyboard.capitalization)
    }

    /** Rapid taps never stack duplicate sub-screens, and unknown saved names fall back safely. */
    @Test
    fun navigationDeduplicatesSubScreensAndRestoresSafely() {
        val base = app.aduster.ui.Nav(app.aduster.ui.Tab.SETTINGS)
        val opened = app.aduster.ui.openSub(base, app.aduster.ui.Sub.HTTPS)
        assertEquals(listOf(app.aduster.ui.Sub.HTTPS), opened.stack)
        assertEquals(opened, app.aduster.ui.openSub(opened, app.aduster.ui.Sub.HTTPS))
        assertEquals(opened, app.aduster.ui.openSub(opened, app.aduster.ui.Sub.APPS))
        assertEquals(app.aduster.ui.Nav(app.aduster.ui.Tab.HOME), app.aduster.ui.restoreNav(listOf("OLD_TAB", "OLD_SUB")))
        assertEquals(opened, app.aduster.ui.restoreNav(listOf("SETTINGS", "HTTPS", "APPS")))
    }

    /** Frame 1 uses the remembered window theme until DataStore answers, so Light installs never flash Dark. */
    @Test
    fun initialThemeFollowsWindowPreferenceUntilRead() {
        assertEquals(app.aduster.settings.ThemeMode.LIGHT, app.aduster.ui.theme.initialTheme(read = false, stored = app.aduster.settings.ThemeMode.DARK, lightWindow = true))
        assertEquals(app.aduster.settings.ThemeMode.DARK, app.aduster.ui.theme.initialTheme(read = false, stored = app.aduster.settings.ThemeMode.LIGHT, lightWindow = false))
        assertEquals(app.aduster.settings.ThemeMode.SYSTEM, app.aduster.ui.theme.initialTheme(read = true, stored = app.aduster.settings.ThemeMode.SYSTEM, lightWindow = true))
    }

    /** Long row values stack under their title when room is tight or font scale exceeds 150%. */
    @Test
    fun longValuesStackUnderTheirTitle() {
        assertFalse(stackValue(valuePx = 100, limitPx = 170, fontScale = 1f))
        assertTrue(stackValue(valuePx = 190, limitPx = 170, fontScale = 1f))
        assertTrue(stackValue(valuePx = 100, limitPx = 170, fontScale = 2f))
        assertEquals(100, valueRoom(rowPx = 400, titlePx = 200, otherPx = 100, capPx = 170))
        assertEquals(170, valueRoom(rowPx = 0, titlePx = 200, otherPx = 100, capPx = 170))
    }

    /** Large counts shrink to fit their container width instead of clipping on narrow screens. */
    @Test
    fun heroNumberShrinksToFit() {
        assertEquals(1f, fitScale(textPx = 200, maxPx = 300))
        assertEquals(0.5f, fitScale(textPx = 600, maxPx = 300))
        assertEquals(1f, fitScale(textPx = 600, maxPx = Constraints.Infinity))
    }

    /** Sites and Fix a site normalize internationalized domains identically. */
    @Test
    fun siteHostOrIdnNormalizesNonAsciiDomains() {
        assertEquals("xn--mnchen-3ya.de", app.aduster.filters.UserRules.siteHostOrIdn("https://m\u00fcnchen.de/path"))
        assertEquals("example.com", app.aduster.filters.UserRules.siteHostOrIdn("example.com"))
        assertEquals(null, app.aduster.filters.UserRules.siteHostOrIdn("not a site"))
    }

    /** Shared never-decrypt list helpers deduplicate and remove case-insensitively. */
    @Test
    fun neverDecryptListHelpersDeduplicateCaseInsensitively() {
        assertEquals("bank.example\nshop.example", app.aduster.https.HttpsConfig.withNeverDecrypt("bank.example", "shop.example"))
        assertEquals("bank.example", app.aduster.https.HttpsConfig.withNeverDecrypt("bank.example", "BANK.example"))
        assertEquals("bank.example", app.aduster.https.HttpsConfig.withoutNeverDecrypt("bank.example\nShop.example", "shop.example"))
    }
}
