package no.nav.checks.files

import io.ktor.util.logging.KtorSimpleLogger
import kotlin.time.Clock
import no.nav.checks.CheckResult
import no.nav.checks.Severity.HIGH
import no.nav.checks.Severity.LOW
import no.nav.checks.Severity.MEDIUM
import no.nav.logging.logEvent
import org.slf4j.event.Level


interface FileBasedCheck {
    fun filesICareAbout(changedFiles: Set<String>): List<String>
    /** Returns null when available file contents cannot be assessed. */
    fun run(nameWithOwner: String, filesToCheck: Map<String, String>): CheckResult?
}

class DistrolessCheck : FileBasedCheck {
    private val name = this.javaClass.simpleName
    private val desc = "Distroless base images reduce the attack surface significantly."
    private val severity = MEDIUM
    private val logger = KtorSimpleLogger(this::class.java.name)
    private val dockerfilePattern = Regex("""(^|[._-])[Dd]ockerfile([._-]|$)""")

    private val approvedImages = listOf(
        "europe-north1-docker.pkg.dev/cgr-nav/pull-through/nav.no",
        "cgr.dev/chainguard",
        "chainguard/",
        "gcr.io/distroless/"
    )

    override fun filesICareAbout(changedFiles: Set<String>) =
        changedFiles.filter { dockerfilePattern.find(it) != null }

    override fun run(nameWithOwner: String, filesToCheck: Map<String, String>): CheckResult? {
        if (filesToCheck.isEmpty()) {
            return CheckResult.AllGood(name, desc, severity, Clock.System.now())
        }
        val lastBaseImages = filesToCheck.mapNotNull { (_, fileContents) ->
            fileContents.removePrefix("\uFEFF").lines()
                .map { it.lowercase() }
                .filter { it.startsWith("from") }
                .filterNot{ it.contains("{") } // templated image name, we can't verify these
                .lastOrNull()?.substringAfter("from ")?.substringBeforeLast("as ")
        }
        if (lastBaseImages.isEmpty()) {
            logger.logEvent(
                Level.INFO, "Check unavailable; no verifiable Dockerfile base images",
                "repository" to nameWithOwner, "check" to name
            )
            return null
        }
        val nonApprovedImages = lastBaseImages.filter { image -> approvedImages.none { image.startsWith(it) } }

        val now = Clock.System.now()
        return if (nonApprovedImages.isNotEmpty()) {
            CheckResult.NeedsWork(name, desc,severity, now,
                nonApprovedImages.map { "'$it' is not a recommended base image. consider switching to distroless" }
            )
        } else {
            CheckResult.AllGood(name, desc, severity, now)
        }
    }
}

class CopyDotDotCheck : FileBasedCheck {
    private val name = "CopyDotDot"
    private val desc = "'COPY . .' instructions risk copying sensitive info such as env files"
    private val severity = MEDIUM
    private val dockerfilePattern = Regex("""(^|[._-])[Dd]ockerfile([._-]|$)""")

    override fun filesICareAbout(changedFiles: Set<String>) =
        changedFiles.filter {
            dockerfilePattern.find(it) != null || it == ".dockerignore"
        }

    override fun run(nameWithOwner: String, filesToCheck: Map<String, String>): CheckResult {
        val now = Clock.System.now()

        if (filesToCheck.containsKey(".dockerignore")) {
            return CheckResult.AllGood(name, desc, severity, now)
        }

        var idxOfLastFromLine = 0
        var idxOfLastCopyLine = 0
        filesToCheck.flatMap { (filename, fileContents) ->
            fileContents.lines().map { it.lowercase() }
        }.forEachIndexed { index, line ->
            if (line.startsWith("from ")) idxOfLastFromLine = index
            if (line.startsWith("copy . .") || line.startsWith("copy ./ ./")) idxOfLastCopyLine = index
        }

        return if (idxOfLastCopyLine > idxOfLastFromLine) {
            CheckResult.NeedsWork(name, desc, severity, now, listOf("'COPY . .' instructions in the runtime image are present in $nameWithOwner"))
        } else {
            CheckResult.AllGood(name, desc, severity, now)
        }
    }
}

class UnpinnedActionVersionsCheck : FileBasedCheck {
    private val name = "PinnedGitHubActionVersions"
    private val desc = "GitHub Action tags are not immutable, switch to using digests."
    private val severity = MEDIUM
    private val workflowFilePattern = Regex("""^\.github/workflows/[A-Za-z0-9_-]+\.ya?ml$""")
    private val unpinnedPattern = Regex("""^\s*-\s*uses:\s*[A-Za-z0-9_\-/]+@v.*$""")
    private val lockfile = ".github/workflows/actions.lock"

