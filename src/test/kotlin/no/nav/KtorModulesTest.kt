package no.nav

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Paths
import no.nav.config.ApplikasjonsConfig
import no.nav.datastore.FakeDatastore
import no.nav.github.FakeGitHub
import no.nav.github.withCapturedLogs
import no.nav.metrics.TPTMetrics
import no.nav.tpt.FakeTptBackend
import no.nav.whodis.FakeWhodis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KtorModulesTest {

    @Test
    fun `operational endpoints remain available independently of GitHub`() = testApplication {
        withCapturedLogs("io.micrometer.prometheusmetrics.PrometheusMeterRegistry") { events ->
            TPTMetrics.webhookReceived()
            application {
                businessModule(FakeGitHub(), FakeDatastore(),
                    FakeTptBackend(), FakeWhodis(), ApplikasjonsConfig(githubWebhookSecret = "dummy", githubOrganization = "navikt"))
                naisModule()
            }

            listOf(
                "/internal/isAlive",
                "/internal/isReady",
                "/internal/metrics",
            ).forEach { path ->
                assertEquals(HttpStatusCode.OK, client.get(path).status)
            }

            val scrape = client.get("/internal/metrics").bodyAsText()
            assertTrue(scrape.contains("webhooks_received_total"))
            val timers = TPTMetrics.registry.find("ktor.http.server.requests").timers()
            assertFalse(timers.isEmpty())
            timers.forEach { timer ->
                assertEquals(
                    listOf(0.5, 0.9, 0.95, 0.99),
                    timer.takeSnapshot().percentileValues().map { it.percentile() },
                )
            }
            assertFalse(events.any {
                it.message.formattedMessage.contains("A MeterFilter is being configured after a Meter")
            })
        }
    }

    @Test
    fun `GH webhooks must have mac auth present in header`() = testApplication {
        application {
            businessModule(FakeGitHub(), FakeDatastore(),
                FakeTptBackend(), FakeWhodis(), ApplikasjonsConfig(githubWebhookSecret = "dummy", githubOrganization = "navikt"))
        }
        val response = client.post("/webhook/github")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `Correct signature grants access to webhook endpoint`() = testApplication {
        application {
            businessModule(FakeGitHub(), FakeDatastore(),
                FakeTptBackend(), FakeWhodis(), ApplikasjonsConfig(githubWebhookSecret = "dummy", githubOrganization = "navikt"))
        }
        val path = Paths.get("src/test/resources/github_push_webhook.json")
        val requestBody = Files.readString(path)
        val response = client.post("/webhook/github") {
            contentType(ContentType.Application.Json)
            setBody(requestBody)
            // Signature calculated using the explicitly configured test secret.
            header("X-Hub-Signature-256", "sha256=468d95ef1e0ef6b498a78f0b46a3485c65bcc115c136f18a045aa6433bcf313e")
        }
        assertEquals(HttpStatusCode.Accepted, response.status)
    }

    @Test
    fun `Incorrect signature is denied by webhook endpoint`() = testApplication {
        application {
            businessModule(FakeGitHub(), FakeDatastore(), FakeTptBackend(), FakeWhodis(), ApplikasjonsConfig(githubWebhookSecret = "dummy", githubOrganization = "navikt"))
        }
        val path = Paths.get("src/test/resources/github_push_webhook.json")
        val requestBody = Files.readString(path)
        val response = client.post("/webhook/github") {
            contentType(ContentType.Application.Json)
            setBody(requestBody)
            header("X-Hub-Signature-256", "sha256=568d75ef1e0ef6b498c78f0b46a3484c65bcc115c136f18a045aa6433bcf313e")
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `filterForLog - control characters are stripped`() {
        val cleaned = "abcde\t\r\n".filterForLog()
        assertEquals("abcde", cleaned)
    }

    @Test
    fun `filterForLog - strings beyond 50 chars are trimmed`() {
        val expected = buildString { repeat(50) { append('a') } }
        val actual = buildString { repeat(51) { append('a') } }.filterForLog()
        assertEquals(expected, actual)
    }
}
