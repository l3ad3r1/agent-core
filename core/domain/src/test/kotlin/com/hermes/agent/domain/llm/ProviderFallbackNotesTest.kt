package com.hermes.agent.domain.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderFallbackNotesTest {
    @Test
    fun `nothing skipped gives no line`() {
        assertNull(ProviderFallbackNotes().sentence("Gemini", answeredOnDevice = false))
    }

    @Test
    fun `a provider tried again in the same turn is one line`() {
        val notes = ProviderFallbackNotes()
        notes.record("NVIDIA NIM", "its key was rejected (HTTP 403)")
        notes.record("NVIDIA NIM", "its key was rejected (HTTP 403)")
        assertEquals(
            "Note: NVIDIA NIM did not answer: its key was rejected (HTTP 403). The on-device model replied instead.",
            notes.sentence("On-device model", answeredOnDevice = true),
        )
    }

    @Test
    fun `no line when the skipped provider is the one that answered in the end`() {
        val notes = ProviderFallbackNotes()
        notes.record("Relay", "it took too long to answer")
        assertNull(notes.sentence("Relay", answeredOnDevice = false))
    }

    @Test
    fun `two skipped providers are both named`() {
        val notes = ProviderFallbackNotes()
        notes.record("NVIDIA NIM", "its key was rejected (HTTP 403)")
        notes.record("Relay", "it could not be reached")
        assertEquals(
            "Note: NVIDIA NIM did not answer: its key was rejected (HTTP 403); Relay did not answer: it could not be reached. The on-device model replied instead.",
            notes.sentence("On-device model", answeredOnDevice = true),
        )
    }

    @Test
    fun `the note is stripped from what goes back to the model but the reply is kept whole`() {
        val notes = ProviderFallbackNotes()
        notes.record("NVIDIA NIM", "its key was rejected (HTTP 403)")
        val sentence = notes.sentence("On-device model", answeredOnDevice = true)!!
        val shown = ProviderFallbackNotes.attach("Paris is the capital.", sentence)
        assertEquals("Paris is the capital.\n\n_${sentence}_", shown)
        assertEquals("Paris is the capital.", ProviderFallbackNotes.strip(shown))
    }

    @Test
    fun `strip leaves ordinary text and other italics alone`() {
        val plain = "Use snake_case_names.\n\n_Note: remember to save_"
        assertEquals(plain, ProviderFallbackNotes.strip(plain))
        assertEquals("", ProviderFallbackNotes.strip(""))
    }
}
