package com.hermes.agent.data.llm

import com.hermes.agent.domain.llm.LlmMessage
import com.hermes.agent.domain.llm.LlmProvider
import com.hermes.agent.domain.llm.LlmResponse
import com.hermes.agent.domain.llm.ProviderFallbackNotes
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class ProviderFallbackNoticeTest {
    private val messages = listOf(LlmMessage("user", "hello"))

    @Before @After
    fun reset() = ProviderHealth.clearAll()

    @Test
    fun `a rejected key is named in the note and the on-device model still answers`() = runTest {
        val nim = provider("NVIDIA NIM", "nemotron", onDevice = false)
        val local = provider("On-device model", "local-gguf", onDevice = true)
        coEvery { nim.complete(messages) } throws RuntimeException(
            """HTTP 403: {"status":403,"title":"Forbidden","detail":"Authorization failed"}""", httpError(403),
        )
        coEvery { local.complete(messages) } returns LlmResponse("hi", 1, "local-gguf")

        val notes = ProviderFallbackNotes()
        val chain = RoutedProviderChain(listOf(nim, local))
        val reply = withContext(notes) { chain.complete(messages) }

        assertEquals("hi", reply.content)
        assertEquals(
            "Note: NVIDIA NIM did not answer: its key was rejected (HTTP 403). The on-device model replied instead.",
            notes.sentence(chain.name, chain.isOnDevice),
        )
    }

    @Test
    fun `another cloud provider answering is named and a timeout reads as too slow`() = runTest {
        val slow = provider("Relay", "r", onDevice = false)
        val next = provider("Gemini", "g", onDevice = false)
        coEvery { slow.complete(messages) } throws IOException("Relay timed out after 30s")
        coEvery { next.complete(messages) } returns LlmResponse("ok", 1, "g")

        val notes = ProviderFallbackNotes()
        val chain = RoutedProviderChain(listOf(slow, next))
        withContext(notes) { chain.complete(messages) }

        assertEquals(
            "Note: Relay did not answer: it took too long to answer. Gemini replied instead.",
            notes.sentence(chain.name, chain.isOnDevice),
        )
    }

    @Test
    fun `no note when everything answers, and none for an on-device failure or a tool caller that declined`() = runTest {
        val cloud = provider("Gemini", "g", onDevice = false)
        coEvery { cloud.complete(messages) } returns LlmResponse("ok", 1, "g")
        val notes = ProviderFallbackNotes()
        val chain = RoutedProviderChain(listOf(cloud))
        withContext(notes) { chain.complete(messages) }
        assertNull(notes.sentence(chain.name, chain.isOnDevice))

        val caller = provider("On-device tool caller", "t", onDevice = true)
        val local = provider("On-device model", "l", onDevice = true)
        coEvery { caller.complete(messages) } throws ToolCallerAbstained("no call")
        coEvery { local.complete(messages) } returns LlmResponse("ok", 1, "l")
        val notes2 = ProviderFallbackNotes()
        withContext(notes2) { RoutedProviderChain(listOf(caller, local)).complete(messages) }
        assertTrue(notes2.isEmpty())
    }

    @Test
    fun `a rejected key is flagged for Providers and cleared when the provider answers`() = runTest {
        val nim = provider("NVIDIA NIM", "nemotron", onDevice = false)
        val local = provider("On-device model", "local-gguf", onDevice = true)
        coEvery { nim.complete(messages) } throws RuntimeException("HTTP 401: {\"detail\":\"Authentication failed\"}", httpError(401))
        coEvery { local.complete(messages) } returns LlmResponse("hi", 1, "local-gguf")
        RoutedProviderChain(listOf(nim, local)).complete(messages)

        val flagged = ProviderHealth.keyProblems.value["NVIDIA NIM"]
        assertTrue(flagged!!.keyNeedsChecking)
        assertTrue(flagged.settingsHint().startsWith("Key needs checking"))
        assertTrue(flagged.settingsHint().contains("Authentication failed"))

        coEvery { nim.complete(messages) } returns LlmResponse("back", 1, "nemotron")
        RoutedProviderChain(listOf(nim, local)).complete(messages)
        assertFalse(ProviderHealth.keyProblems.value.containsKey("NVIDIA NIM"))
    }

    @Test
    fun `other failures are described but are not key problems`() {
        assertEquals(ProviderFailure.Kind.OUT_OF_CREDIT, ProviderFailure.of(httpError(402)).kind)
        assertEquals(ProviderFailure.Kind.RATE_LIMITED, ProviderFailure.of(httpError(429)).kind)
        assertEquals(ProviderFailure.Kind.SERVER_ERROR, ProviderFailure.of(httpError(503)).kind)
        assertFalse(ProviderFailure.of(httpError(429)).keyNeedsChecking)
        assertEquals(ProviderFailure.Kind.UNREACHABLE, ProviderFailure.of(IOException("Unable to resolve host")).kind)
    }

    @Test
    fun `the server's explanation is kept short and never carries a key`() {
        val f = ProviderFailure.of(
            RuntimeException("""HTTP 403: {"detail":"Invalid key nvapi-AbCdEf123456789 for this function"}""", httpError(403)),
        )
        assertEquals("Invalid key <key> for this function", f.serverDetail)
    }

    private fun provider(providerName: String, modelId: String, onDevice: Boolean): LlmProvider =
        mockk(relaxed = true) {
            every { name } returns providerName
            every { model } returns modelId
            every { isOnDevice } returns onDevice
            coEvery { isAvailable() } returns true
        }

    private fun httpError(code: Int) = HttpException(
        Response.error<Any>(code, "{}".toResponseBody("application/json".toMediaType())),
    )
}
