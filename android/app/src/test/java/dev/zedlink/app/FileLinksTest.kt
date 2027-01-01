package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/** Port of `FileLinksTests.swift`. */
class FileLinksTest {
    @Test fun pathsAreFoundInProseButNotInWebAddresses() {
        val text = "компьютер: /prj/app/media/2.5/preview-desktop.png\nтелефон: там же, preview-mobile.png. " +
            "See src/main.rs:12, https://example.com/a.png and dev.to/restoapp, version 2.5."
        assertEquals(listOf("/prj/app/media/2.5/preview-desktop.png", "preview-mobile.png", "src/main.rs"), FileLinks.paths(text).map { it.first })
    }

    @Test fun bareNameIsLookedUpNextToTheAbsolutePath() {
        val message = "/prj/app/media/desktop.png and mobile.png"
        assertEquals(listOf("/prj/app/media/mobile.png", "mobile.png"), FileLinks.file("mobile.png", message).candidates)
        assertEquals(listOf("/prj/app/media/desktop.png"), FileLinks.file("/prj/app/media/desktop.png", message).candidates)
        assertEquals(listOf("~/deck.pdf"), FileLinks.file("~/deck.pdf", message).candidates)
    }

    @Test fun linksResolveToPathsAndWebLinksAreLeftToTheSystem() {
        for ((link, path) in listOf("src/main.rs#L3" to "src/main.rs", "main.rs:12" to "main.rs", "./a/b.png" to "a/b.png",
                "file:///prj/a%20b.png" to "/prj/a b.png",
                "sandbox:/mnt/data/a%20b.pdf" to "/mnt/data/a b.pdf", "sandbox:///mnt/data/a.zip" to "/mnt/data/a.zip",
                ".zlink/deck.pdf" to ".zlink/deck.pdf", "~/deck.pdf" to "~/deck.pdf")) {
            assertEquals(link, path, FileLinks.path(link))
        }
        assertNull(FileLinks.path("https://example.com/a.png"))
        assertEquals("/prj/медиа/a.png", FileLinks.path(FileLinks.url("/prj/медиа/a.png")!!))
    }

    @Test fun sandboxLinksSurviveMarkdown() {
        val linked = FileLinks.linked(inlineMarkdown("[Презентация](sandbox:/mnt/data/deck.pdf)"))
        val links = linked.getStringAnnotations(FileLinks.TAG, 0, linked.length).map { it.item }
        assertEquals(listOf("/mnt/data/deck.pdf"), links.mapNotNull(FileLinks::path))
    }

    @Test fun renderedTextGetsFileLinks() {
        val linked = FileLinks.linked(inlineMarkdown("Открой `/prj/app/a.png` или [сайт](https://example.com)"))
        val links = linked.getStringAnnotations(FileLinks.TAG, 0, linked.length).map { it.item }
        assertEquals(listOf("/prj/app/a.png"), links.mapNotNull(FileLinks::path))
        assertEquals(2, links.size)
    }

    @Test fun documentsAreShownAsFiles() {
        assertTrue(FileLinks.isDocument("a/b.PDF"))
        assertTrue(FileLinks.isImage("shot.jpeg"))
        assertFalse(FileLinks.isDocument("main.rs"))
        assertEquals("b.png", LinkedFile(listOf("/x/a.png", "/y/b.png")).name)
    }
}
