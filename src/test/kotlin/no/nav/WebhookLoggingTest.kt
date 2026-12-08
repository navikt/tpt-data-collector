package no.nav

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.util.logging.KtorSimpleLogger
import java.net.Socket
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.nav.checks.CheckResultsForRepo
import no.nav.config.ApplikasjonsConfig
import no.nav.datastore.FakeDatastore
import no.nav.github.FakeGitHub
import no.nav.github.withCapturedLogs
import no.nav.tpt.FakeTptBackend
import no.nav.whodis.FakeWhodis
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.LogEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebhookLoggingTest {
    private val loggerName = "no.nav.WebhookLoggingTest"
    private val deliveryId = "12345678-1234-1234-1234-123456789abc"
    private val webhookBody = """
        {"ref":"refs/heads/main","after":"commit","repository":{
        "id":1,"name":"repo","full_name":"navikt/repo","master_branch":"main"},"commits":[]}
    """.trimIndent()

    @Test
    fun `malformed paths return bad request without hiding unexpected failures`() = runBlocking {
        val applicationLogger = "io.ktor.server.Application"
        val accessLogEvents = Channel<LogEvent>(Channel.UNLIMITED)
        val unexpectedFailure = IllegalStateException("Synthetic request failure")
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            businessModule(
                FakeGitHub(), FakeDatastore(), FakeTptBackend(), FakeWhodis(),
                ApplikasjonsConfig(githubWebhookSecret = "dummy", githubOrganization = "navikt"),
            )
            routing {
                get("/logging-test/error") { throw unexpectedFailure }
            }
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            withCapturedLogs(applicationLogger, onEvent = { event ->
                if (event.loggerName == applicationLogger &&
                    (event.message.formattedMessage.contains("GET - /webhook/github/") ||
                        event.message.formattedMessage.contains("GET - /logging-test/error"))) {
                    accessLogEvents.trySend(event)
                }
            }) { events ->
                val requests = listOf(
                    "/webhook/github/MicroStrategy/servlet/mstrWebAdmin/" to HttpStatusCode.NotFound,
                    "/webhook/github/setup/setup-s/%u002e%u002e/%u002e%u002e/log.jsp" to HttpStatusCode.BadRequest,
                    "/logging-test/error" to HttpStatusCode.InternalServerError,
                )
                requests.forEach { (path, expectedStatus) ->
                    val status = Socket("127.0.0.1", port).use { socket ->
                        socket.soTimeout = 10000
                        socket.getOutputStream().write(
                            "GET $path HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray()
                        )
                        socket.getOutputStream().flush()
                        socket.getInputStream().bufferedReader().use { reader ->
                            val response = reader.readText()
                            response.lineSequence().first().split(" ")[1].toInt()
                        }
                    }
                    assertEquals(expectedStatus.value, status, path)
                }
                val accessLogs = withTimeout(10.seconds) {
                    List(requests.size) { accessLogEvents.receive() }
                }
                requests.forEach { (path, status) ->
                    assertTrue(accessLogs.any {
                        it.level == Level.INFO &&
                            it.message.formattedMessage.contains("${status.value}") &&
                            it.message.formattedMessage.contains(path)
                    })
                }
                val failure = events.single { it.message.formattedMessage == "HTTP request failed" }
                assertEquals(Level.ERROR, failure.level)
                assertEquals(unexpectedFailure.javaClass, failure.thrown?.javaClass)
                assertEquals(unexpectedFailure.message, failure.thrown?.message)
                assertEquals("/logging-test/error", failure.contextData.getValue<String>("path"))
                assertFalse(events.any {
                    it.level == Level.ERROR && it.contextData.getValue<String>("path") == requests[1].first
                })
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    @Test
    fun `webhook decisions and check summaries retain delivery correlation`() = testApplication {
        val received = CompletableDeferred<CheckResultsForRepo>()
        val backend = object : FakeTptBackend() {
            override suspend fun sendCheckResults(results: CheckResultsForRepo): Boolean {
                received.complete(results)
                return true
            }
        }
        environment { log = KtorSimpleLogger(loggerName) }
        application {
            businessModule(
                FakeGitHub(), FakeDatastore(), backend, FakeWhodis(),
                ApplikasjonsConfig(githubWebhookSecret = "dummy", githubOrganization = "navikt"),
            )
        }

        withCapturedLogs(loggerName) { events ->
            val response = client.post("/webhook/github") {
                setBody(webhookBody)
                header("X-Hub-Signature-256", signature(webhookBody))
                header("X-GitHub-Delivery", deliveryId)
            }

            assertEquals(HttpStatusCode.Accepted, response.status)
            withTimeout(10.seconds) { received.await() }
            val decision = events.single { it.message.formattedMessage == "GitHub webhook accepted" }
            assertEquals(Level.INFO, decision.level)
            assertEquals("github_webhook", decision.contextData.getValue<String>("operation"))
            assertEquals("scheduled", decision.contextData.getValue<String>("outcome"))
            assertEquals("refs/heads/main", decision.contextData.getValue<String>("ref"))
            assertFalse(decision.contextData.containsKey("reason"))
            val summary = events.single { it.message.formattedMessage == "Repository checks finished" }
            listOf(decision, summary).forEach { event ->
                assertEquals("navikt/repo", event.contextData.getValue<String>("repository"))
                assertEquals(deliveryId, event.contextData.getValue<String>("delivery_id"))
            }
        }
    }

    @Test
    fun `only accepted webhook access logs are suppressed`() = testApplication {
        val received = CompletableDeferred<CheckResultsForRepo>()
        val backend = object : FakeTptBackend() {
            override suspend fun sendCheckResults(results: CheckResultsForRepo): Boolean {
                received.complete(results)
                return true
            }
        }
        val accessLogEvents = Channel<LogEvent>(Channel.UNLIMITED)
        environment { log = KtorSimpleLogger(loggerName) }
        application {
            businessModule(
                FakeGitHub(), FakeDatastore(), backend, FakeWhodis(),
                ApplikasjonsConfig(githubWebhookSecret = "dummy", githubOrganization = "navikt"),
            )
            routing {
                post("/logging-test/accepted") { call.respond(HttpStatusCode.Accepted) }
                get("/logging-test/error") { error("Synthetic request failure") }
            }
        }

        withCapturedLogs(loggerName, onEvent = { event ->
            if (event.loggerName == loggerName &&
                (event.message.formattedMessage.contains("/webhook/github") ||
                    event.message.formattedMessage.contains("/logging-test/"))) {
                accessLogEvents.trySend(event)
            }
        }) { events ->
            assertEquals(HttpStatusCode.Accepted, client.post("/webhook/github") {
                setBody(webhookBody)
                header("X-Hub-Signature-256", signature(webhookBody))
            }.status)
            withTimeout(10.seconds) { received.await() }
            assertEquals(HttpStatusCode.Unauthorized, client.post("/webhook/github") {
                setBody(webhookBody)
            }.status)
            assertEquals(HttpStatusCode.Forbidden, client.post("/webhook/github") {
                setBody(webhookBody)
                header("X-Hub-Signature-256", "sha256=invalid")
            }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post("/webhook/github") {
                setBody("not json")
                header("X-Hub-Signature-256", signature("not json"))
            }.status)
            assertEquals(HttpStatusCode.Accepted, client.post("/logging-test/accepted").status)
            assertEquals(HttpStatusCode.InternalServerError, client.get("/logging-test/error").status)
            val accessLogs = withTimeout(10.seconds) {
                List(5) { accessLogEvents.receive().message.formattedMessage }
            }

            assertFalse(events.any {
                it.loggerName == loggerName &&
                    it.message.formattedMessage.contains("202") &&
                    it.message.formattedMessage.contains("/webhook/github")
            })
            assertEquals(1, accessLogs.count { it.contains("403") && it.contains("/webhook/github") })
            assertTrue(accessLogs.any { it.contains("400") && it.contains("/webhook/github") })
            assertTrue(accessLogs.any { it.contains("202") && it.contains("/logging-test/accepted") })
            assertTrue(accessLogs.any { it.contains("500") && it.contains("/logging-test/error") })
        }
    }

    @Test
    fun `uncaught webhook background failures retain delivery correlation`() = testApplication {
        val failure = IllegalStateException("Synthetic callback failure")
        val loggedFailure = CompletableDeferred<LogEvent>()
        val backend = object : FakeTptBackend() {
            override suspend fun sendCheckResults(results: CheckResultsForRepo): Boolean = throw failure
        }
        environment { log = KtorSimpleLogger(loggerName) }
        application {
            businessModule(
                FakeGitHub(), FakeDatastore(), backend, FakeWhodis(),
                ApplikasjonsConfig(githubWebhookSecret = "dummy", githubOrganization = "navikt"),
            )
        }

        withCapturedLogs(loggerName, onEvent = { event ->
            if (event.loggerName == loggerName && event.message.formattedMessage == "Background job failed") {
                loggedFailure.complete(event)
            }
        }) {
            assertEquals(HttpStatusCode.Accepted, client.post("/webhook/github") {
                setBody(webhookBody)
                header("X-Hub-Signature-256", signature(webhookBody))
                header("X-GitHub-Delivery", deliveryId)
            }.status)

            val event = withTimeout(10.seconds) { loggedFailure.await() }
            assertEquals(Level.ERROR, event.level)
            assertSame(failure, event.thrown)
            assertEquals("github_webhook", event.contextData.getValue<String>("operation"))
            assertEquals("navikt/repo", event.contextData.getValue<String>("repository"))
            assertEquals(deliveryId, event.contextData.getValue<String>("delivery_id"))
        }
    }

    private fun signature(body: String): String =
        "sha256=" + Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec("dummy".toByteArray(), "HmacSHA256"))
        }.doFinal(body.toByteArray()).joinToString("") { "%02x".format(it) }
}
