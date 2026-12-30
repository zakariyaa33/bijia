package cn.bijia.app.ai

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ModelCatalogTest {
    private val direct = "https://api.openai.com/v1/responses"
    private fun page(vararg names: String) = json("data" to JSONArray(names.map { json("id" to it) }))

    @Test fun parsesLegacyListsWithoutHidingSpecializedOrCustomIds() = runBlocking {
        val ids = ModelCatalog.load("sk-example", direct) {
            assertEquals("https://api.openai.com/v1/models", it.toString())
            page("whisper-1", "gpt-5.4", "ft:gpt-4.1:user::123", "gpt-5.4-mini", "gpt-5.4",
                "gpt-5.4-mini-2026-03-17", "", "gpt-4o", "future-model")
        }
        assertEquals(listOf("gpt-5.4-mini", "gpt-5.4-mini-2026-03-17", "gpt-5.4", "gpt-4o",
            "ft:gpt-4.1:user::123", "future-model", "whisper-1"), ids)
        assertTrue(ModelCatalog.load("example", direct) { page() }.isEmpty())
    }

    @Test fun paginationNeverTreatsReturnedValuesAsRedirects() = runBlocking {
        val requests = mutableListOf<String>()
        val ids = ModelCatalog.load("example", "https://relay.example:8443/prefix/v1/responses/") {
            requests.add(it.toString())
            if (requests.size == 1)
                page("one").put("has_more", true).put("last_id", "ft:one&other=2")
                    .put("next", "https://example.invalid/")
            else page("one", "two").put("has_more", false)
        }
        assertEquals(listOf("one", "two"), ids)
        assertEquals(listOf("https://relay.example:8443/prefix/v1/models",
            "https://relay.example:8443/prefix/v1/models?after=ft%3Aone%26other%3D2"), requests)
    }

    @Test fun preventCredentialsGoingToUnexpectedEndpoints() {
        val bad = listOf("http://relay.example/responses", "https://relay.example/responses?a=b",
            "https://relay.example/v1/../responses", "https://relay.example/not-responses",
            "https://relay.example/v1/responses#fragment", "https://relay.example:70000/v1/responses",
            "https://api.openai.com@relay.example/v1/responses")
        for (url in bad) assertThrows(IOException::class.java) {
            runBlocking { ModelCatalog.load("example", url) { error("Request should not run") } }
        }
        assertThrows(IOException::class.java) {
            runBlocking { ModelCatalog.load("sk-example", "https://relay.example/responses") { error("unexpected") } }
        }
        assertThrows(IOException::class.java) {
            runBlocking { ModelCatalog.load("invalid\nheader", direct) { error("unexpected") } }
        }
    }

    @Test fun missingPageOrRepeatedCursorFailsInsteadOfReturningPartialCatalog() {
        for (reply in listOf(json("error" to "invalid"), page("one").put("has_more", true),
                page("one").put("has_more", true).put("last_id", "one"), page("one").put("has_more", "true"))) {
            assertThrows(IOException::class.java) {
                runBlocking { ModelCatalog.load("example", direct) { reply } }
            }
        }
        assertTrue(ModelCatalog.failure(302).message!!.contains("跳转"))
        assertTrue(ModelCatalog.failure(401).message!!.contains("密钥"))
        assertTrue(ModelCatalog.failure(403).message!!.contains("权限"))
        assertTrue(ModelCatalog.failure(429).message!!.contains("频繁"))
    }
}