    override fun filesICareAbout(changedFiles: Set<String>) =
        changedFiles.filter { workflowFilePattern.matches(it) || it == lockfile }

    override fun run(nameWithOwner: String, filesToCheck: Map<String, String>): CheckResult {
        val now = Clock.System.now()
        if (filesToCheck.containsKey(lockfile)) return CheckResult.AllGood(name, desc, severity, now)

        val filesToFix = filesToCheck.flatMap { (filename, fileContents) ->
            fileContents.lines()
                .filter { unpinnedPattern.matches(it) }
                .map { filename }
                .distinct()
        }
        return if (filesToFix.isEmpty()) {
            CheckResult.AllGood(name, desc, severity, now)
        } else {
            CheckResult.NeedsWork(name, desc, severity, now,
                filesToFix.map { "Workflow '$it' uses non-pinned action versions" }
            )
        }
    }
}

class PwnRequestCheck : FileBasedCheck {
    private val name = "PwnRequestCheck"
    private val desc = "'pull_request_target' triggers can lead to compromised secrets."
    private val severity = HIGH
    private val workflowFilePattern = Regex("""^\.github/workflows/[A-Za-z0-9_-]+\.ya?ml$""")

    override fun filesICareAbout(changedFiles: Set<String>) =
        changedFiles.filter { workflowFilePattern.matches(it) }

    override fun run(nameWithOwner: String, filesToCheck: Map<String, String>): CheckResult {
        val filesToFix = filesToCheck.flatMap { (filename, fileContents) ->
            fileContents.lines()
                .filter { it.contains("pull_request_target") }
                .filterNot{ it.substringBefore("pull_request_target").contains("#") }
                .map { filename }
                .distinct()
        }
        val now = Clock.System.now()
        return if (filesToFix.isEmpty()) {
            CheckResult.AllGood(name, desc, severity, now)
        } else {
            CheckResult.NeedsWork(
                name,
                desc,
                severity,
                now,
                filesToFix.map { "'$it' contains a pull_request_target trigger" }
            )
        }
    }
}

class NpxUsageCheck : FileBasedCheck {
    private val name = "NpxUsageCheck"
    private val desc = "npx bypasses package-lock and may download and execute malicious versions of packages"
    private val severity = HIGH

    override fun filesICareAbout(changedFiles: Set<String>) =
        changedFiles.filter { it.contains("package.json") }

    override fun run(
        nameWithOwner: String,
        filesToCheck: Map<String, String>
    ): CheckResult {
        val filesToFix = filesToCheck.flatMap { (filename, fileContents) ->
            fileContents.lines()
                .filter { it.contains("npx ") }
                .map { filename }
                .distinct()
        }
        val now = Clock.System.now()
        return if (filesToFix.isEmpty()) {
            CheckResult.AllGood(name, desc, severity, now)
        } else {
            CheckResult.NeedsWork(
                name,
                desc,
                severity,
                now,
                filesToFix.map { "'$it' contains npx usage" }
            )
        }
    }
}

class CurlPipeShellCheck : FileBasedCheck {
    private val name = "CurlPipeShell"
    private val desc = "Excuting unknown shell scripts from the web is risky"
    private val severity = MEDIUM
    private val dockerfilePattern = Regex("""(^|[._-])[Dd]ockerfile([._-]|$)""")
    private val workflowFilePattern = Regex("""^\.github/workflows/[A-Za-z0-9_-]+\.ya?ml$""")
    private val pipeToShellPattern = Regex("""(?i)\bcurl\b[^\n|]*\|\s*(?:/[^ \t|]+/)?z?(?:ba)?sh\b""")

    override fun filesICareAbout(changedFiles: Set<String>) =
        changedFiles.filter { dockerfilePattern.find(it) != null ||
                workflowFilePattern.find(it) != null ||
        it.contains("package.json")}

    override fun run(nameWithOwner: String, filesToCheck: Map<String, String>): CheckResult {
        val now = Clock.System.now()
        val filesToFix = filesToCheck.flatMap { (filename, fileContents) ->
            fileContents.lines()
                .filter { pipeToShellPattern.find(it) != null }
                .map { filename }
                .distinct()
        }
        return if (filesToFix.isEmpty()) {
            CheckResult.AllGood(name, desc, severity, now)
        } else {
            CheckResult.NeedsWork(
                name,
                desc,
                severity,
                now,
                filesToFix.map { "'$it' pipes unknown scripts to the shell" }
            )
        }
    }
}

