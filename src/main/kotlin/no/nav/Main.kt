package no.nav

import com.auth0.jwk.JwkProviderBuilder
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpStatusCode.Companion.InternalServerError
import io.ktor.http.HttpStatusCode.Companion.OK
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.engine.embeddedServer
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.request.userAgent
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.logging.Log4j2Metrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.core.instrument.binder.system.UptimeMetrics
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import no.nav.checks.Checks
import no.nav.config.ApplikasjonsConfig
import no.nav.datastore.Datastore
import no.nav.datastore.Neo4jDatastore
import no.nav.github.GitHub
import no.nav.github.GitHubCollectHandler
import no.nav.github.GitHubCollectRequest
import no.nav.github.GithubWebhookHandler
import no.nav.github.RealGitHub
import no.nav.github.validateDeliveryId
import no.nav.logging.logFailure
import no.nav.metrics.TPTMetrics
import no.nav.tpt.TexasTokenProvider
import no.nav.tpt.TptBackend
import no.nav.tpt.TptBackendClient
import no.nav.tpt.TptRequestHandler
import no.nav.whodis.RealWhodis
import no.nav.whodis.Whodis
import org.neo4j.driver.AuthTokens
import org.neo4j.driver.GraphDatabase
import org.slf4j.event.Level

fun main() {
    val config = ApplikasjonsConfig()
    embeddedServer(Netty, port = 8080) {
        val httpClient = HttpClient(CIO) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 2.seconds.inWholeMilliseconds
                requestTimeoutMillis = 5.seconds.inWholeMilliseconds
            }
            expectSuccess = true
        }
        val gitHub =
            RealGitHub(httpClient, config.githubAppId, config.githubAppInstallationId, config.githubAppPrivateKey, config.githubOrganization)

        val neoDriver = GraphDatabase.driver(config.neo4jUri, AuthTokens.basic(config.neo4jUser, config.neo4Password))
        neoDriver.verifyConnectivity()
        val dataStore = Neo4jDatastore(neoDriver)

        val tptBackend = TptBackendClient(
            httpClient,
            config.tptBackendUrl,
            TexasTokenProvider(httpClient, config.naisTokenEndpoint, config.tptBackendTarget),
        )

        val whodis = RealWhodis(httpClient, config.whodisUrl)

        businessModule(gitHub, dataStore, tptBackend, whodis, config)
        naisModule()
    }.start(wait = true)
}

fun Application.businessModule(gitHub: GitHub,
                               datastore: Datastore,
                               tptBackend: TptBackend,
                               whodis: Whodis,
                               config: ApplikasjonsConfig) {
    val checks = Checks(gitHub, datastore)
    val githubWebhookHandler = GithubWebhookHandler(checks, tptBackend, whodis, config.githubOrganization)
    val tptRequestHandler = TptRequestHandler(gitHub, checks, tptBackend)
    val gitHubCollectHandler = GitHubCollectHandler(gitHub, whodis, tptBackend)
    val teamSlugPattern = Regex("^[a-z0-9][a-z0-9-]*$")

    install(Authentication) {
        val jwkProvider = JwkProviderBuilder(URI(config.openIdJwksUri).toURL())
            .cached(10, 24, TimeUnit.HOURS)
            .rateLimited(20, 1, TimeUnit.MINUTES)
            .build()
        jwt("client-credentials-tpt") {
            realm = "tpt-data-collector"
            verifier(jwkProvider, config.openIdIssuer) {
                withAudience(config.openIdAudience)
            }
            validate { credentials ->
                JWTPrincipal(credentials.payload)
            }
        }
    }

    install(CallLogging) {
        level = Level.INFO
        disableDefaultColors()
        filter { call ->
            !call.request.path().startsWith("/internal") &&
                !(call.request.path() == "/webhook/github" && call.response.status() == HttpStatusCode.Accepted)
        }
    }

    install(StatusPages) {
        exception<Throwable> { call, cause ->
            when (cause) {
                is CancellationException -> throw cause
                is BadRequestException -> call.respond(HttpStatusCode.BadRequest)
                is SerializationException -> call.respond(HttpStatusCode.BadRequest)
                else -> {
                    this@businessModule.log.logFailure(
                        "HTTP request failed", cause,
                        "method" to call.request.httpMethod.value, "path" to call.request.path()
                    )
                    call.respondText(text = "500: Well that didn't work..." , status = InternalServerError)
                }
            }
        }
    }

    routing {
        route("/webhook/github") {
            install(createGhWebhookAuthPlugin(config.githubWebhookSecret))
            post {
                val reqBody = call.attributes[webhookBodyKey]
                val payload = try {
                    githubWebhookHandler.parse(reqBody)
                } catch (_: SerializationException) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                val deliveryId =
                    validateDeliveryId(call.request.headers["X-GitHub-Delivery"])

                runInBackground(
                    "github_webhook",
                    "repository" to payload.repository.nameWithOwner,
                    "delivery_id" to deliveryId
                ) {
                    githubWebhookHandler.handle(payload, deliveryId)
                }
                call.respond(HttpStatusCode.Accepted)
            }
        }

        authenticate("client-credentials-tpt") {
            post("/team/{slug}") {
                val teamSlug = call.pathParameters["slug"] ?: ""
                if (teamSlug.isBlank() || !teamSlug.matches(teamSlugPattern)) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                runInBackground("team_checks", "team" to teamSlug) {
                    tptRequestHandler.runAllChecksFor(teamSlug)
                }
                call.respond(HttpStatusCode.Accepted)
            }

            post("/collect/github") {
                val json = Json { ignoreUnknownKeys = true }
                val body = try {
                    json.decodeFromString<GitHubCollectRequest>(call.receiveText())
                } catch (_: SerializationException) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                if (body.teams.isEmpty() && body.repositories.isEmpty()) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                runInBackground(
                    "github_collection", "team_count" to body.teams.size,
                    "repository_count" to body.repositories.size
                ) {
                    gitHubCollectHandler.collect(body)
                }
                call.respond(HttpStatusCode.Accepted)
            }
        }
    }
}

