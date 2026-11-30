@file:OptIn(ExperimentalSerializationApi::class)

package no.nav.github

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlin.uuid.Uuid

sealed interface WebhookPayload {
    val repository: Repository
}

@Serializable
class WebhookPayloadRepo (
    val action: String,
    override val repository: Repository
) : WebhookPayload

@Serializable
class WebhookPayloadPush (
    val ref: String,
    val after: String,
    override val repository: Repository,
    val commits: List<Commit> = emptyList()
) : WebhookPayload

@Serializable
class Repository (
    val id: Long,
    val name: String,
    @JsonNames("full_name")
    val nameWithOwner: String,
    @JsonNames("master_branch")
    val masterBranch: String? = null,
)

@Serializable
class Commit(val id: String, val modified: List<String>, val added: List<String>, val removed: List<String>)

internal fun validateDeliveryId(value: String?): String? =
    value?.takeIf { Uuid.parseHexDashOrNull(it) != null }
