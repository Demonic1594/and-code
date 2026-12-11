package com.yugahashimoto.andcode.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepoPromptsTest {
    @Test
    fun `the file name is the command and the file is the prompt`() {
        val prompt = RepoPrompts.parse(".andcode/prompts/review-pr.md", "Review PR $1 and list risks.\n")!!

        assertEquals("/review-pr", prompt.command)
        assertEquals("Review PR $1 and list risks.", prompt.text)
        assertEquals(".andcode/prompts/review-pr.md", prompt.source)
        assertTrue(prompt.isFromRepo)
        assertNull(prompt.description)
    }

    @Test
    fun `a leading front matter block gives the description and is not part of the prompt`() {
        val content = "---\ndescription: \"Review a pull request\"\nargument-hint: <number>\n---\nReview PR \$ARGUMENTS.\n"

        val prompt = RepoPrompts.parse(".andcode/prompts/review.md", content)!!

        assertEquals("Review a pull request", prompt.description)
        assertEquals("Review PR \$ARGUMENTS.", prompt.text)
    }

    @Test
    fun `windows line endings are read like unix ones`() {
        val prompt = RepoPrompts.parse(".andcode/prompts/a.md", "---\r\ndescription: d\r\n---\r\nline one\r\nline two\r\n")!!

        assertEquals("d", prompt.description)
        assertEquals("line one\nline two", prompt.text)
    }

    @Test
    fun `an unclosed block is kept as text`() {
        val prompt = RepoPrompts.parse(".andcode/prompts/a.md", "---\nnot front matter\n")!!

        assertEquals("---\nnot front matter", prompt.text)
        assertNull(prompt.description)
    }

    @Test
    fun `an empty prompt or a file that is not markdown gives nothing`() {
        assertNull(RepoPrompts.parse(".andcode/prompts/empty.md", "---\ndescription: x\n---\n\n"))
        assertNull(RepoPrompts.parse(".andcode/prompts/notes.txt", "hello"))
        assertNull(RepoPrompts.parse(".andcode/prompts/.hidden.md", "hello"))
        assertNull(RepoPrompts.parse(".andcode/prompts/!!.md", "hello"))
    }

    @Test
    fun `a name typed with spaces becomes a single command`() {
        assertEquals("/fix-issue", RepoPrompts.parse(".andcode/prompts/Fix Issue.md", "x")!!.command)
        assertEquals(".andcode/prompts/fix-issue.md", RepoPrompts.pathFor("Fix Issue"))
    }

    @Test
    fun `a file written for a device prompt reads back as the same prompt`() {
        val device = SavedPrompt("1", "Review", "Review \$1\n\nthen \$ARGUMENTS")

        val back = RepoPrompts.parse(RepoPrompts.pathFor(device.name), RepoPrompts.fileContent(device))!!

        assertEquals(device.command, back.command)
        assertEquals(device.text, back.text)
    }

    @Test
    fun `a prompt that starts with a rule line survives the round trip`() {
        val device = SavedPrompt("1", "rule", "---\nkeep this\n---\nand this")

        val back = RepoPrompts.parse(RepoPrompts.pathFor(device.name), RepoPrompts.fileContent(device))!!

        assertEquals(device.text, back.text)
        assertNull(back.description)
    }

    @Test
    fun `project prompts come first and win a name clash with the device's`() {
        val deviceReview = SavedPrompt("d1", "review", "device review")
        val deviceOther = SavedPrompt("d2", "other", "device other")
        val repoReview = RepoPrompts.parse(".andcode/prompts/review.md", "project review")!!

        val merged = RepoPrompts.merge(listOf(deviceReview, deviceOther), listOf(repoReview))

        assertEquals(listOf(repoReview, deviceOther), merged)
    }

    @Test
    fun `with no project prompts the device's are offered unchanged`() {
        val device = listOf(SavedPrompt("d1", "review", "x"))

        assertEquals(device, RepoPrompts.merge(device, emptyList()))
    }

    @Test
    fun `project fields are not written with the device's prompts`() {
        val encoded = SavedPromptCodec.encode(listOf(SavedPrompt("1", "a", "b")))

        assertFalse(encoded.contains("source"))
        assertEquals(listOf(SavedPrompt("1", "a", "b")), SavedPromptCodec.decode(encoded))
    }
}