private fun Application.runInBackground(
    operation: String,
    vararg context: Pair<String, Any?>,
    work: suspend () -> Unit
) {
    launch(Dispatchers.IO) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.logFailure("Background job failed", e, "operation" to operation, *context)
        }
    }
}

fun Application.naisModule() {
    install(MicrometerMetrics) {
        registry = TPTMetrics.registry
        metricName = TPTMetrics.HTTP_REQUESTS_METRIC_NAME
        // The shared registry configures timer distributions before any application counters are registered.
        registerDistributionStatisticConfig = false
        meterBinders = listOf(
            Log4j2Metrics(),
            JvmGcMetrics(),
            JvmMemoryMetrics(),
            JvmThreadMetrics(),
            ProcessorMetrics(),
            UptimeMetrics(),
        )
    }

    routing {
        route("/internal") {
            get("/isAlive") {
                call.respond(OK, "OK")
            }

            get("/isReady") {
                call.respond(OK, "OK")
            }

            get("/metrics") {
                call.respond(TPTMetrics.registry.scrape())
            }
        }
    }
}

internal const val MAX_WEBHOOK_BODY_BYTES = 5 * 1024 * 1024

private val webhookBodyKey = AttributeKey<String>("body")
private val signaturePattern = Regex("^sha256=[0-9a-f]{64}$")

private suspend fun ByteReadChannel.readAtMost(limit: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = readAvailable(buffer)
        if (read < 0) return out.toByteArray()
        if (out.size() + read > limit) return null
        out.write(buffer, 0, read)
    }
}

private fun createGhWebhookAuthPlugin(macSecret: String) = createRouteScopedPlugin("GitHubWebhookReceiver") {
    val secretKey = SecretKeySpec(macSecret.toByteArray(), "HmacSHA256")
    onCall { call ->
        // Check the signature header shape before buffering anything from unauthenticated callers.
        val theirs = call.request.headers["X-Hub-Signature-256"] ?: ""
        if (theirs.isEmpty()) {
            call.respond(HttpStatusCode.Unauthorized, "Signature is missing")
            return@onCall
        }
        if (!signaturePattern.matches(theirs)) {
            call.respond(HttpStatusCode.Forbidden, "Signature is invalid")
            return@onCall
        }
        val declaredLength = call.request.contentLength()
        if (declaredLength != null && declaredLength > MAX_WEBHOOK_BODY_BYTES) {
            call.respond(HttpStatusCode.PayloadTooLarge, "Request body is too large")
            return@onCall
        }
        // Content-Length may be absent (chunked) or wrong, so enforce the cap while streaming.
        val bodyBytes = call.receiveChannel().readAtMost(MAX_WEBHOOK_BODY_BYTES)
        if (bodyBytes == null) {
            call.respond(HttpStatusCode.PayloadTooLarge, "Request body is too large")
            return@onCall
        }
        val digest = Mac.getInstance("HmacSHA256").also { it.init(secretKey) }.doFinal(bodyBytes)
        val ours = "sha256=${digest.joinToString("") { "%02x".format(it) }}"
        if (!MessageDigest.isEqual(theirs.toByteArray(), ours.toByteArray())) {
            val userAgent = call.request.userAgent() ?: "unknown"
            call.application.log.info("Auth failed from User-Agent: ${userAgent.filterForLog()}")
            call.respond(HttpStatusCode.Forbidden, "Signature is invalid")
            return@onCall
        }
        call.attributes[webhookBodyKey] = bodyBytes.decodeToString()
    }
}

internal fun String.filterForLog() = substring(0, length.coerceAtMost(50))
    .filterNot { it.isISOControl() }
    .filterNot { it == '\n' }
    .filterNot { it == '\r' }
