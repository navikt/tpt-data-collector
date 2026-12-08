package no.nav.checks

import io.ktor.util.logging.KtorSimpleLogger
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import no.nav.checks.datastore.OldDeploymentsCheck
import no.nav.checks.files.BaseImageIsNotPinnedCheck
import no.nav.checks.files.CopyDotDotCheck
import no.nav.checks.files.DistrolessCheck
import no.nav.checks.files.CurlPipeShellCheck
import no.nav.checks.files.HasGitignoreCheck
import no.nav.checks.files.NpxUsageCheck
import no.nav.checks.files.PwnRequestCheck
import no.nav.checks.files.ReadmeCheck
import no.nav.checks.files.UnpinnedActionVersionsCheck
import no.nav.checks.githubapi.CriticalVulnerabilitiesCheck
import no.nav.checks.githubapi.GithubToolingStatusCheck
import no.nav.checks.githubapi.NewestCommitCheck
import no.nav.datastore.Datastore
import no.nav.github.GitHub
import no.nav.github.requireQualifiedRepositoryName
import no.nav.metrics.TPTMetrics
import no.nav.logging.logEvent
import no.nav.logging.logFailure
import org.slf4j.event.Level

class Checks(val gitHub: GitHub, datastore: Datastore) {
    val logger = KtorSimpleLogger(this::class.java.name)

    private val fileBasedChecks = listOf(
        DistrolessCheck(), UnpinnedActionVersionsCheck(), CopyDotDotCheck(),
        PwnRequestCheck(), NpxUsageCheck(), CurlPipeShellCheck(), BaseImageIsNotPinnedCheck(),
        ReadmeCheck()
    )
    private val gitignoreCheck = HasGitignoreCheck()
    private val datastoreBasedChecks = listOf(OldDeploymentsCheck(datastore))
    private val gitHubAPIBasedChecks = listOf(
        CriticalVulnerabilitiesCheck(gitHub), GithubToolingStatusCheck(gitHub),
        NewestCommitCheck(gitHub)
    )

    suspend fun runAll(
        nameWithOwner: String,
        changedFiles: Set<String>,
        deliveryId: String? = null,
        allFilesInRepo: Set<String>? = null
    ): List<CheckResult> {
        requireQualifiedRepositoryName(nameWithOwner)
        val timedResults = mapOf(
            "Files" to measureTimedValue { runFileBasedChecks(nameWithOwner, changedFiles, allFilesInRepo).awaitAll() },
            "Datastore" to measureTimedValue { runDatastoreBasedChecks(nameWithOwner).awaitAll() },
            "GitHubApi" to measureTimedValue { runGitHubAPIBasedChecks(nameWithOwner).awaitAll() }
        )

        val allResults = timedResults.values.flatMap { it.value }
        val successfulResults = allResults.mapNotNull { it.getOrNull() }
        val failedResults = allResults.filter { it.isFailure }
        val nrOfIssuesFound = successfulResults.count { it is CheckResult.NeedsWork }
        logger.logEvent(
            Level.INFO, "Repository checks finished",
            "repository" to nameWithOwner,
            "delivery_id" to deliveryId,
            "outcome" to if (failedResults.isEmpty()) "success" else "partial",
            "checks_attempted" to allResults.size, "checks_completed" to successfulResults.size,
            "checks_failed" to failedResults.size,
            "checks_unavailable" to allResults.size - successfulResults.size - failedResults.size,
            "issues_found" to nrOfIssuesFound
        )
        TPTMetrics.checkFailed(failedResults.size)
        TPTMetrics.issuesFound(nrOfIssuesFound)
        timedResults.forEach { (checkType, v) -> TPTMetrics.checksRanIn(checkType, v.duration) }

        return successfulResults
    }

