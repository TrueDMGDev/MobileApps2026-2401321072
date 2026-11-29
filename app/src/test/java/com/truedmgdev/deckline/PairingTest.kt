package com.truedmgdev.deckline

import com.google.gson.JsonParser
import com.truedmgdev.deckline.data.remote.EnrollmentFailure
import com.truedmgdev.deckline.data.remote.EnrollmentProblem
import com.truedmgdev.deckline.data.remote.PairingCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class PairingTest {
    // Deliberately nonoperational test data: not an enrollment issued by any agent.
    private val now = 1800000000000L
    private fun fixture() = """{"protocol":"deckline-pair","version":1,"agentId":"${"a".repeat(
        32
    )}","name":"Fixture","endpoints":[{"url":"https://127.0.0.1:8443/","label":"Direct","transport":"direct"}],"fingerprint":"${"F".repeat(
        64
    )}","sessionId":"${"s".repeat(
        22
    )}","secret":"${"x".repeat(43)}","expiresAt":${now + 120000}}"""
    private fun rejected(text: String, problem: EnrollmentProblem = EnrollmentProblem.FORMAT) {
        try {
            PairingCodec.parse(text, now)
            fail("invalid payload accepted")
        } catch (
            e: EnrollmentFailure
        ) {
            assertEquals(problem, e.problem)
        }
    }

    @Test fun strictVersionedPayloadHasNoNetworkSideEffects() {
        val q = PairingCodec.parse(fixture(), now)
        assertEquals("Fixture", q.name)
        assertEquals(listOf("https://127.0.0.1:8443/"), q.endpoints)
        assertEquals(now + 120000, q.expiresAt)
        rejected(fixture().replace("\"version\":1", "\"version\":3"), EnrollmentProblem.VERSION)
        rejected(
            fixture().replace((now + 120000).toString(), now.toString()),
            EnrollmentProblem.EXPIRED
        )
        rejected(fixture().replace((now + 120000).toString(), (now + 131000).toString()))
        rejected(fixture().dropLast(1) + ",\"version\":1}")
        rejected(fixture() + "{}")
        rejected("x".repeat(4097))
        rejected(fixture().replace("\"name\":\"Fixture\"", "\"name\":17"))
        rejected(fixture().replace("\"agentId\"", "\"command\""))
    }

    @Test fun arbitraryUrlsMalformedFieldsAndSecretsAreRejected() {
        for (value in listOf(
            "http://127.0.0.1:8443/",
            "https://user:password@example.com/",
            "https://example.com/?secret=x",
            "https://example.com/api/",
            "https://0.0.0.0/",
            "javascript:alert(1)",
            "https://example.com/#x"
        )) {
            val q = JsonParser.parseString(fixture()).asJsonObject
            q.getAsJsonArray("endpoints")[0].asJsonObject.addProperty("url", value)
            rejected(q.toString())
        }
        rejected(fixture().replace("\"direct\"", "\"relay\""))
        rejected(fixture().replace("x".repeat(43), "x".repeat(42)))
        rejected(fixture().replace("F".repeat(64), "f".repeat(64)))
        rejected(fixture().replace("\"label\":\"Direct\"", "\"label\":null"))
    }
}
