package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectTintTest {
    /** The same slots as iOS `Wave3Tests.testProjectTintMatchesAndroid`, so a project has one colour on both phones. */
    @Test fun slotsAreStableAndShared() {
        assertEquals(6, ProjectTint.slot("zedlink"))
        assertEquals(0, ProjectTint.slot("zed"))
        assertEquals(2, ProjectTint.slot("Без проекта"))
        assertEquals(2, ProjectTint.slot("m42cx-network"))
        assertEquals(ProjectTint.slot("zedlink"), ProjectTint.slot("  ZedLink "))
    }

    @Test fun projectKeyKeepsBareName() {
        assertEquals("zedlink", ProjectKey(host = "laptop", project = "zedlink", connection = "home").name)
        assertEquals("Без проекта", ProjectKey(host = "laptop", project = null).name)
    }
}