    private suspend fun runFileBasedChecks(
        nameWithOwner: String,
        changedFiles: Set<String>,
        allFilesInRepo: Set<String>?
    ): List<Deferred<Result<CheckResult?>>> =
        coroutineScope {
            val selectedChecks = fileBasedChecks.filter { it.filesICareAbout(changedFiles).isNotEmpty() }
            val affectedChecks = listOf(gitignoreCheck.javaClass.simpleName) +
                selectedChecks.map { it.javaClass.simpleName }
            val inventory = try {
                allFilesInRepo ?: gitHub.allFilePathsIn(nameWithOwner).toSet()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                logger.logFailure(
                    "Complete file inventory unavailable; dependent checks omitted", ex,
                    "operation" to "file_inventory", "repository" to nameWithOwner,
                    "affected_checks" to affectedChecks.joinToString(",")
                )
                return@coroutineScope affectedChecks.map { async { Result.failure<CheckResult?>(ex) } }
            }
            val gitignoreResult = async {
                runCheck(nameWithOwner, gitignoreCheck.javaClass.simpleName) {
                    gitignoreCheck.run(nameWithOwner, inventory)
                }
            }
            // Changed paths select checks; only the current inventory establishes their inputs.
            val filesNeededByChecks = selectedChecks
                .associateWith { it.filesICareAbout(inventory).toSet() }
            if (filesNeededByChecks.isEmpty()) {
                logger.logEvent(Level.DEBUG, "No content-based checks to run", "repository" to nameWithOwner)
                return@coroutineScope listOf(gitignoreResult)
            }

            val contentsOfAllFilesWeNeed = filesNeededByChecks.values.flatten().toSet()
                .associateWith { filePath ->
                    async {
                        runCatching { gitHub.readFileContents(nameWithOwner, filePath) }
                            .onFailure { ex ->
                                if (ex is CancellationException) throw ex
                                logger.logFailure(
                                    "File read failed ($filePath); dependent checks omitted", ex,
                                    "operation" to "file_contents", "repository" to nameWithOwner, "file" to filePath,
                                    "affected_checks" to filesNeededByChecks.filterValues { filePath in it }
                                        .keys.joinToString(",") { it.javaClass.simpleName }
                                )
                            }
                    }.await()
                }
            logger.logEvent(
                Level.DEBUG, "Repository file reads finished", "repository" to nameWithOwner,
                "files_read" to contentsOfAllFilesWeNeed.values.count { it.isSuccess },
                "files_failed" to contentsOfAllFilesWeNeed.values.count { it.isFailure }
            )

            listOf(gitignoreResult) + filesNeededByChecks.map { (check, filesNeededForThisCheck) ->
                async {
                    val fileContentsThisCheckNeeds = contentsOfAllFilesWeNeed.filterKeys { it in filesNeededForThisCheck }
                    // A shared read failure is logged once above, with all affected checks.
                    val readFailure = fileContentsThisCheckNeeds.values.firstNotNullOfOrNull { it.exceptionOrNull() }
                    if (readFailure != null) return@async Result.failure(readFailure)
                    runCheck(nameWithOwner, check.javaClass.simpleName) {
                        check.run(
                            nameWithOwner,
                            fileContentsThisCheckNeeds.mapValues { (_, content) -> content.getOrThrow() })
                    }
                }
            }
        }

    private suspend fun runDatastoreBasedChecks(nameWithOwner: String): List<Deferred<Result<CheckResult>>> =
        coroutineScope {
            datastoreBasedChecks.map { check ->
                async { runCheck(nameWithOwner, check.javaClass.simpleName) { check.run(nameWithOwner) } }
            }

        }


    private suspend fun runGitHubAPIBasedChecks(nameWithOwner: String): List<Deferred<Result<CheckResult?>>> =
        coroutineScope {
            gitHubAPIBasedChecks.map { check ->
                async { runCheck(nameWithOwner, check.javaClass.simpleName) { check.run(nameWithOwner) } }
            }
        }

    private suspend fun <T> runCheck(repoName: String, checkName: String, run: suspend () -> T): Result<T> =
        try {
            Result.success(run())
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            logger.logFailure(
                "Repository check failed; result omitted", ex,
                "repository" to repoName, "check" to checkName
            )
            Result.failure(ex)
        }
}