class BaseImageIsNotPinnedCheck : FileBasedCheck {
    private val name = this.javaClass.simpleName
    private val desc = "Base images should be pinned to a SHA for immutability"
    private val severity = MEDIUM
    private val dockerfilePattern = Regex("""(^|[._-])[Dd]ockerfile([._-]|$)""")

    private val chainguardImages = listOf(
        "europe-north1-docker.pkg.dev/cgr-nav/pull-through/nav.no",
        "cgr.dev/chainguard",
        "chainguard/"
    )

    private val benignImages = listOf(
        "scratch"
    )

    override fun filesICareAbout(changedFiles: Set<String>) =
        changedFiles.filter { dockerfilePattern.find(it) != null }

    override fun run(nameWithOwner: String, filesToCheck: Map<String, String>): CheckResult {
        val namedIntermediaries = filesToCheck
            .filterNot { it.key.endsWith(".py") } // dirty trick to avoid the cartography repo
            .flatMap { (_, fileContents) ->
                fileContents.lines()
                    .map { it.lowercase().trim() }
                    .filter { it.startsWith("from") }
                    .filter { it.contains(" as ") }
                    .map { it.substringAfter(" as ").trim() }
            }

        val nonPinnedNonChainguardImages = filesToCheck
            .filterNot { it.key.endsWith(".py") } // dirty trick to avoid the cartography repo
            .flatMap { (_, fileContents) ->
            fileContents.lines()
                .map { it.lowercase().trim() }
                .filter { it.startsWith("from") }
                .filterNot{ it.contains("{") } // templated image name, we can't verify these
                .map { it.substringAfter("from ").substringBeforeLast("as ").trim() }
                .filterNot(::isChainguard)
                .filterNot { namedIntermediaries.contains(it) }
        }
            .filterNot { benignImages.contains(it) }
            .filterNot { it.contains("@sha") }

        val now = Clock.System.now()
        return if (nonPinnedNonChainguardImages.isEmpty()) {
            CheckResult.AllGood(name, desc, severity, now)
        } else {
            CheckResult.NeedsWork(name, desc, severity, now,
                nonPinnedNonChainguardImages.map { "'$it' is not pinned to a SHA" })
        }
    }

    private fun isChainguard(image: String) =
        chainguardImages.any { image.startsWith(it) }
}

class HasGitignoreCheck {
    private val name = this.javaClass.simpleName
    private val desc = "Gitignore provides a safety net so that sensitive files are not committed."
    private val severity = MEDIUM

    fun run(nameWithOwner: String, allFilesInRepo: Set<String>): CheckResult {
        val hasGitignore = ".gitignore" in allFilesInRepo
        val now = Clock.System.now()
        return if (hasGitignore) {
            CheckResult.AllGood(name, desc, severity, now)
        } else {
            CheckResult.NeedsWork(name, desc, severity, now,
                listOf("$nameWithOwner does not contain a .gitignore file"))
        }
    }
}

class ReadmeCheck : FileBasedCheck {
    private val name = this.javaClass.simpleName
    private val desc = "All GitHub repos should have a descriptive Readme."
    private val severity = LOW
    private val readmePattern = "^readme(\\.md)?$".toRegex()

    override fun filesICareAbout(changedFiles: Set<String>) =
        changedFiles.filter { readmePattern.matches(it.lowercase()) }

    override fun run(nameWithOwner: String, filesToCheck: Map<String, String>): CheckResult {
        val now = Clock.System.now()
        if (filesToCheck.isEmpty()) return CheckResult.NeedsWork(name, desc, severity, now,
            listOf("$nameWithOwner does not appear to have a Readme"))

        val containsEmptyOrOneLiners =
            filesToCheck.filter{ it.value.trim().isEmpty() || it.value.indexOf('\n') == -1 }
        return if (containsEmptyOrOneLiners.isNotEmpty()) {
            CheckResult.NeedsWork(name, desc, severity, now,
                listOf("${containsEmptyOrOneLiners.keys.joinToString( " and ")} is empty or contains only one line"))
        } else {
            CheckResult.AllGood(name, desc, severity, now)
        }
    }

}