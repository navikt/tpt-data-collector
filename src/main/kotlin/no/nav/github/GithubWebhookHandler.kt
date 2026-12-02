package no.nav.github

import io.ktor.util.logging.KtorSimpleLogger
import no.nav.whodis.Whodis
import no.nav.checks.CheckResultsForRepo
import no.nav.checks.Checks
import no.nav.metrics.TPTMetrics
import no.nav.tpt.TptBackend
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import no.nav.logging.logEvent
import no.nav.logging.logFailure
import org.slf4j.event.Level

class GithubWebhookHandler(val checks: Checks, val backend: TptBackend, val whodis: Whodis, private val organization: String) {
    val logger = KtorSimpleLogger(this::class.java.name)

    private val json = Json { ignoreUnknownKeys = true }

    /** Parses a push event, or else a repository event. Throws [SerializationException] if neither matches. */
    fun parse(requestBody: String): WebhookPayload =
        try {
            json.decodeFromString<WebhookPayloadPush>(requestBody)
        } catch (_: SerializationException) {
            json.decodeFromString<WebhookPayloadRepo>(requestBody)
        }

    suspend fun handle(payload: WebhookPayload, deliveryId: String? = null) {
        TPTMetrics.webhookReceived()
        when (payload) {
            is WebhookPayloadPush -> handleCodePush(payload, deliveryId)
            is WebhookPayloadRepo -> handleRepoChanged(payload, deliveryId)
        }
    }

    private suspend fun handleCodePush(payload: WebhookPayloadPush, deliveryId: String?) {
        val nameWithOwner = payload.repository.nameWithOwner
        val ignoreReason = ignoreReason(payload)
        if (ignoreReason != null) {
            logger.logEvent(
                Level.INFO, "GitHub webhook ignored",
                "operation" to "github_webhook", "outcome" to "ignored", "reason" to ignoreReason,
                "repository" to nameWithOwner, "ref" to payload.ref, "delivery_id" to deliveryId
            )
            return
        }
        logger.logEvent(
            Level.INFO, "GitHub webhook accepted",
            "operation" to "github_webhook", "outcome" to "scheduled",
            "repository" to nameWithOwner, "ref" to payload.ref, "delivery_id" to deliveryId
        )
        val changedFiles: Set<String> = payload.commits.flatMap { it.added + it.modified }.toSet()
        val repoOwners = try {
            TPTMetrics.whodisLookups(1)
            whodis.ownerTeamsFor(nameWithOwner).also { owners ->
                if (owners.isEmpty()) {
                    logger.logEvent(Level.INFO, "No owning team found for repository", "repository" to nameWithOwner)
                }
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            logger.logFailure(
                "Repository owner lookup failed; publishing checks without owners", ex,
                "operation" to "repository_owners", "dependency" to "whodis", "repository" to nameWithOwner
            )
            emptyList()
        }
        val results = checks.runAll(nameWithOwner, changedFiles, deliveryId)
        val resultsForRepo = CheckResultsForRepo(nameWithOwner, repoOwners, results)
        if (backend.sendCheckResults(resultsForRepo)) {
            TPTMetrics.msgsSentToTpt(1)
        }
    }

    private suspend fun handleRepoChanged(payload: WebhookPayloadRepo, deliveryId: String?) {
        if (payload.action !in listOf("archived", "deleted")) return

        logger.logEvent(
            Level.INFO, "Repository was deleted or archived",
            "operation" to "github_webhook", "outcome" to payload.action,
            "repository" to payload.repository.nameWithOwner, "delivery_id" to deliveryId
        )

        if (backend.sendRepoDeletedOrArchived(payload.repository.nameWithOwner)) {
            TPTMetrics.msgsSentToTpt(1)
        } else {
            logger.logEvent(
                Level.WARN, "Failed to notify TPT about deleted or archived repo",
                "operation" to "github_webhook", "outcome" to payload.action,
                "repository" to payload.repository.nameWithOwner, "delivery_id" to deliveryId
            )
        }
    }

    private fun ignoreReason(payload: WebhookPayloadPush): String? {
        if (!payload.repository.nameWithOwner.startsWith("$organization/", ignoreCase = true)) {
            return "other_organization"
        }
        val pushBranch = payload.ref.split("/").last()
        return if (pushBranch != payload.repository.masterBranch) "non_default_branch" else null
    }
}
