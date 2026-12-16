package app.aduster

import androidx.compose.ui.graphics.vector.VectorPath
import app.aduster.ui.Tab
import app.aduster.ui.theme.AdIcons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IconsTest {
    /** Every shipped icon sits on the 24-unit grid and draws non-empty paths. */
    @Test
    fun everyIconUsesThe24UnitGrid() {
        assertTrue(AdIcons.all.isNotEmpty())
        for ((name, icon) in AdIcons.all) {
            assertEquals(name, 24f, icon.viewportWidth)
            assertEquals(name, 24f, icon.viewportHeight)
            val paths = (0 until icon.root.size).map { icon.root[it] as VectorPath }
            assertTrue("$name draws something", paths.isNotEmpty() && paths.all { it.pathData.size >= 2 })
        }
        assertEquals(1, AdIcons.Home.root.size)
        assertEquals(1.8f, (AdIcons.Home.root[0] as VectorPath).strokeLineWidth)
        assertEquals(3, AdIcons.LogoBody.root.size)
        assertEquals(1, AdIcons.LogoBar.root.size)
    }

    /** Icons that point along the reading direction flip in right-to-left languages; the rest do not. */
    @Test
    fun directionalIconsMirror() {
        val mirrored = AdIcons.all.filterValues { it.autoMirror }.keys
        assertEquals(setOf("back", "chevron", "log", "apps"), mirrored)
    }

    /** Active bottom-bar tab icons draw the same geometry with a heavier stroke. */
    @Test
    fun activeTabIconIsHeavier() {
        for (t in Tab.entries) {
            val on = (0 until t.activeIcon.root.size).map { (t.activeIcon.root[it] as VectorPath).strokeLineWidth }
            val off = (0 until t.icon.root.size).map { (t.icon.root[it] as VectorPath).strokeLineWidth }
            assertEquals(t.name, off.size, on.size)
            assertTrue(t.name, on.zip(off).all { (a, b) -> a > b })
        }
    }
}
