package crow.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element

/**
 * Validates a staged Maven repository directory against Sonatype Central Portal rules before
 * zipping and uploading a release bundle.
 */
public object CentralPortalValidator {
    private val PRIMARY_EXTENSIONS = listOf(".pom", ".module", ".jar", ".aar")
    private val CHECKSUM_SUFFIXES = listOf(".md5", ".sha1", ".sha256", ".sha512")

    /**
     * Validates [stagingDir] against Maven Central requirements and returns a list of violations
     * (empty when valid).
     */
    public fun validateStagingRepo(
        stagingDir: File,
        groupPrefix: String,
        expectedVersion: String,
        expectedArtifacts: Set<String>,
        requireSigning: Boolean,
        allowSnapshots: Boolean = false,
    ): List<String> {
        val errors = mutableListOf<String>()
        if (!stagingDir.isDirectory) {
            return listOf("Staging directory does not exist: ${stagingDir.absolutePath}")
        }
        if (!allowSnapshots && expectedVersion.endsWith("-SNAPSHOT")) {
            errors +=
                "Central Portal release bundles cannot contain SNAPSHOT versions: $expectedVersion"
        }

        val pomFiles =
            stagingDir
                .walkTopDown()
                .filter { it.isFile && it.name.endsWith(".pom") }
                .sortedBy { it.relativeTo(stagingDir).invariantSeparatorsPath }
                .toList()
        if (pomFiles.isEmpty()) {
            return listOf("No .pom files found under ${stagingDir.absolutePath}")
        }

        val anyAscPresent = stagingDir.walkTopDown().any { it.isFile && it.name.endsWith(".asc") }
        val checkSignatures = requireSigning || anyAscPresent

        val foundArtifacts = linkedSetOf<String>()
        for (pomFile in pomFiles) {
            val versionDir = pomFile.parentFile
            val relVersionDir = versionDir.relativeTo(stagingDir).invariantSeparatorsPath
            val segments = relVersionDir.split('/')
            if (segments.size < 3) {
                errors += "Unexpected Maven layout for POM: $relVersionDir"
                continue
            }
            val dirVersion = segments.last()
            val dirArtifact = segments[segments.size - 2]
            val dirGroup = segments.subList(0, segments.size - 2).joinToString(".")
            val ga = "$dirGroup:$dirArtifact"
            foundArtifacts += ga

            if (dirGroup != groupPrefix && !dirGroup.startsWith("$groupPrefix.")) {
                errors += "Group '$dirGroup' for $ga is outside verified namespace '$groupPrefix'"
            }
            if (dirVersion != expectedVersion) {
                errors += "Unexpected version '$dirVersion' for $ga (expected '$expectedVersion')"
            }

            val packaging = validatePom(pomFile, dirGroup, dirArtifact, dirVersion, errors)

            if (packaging != "pom") {
                val mainFile = File(versionDir, "$dirArtifact-$dirVersion.$packaging")
                val sourcesFile = File(versionDir, "$dirArtifact-$dirVersion-sources.jar")
                val javadocFile = File(versionDir, "$dirArtifact-$dirVersion-javadoc.jar")
                if (!mainFile.isFile || mainFile.length() == 0L) {
                    errors += "Missing or empty main artifact for $ga:$dirVersion: ${mainFile.name}"
                }
                if (!sourcesFile.isFile || sourcesFile.length() == 0L) {
                    errors +=
                        "Missing or empty -sources.jar for $ga:$dirVersion: ${sourcesFile.name}"
                }
                if (!javadocFile.isFile || javadocFile.length() == 0L) {
                    errors +=
                        "Missing or empty -javadoc.jar for $ga:$dirVersion: ${javadocFile.name}"
                }
            }

            val primaryFiles =
                versionDir
                    .listFiles()
                    .orEmpty()
                    .filter { f -> f.isFile && isPrimaryArtifactFile(f.name) }
                    .sortedBy { it.name }

            for (file in primaryFiles) {
                validateChecksum(file, "MD5", ".md5", errors)
                validateChecksum(file, "SHA-1", ".sha1", errors)
                if (checkSignatures) {
                    val asc = File(versionDir, "${file.name}.asc")
                    if (!asc.isFile || asc.length() == 0L) {
                        errors +=
                            "Missing PGP signature: ${asc.relativeTo(stagingDir).invariantSeparatorsPath}"
                    } else if (
                        !asc.readText().trimStart().startsWith("-----BEGIN PGP SIGNATURE-----")
                    ) {
                        errors +=
                            "Invalid PGP signature header in ${asc.relativeTo(stagingDir).invariantSeparatorsPath}"
                    }
                }
            }
        }

        for (expected in expectedArtifacts.sorted()) {
            if (expected !in foundArtifacts) {
                errors += "Missing expected publication: $expected:$expectedVersion"
            }
        }

        return errors
    }

    internal fun isPrimaryArtifactFile(fileName: String): Boolean {
        if (fileName.startsWith("maven-metadata.xml")) return false
        if (fileName.endsWith(".asc")) return false
        if (CHECKSUM_SUFFIXES.any { fileName.endsWith(it) }) return false
        return PRIMARY_EXTENSIONS.any { fileName.endsWith(it) }
    }

    private fun validatePom(
        pomFile: File,
        expectedGroup: String,
        expectedArtifact: String,
        expectedVersion: String,
        errors: MutableList<String>,
    ): String {
        val doc =
            try {
                val dbf =
                    DocumentBuilderFactory.newInstance().apply {
                        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                        isExpandEntityReferences = false
                    }
                dbf.newDocumentBuilder().parse(pomFile)
            } catch (e: Exception) {
                errors += "Invalid POM XML ${pomFile.name}: ${e.message}"
                return "jar"
            }

        val root = doc.documentElement
        val coord = "$expectedGroup:$expectedArtifact:$expectedVersion"
        val groupId = childText(root, "groupId")
        val artifactId = childText(root, "artifactId")
        val version = childText(root, "version")
        val packaging = childText(root, "packaging") ?: "jar"

        if (groupId != expectedGroup) errors += "POM $coord has mismatched <groupId>: '$groupId'"
        if (artifactId != expectedArtifact)
            errors += "POM $coord has mismatched <artifactId>: '$artifactId'"
        if (version != expectedVersion) errors += "POM $coord has mismatched <version>: '$version'"
        if (childText(root, "name").isNullOrBlank()) errors += "POM $coord missing <name>"
        if (childText(root, "description").isNullOrBlank())
            errors += "POM $coord missing <description>"
        if (childText(root, "url").isNullOrBlank()) errors += "POM $coord missing <url>"

        val licenses = firstChild(root, "licenses")?.let { childElements(it, "license") }.orEmpty()
        if (
            licenses.isEmpty() ||
                licenses.any {
                    childText(it, "name").isNullOrBlank() || childText(it, "url").isNullOrBlank()
                }
        ) {
            errors += "POM $coord missing valid <licenses>/<license> (<name> and <url>)"
        }

        val developers =
            firstChild(root, "developers")?.let { childElements(it, "developer") }.orEmpty()
        if (
            developers.isEmpty() ||
                developers.any {
                    childText(it, "name").isNullOrBlank() && childText(it, "id").isNullOrBlank()
                }
        ) {
            errors += "POM $coord missing valid <developers>/<developer>"
        }

        val scm = firstChild(root, "scm")
        if (
            scm == null ||
                childText(scm, "url").isNullOrBlank() ||
                childText(scm, "connection").isNullOrBlank() ||
                childText(scm, "developerConnection").isNullOrBlank()
        ) {
            errors +=
                "POM $coord missing complete <scm> (<url>, <connection>, <developerConnection>)"
        }

        return packaging
    }

    private fun validateChecksum(
        file: File,
        algorithm: String,
        suffix: String,
        errors: MutableList<String>,
    ) {
        val checksumFile = File(file.parentFile, "${file.name}$suffix")
        if (!checksumFile.isFile) {
            errors += "Missing $algorithm checksum: ${checksumFile.name}"
            return
        }
        val expected = checksumFile.readText().trim().lowercase()
        val actual = digestHex(file, algorithm)
        if (expected != actual) {
            errors +=
                "$algorithm checksum mismatch for ${file.name}: expected $expected, actual $actual"
        }
    }

    private fun digestHex(file: File, algorithm: String): String {
        val md = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun firstChild(parent: Element, tag: String): Element? {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element && n.tagName == tag) return n
        }
        return null
    }

    private fun childElements(parent: Element, tag: String): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element && n.tagName == tag) out += n
        }
        return out
    }

    private fun childText(parent: Element, tag: String): String? =
        firstChild(parent, tag)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Packages a staged Maven repository directory into a Sonatype Central Portal deployment bundle
 * zip, excluding repository-managed `maven-metadata.xml*`, `.asc` checksums and the optional
 * `.sha256`/`.sha512` checksums (Central counts files toward its monthly publishing limits).
 */
public object CentralPortalBundler {
    private val EXCLUDED_ASC_CHECKSUMS =
        listOf(".asc.md5", ".asc.sha1", ".asc.sha256", ".asc.sha512")

    /** Writes [outputZip] from [stagingDir] and returns the number of archived files. */
    public fun createBundleZip(stagingDir: File, outputZip: File): Int {
        if (!stagingDir.isDirectory) {
            throw GradleException("Staging directory does not exist: ${stagingDir.absolutePath}")
        }
        outputZip.parentFile?.mkdirs()
        var count = 0
        val files =
            stagingDir
                .walkTopDown()
                .filter { it.isFile && shouldIncludeInBundle(it.name) }
                .sortedBy { it.relativeTo(stagingDir).invariantSeparatorsPath }
                .toList()
        if (files.isEmpty()) {
            throw GradleException("No bundleable files found under ${stagingDir.absolutePath}")
        }
        ZipOutputStream(outputZip.outputStream().buffered()).use { zos ->
            for (file in files) {
                val entryName = file.relativeTo(stagingDir).invariantSeparatorsPath
                val entry = ZipEntry(entryName).apply { time = 0L }
                zos.putNextEntry(entry)
                file.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
                count++
            }
        }
        return count
    }

    /**
     * Ceilings for one release. Central limits each organization per calendar month by files, size
     * and number of releases (the top 10% of publishers start near 1,167 files and 78 MB a month),
     * so a release stays well under half of that: a dependency or doc change that bloats the bundle
     * fails the release here instead of eating the month's allowance.
     */
    public const val MAX_BUNDLE_FILES: Int = 600
    public const val MAX_BUNDLE_BYTES: Long = 25L * 1024 * 1024

    /**
     * The budget violations for a bundle of [files] files and [bytes] uncompressed bytes (empty
     * when within it).
     */
    public fun budgetViolations(files: Int, bytes: Long): List<String> = buildList {
        if (files > MAX_BUNDLE_FILES) add("$files files (budget $MAX_BUNDLE_FILES)")
        if (bytes > MAX_BUNDLE_BYTES)
            add("${bytes / (1024 * 1024)} MiB (budget ${MAX_BUNDLE_BYTES / (1024 * 1024)} MiB)")
    }

    internal fun shouldIncludeInBundle(fileName: String): Boolean {
        if (fileName == "maven-metadata.xml" || fileName.startsWith("maven-metadata.xml."))
            return false
        if (EXCLUDED_ASC_CHECKSUMS.any { fileName.endsWith(it) }) return false
        // Central requires only .md5 and .sha1; the optional .sha256/.sha512 Gradle also writes
        // were a third of every release's files, and Central's monthly limits count files.
        if (fileName.endsWith(".sha256") || fileName.endsWith(".sha512")) return false
        return true
    }
}

/**
 * Minimal Sonatype Central Portal Publisher API client covering the full `USER_MANAGED` release
 * lifecycle (`upload` -> `VALIDATED` -> `publish` + `repo1` mirror poll, or `drop` on failure /
 * rehearsal). Uses only the JDK HTTP client with zero external dependencies.
 */
public object CentralPortalClient {
    public const val DEFAULT_BASE_URL: String = "https://central.sonatype.com"
    public const val DEFAULT_REPO1_URL: String = "https://repo1.maven.org/maven2"
    private val STATE_REGEX = Regex(""""deploymentState"\s*:\s*"([^"]+)"""")

    /**
     * Uploads [bundleZip] to the Central Portal (default `USER_MANAGED`) and polls status until
     * `VALIDATED` (for `USER_MANAGED`) or `PUBLISHED` (for `AUTOMATIC`). Returns the deployment ID.
     */
    public fun uploadAndAwait(
        bundleZip: File,
        deploymentName: String,
        username: String,
        password: String,
        publishingType: String = "USER_MANAGED",
        baseUrl: String = DEFAULT_BASE_URL,
        pollIntervalMs: Long = 10_000L,
        maxWaitMs: Long = 15 * 60_000L,
        onStatus: (String) -> Unit = {},
    ): String {
        require(bundleZip.isFile) { "Bundle zip does not exist: ${bundleZip.absolutePath}" }
        require(username.isNotBlank() && password.isNotBlank()) {
            "MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD must be non-blank"
        }
        require(publishingType == "AUTOMATIC" || publishingType == "USER_MANAGED") {
            "Invalid publishingType '$publishingType' (expected AUTOMATIC or USER_MANAGED)"
        }

        val bearer = bearerToken(username, password)
        val client = newHttpClient()

        val boundary = "CrowCentralBoundary-${UUID.randomUUID()}"
        val multipartBody = buildMultipartBundle(boundary, bundleZip)
        val encodedName = URLEncoder.encode(deploymentName, StandardCharsets.UTF_8)
        val uploadUri =
            URI(
                "${baseUrl.trimEnd('/')}/api/v1/publisher/upload?name=$encodedName&publishingType=$publishingType"
            )

        val uploadReq =
            HttpRequest.newBuilder(uploadUri)
                .timeout(Duration.ofMinutes(5))
                .header("Authorization", "Bearer $bearer")
                .header("Content-Type", "multipart/form-data; boundary=$boundary")
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody))
                .build()

        val uploadResp = client.send(uploadReq, HttpResponse.BodyHandlers.ofString())
        if (uploadResp.statusCode() !in 200..299) {
            throw GradleException(
                "Central Portal upload failed (HTTP ${uploadResp.statusCode()}): ${uploadResp.body()}"
            )
        }
        val deploymentId = uploadResp.body().trim().trim('"')
        if (deploymentId.isBlank()) {
            throw GradleException(
                "Central Portal upload succeeded but returned an empty deployment ID."
            )
        }
        onStatus(
            "Uploaded deployment $deploymentId ($deploymentName, $publishingType); polling status..."
        )

        val terminalStates =
            if (publishingType == "USER_MANAGED") setOf("VALIDATED", "PUBLISHED")
            else setOf("PUBLISHED")
        pollStatusUntil(
            client = client,
            baseUrl = baseUrl,
            bearer = bearer,
            deploymentId = deploymentId,
            terminalStates = terminalStates,
            pollIntervalMs = pollIntervalMs,
            maxWaitMs = maxWaitMs,
            onStatus = onStatus,
        )
        return deploymentId
    }

    /**
     * Publishes an already-`VALIDATED` `USER_MANAGED` deployment (`POST
     * /api/v1/publisher/deployment/{id}`), waits for Central Portal to report `PUBLISHED`, and then
     * polls [repo1BaseUrl] until every POM for [expectedArtifacts] at [version] returns HTTP 200
     * (up to [repo1MaxWaitMs], default 2 h).
     */
    public fun publishDeploymentAndAwaitRepo1(
        deploymentId: String,
        username: String,
        password: String,
        expectedArtifacts: Set<String>,
        version: String,
        baseUrl: String = DEFAULT_BASE_URL,
        repo1BaseUrl: String = DEFAULT_REPO1_URL,
        statusPollIntervalMs: Long = 10_000L,
        statusMaxWaitMs: Long = 30 * 60_000L,
        repo1PollIntervalMs: Long = 30_000L,
        repo1MaxWaitMs: Long = 45 * 60_000L,
        onStatus: (String) -> Unit = {},
    ) {
        require(deploymentId.isNotBlank()) { "deploymentId must not be blank" }
        require(username.isNotBlank() && password.isNotBlank()) {
            "MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD must be non-blank"
        }

        val bearer = bearerToken(username, password)
        val client = newHttpClient()
        val encodedId = URLEncoder.encode(deploymentId, StandardCharsets.UTF_8)
        val publishUri = URI("${baseUrl.trimEnd('/')}/api/v1/publisher/deployment/$encodedId")

        val publishReq =
            HttpRequest.newBuilder(publishUri)
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer $bearer")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build()
        val publishResp = client.send(publishReq, HttpResponse.BodyHandlers.ofString())
        if (publishResp.statusCode() != 204 && publishResp.statusCode() !in 200..299) {
            throw GradleException(
                "Central Portal publish failed for $deploymentId (HTTP ${publishResp.statusCode()}): ${publishResp.body()}"
            )
        }
        onStatus(
            "Triggered Central Portal publish for $deploymentId (HTTP ${publishResp.statusCode()}); polling status..."
        )

        pollStatusUntil(
            client = client,
            baseUrl = baseUrl,
            bearer = bearer,
            deploymentId = deploymentId,
            terminalStates = setOf("PUBLISHED"),
            pollIntervalMs = statusPollIntervalMs,
            maxWaitMs = statusMaxWaitMs,
            onStatus = onStatus,
        )

        if (expectedArtifacts.isNotEmpty()) {
            awaitRepo1Availability(
                client = client,
                repo1BaseUrl = repo1BaseUrl,
                expectedArtifacts = expectedArtifacts,
                version = version,
                pollIntervalMs = repo1PollIntervalMs,
                maxWaitMs = repo1MaxWaitMs,
                onStatus = onStatus,
            )
        }
    }

    /**
     * Drops an unpublished Central Portal deployment (`DELETE /api/v1/publisher/deployment/{id}`).
     * Used for `rehearsal` runs and automated rollback on failure before publish.
     */
    public fun dropDeployment(
        deploymentId: String,
        username: String,
        password: String,
        baseUrl: String = DEFAULT_BASE_URL,
        onStatus: (String) -> Unit = {},
    ) {
        require(deploymentId.isNotBlank()) { "deploymentId must not be blank" }
        require(username.isNotBlank() && password.isNotBlank()) {
            "MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD must be non-blank"
        }

        val bearer = bearerToken(username, password)
        val client = newHttpClient()
        val encodedId = URLEncoder.encode(deploymentId, StandardCharsets.UTF_8)
        val dropUri = URI("${baseUrl.trimEnd('/')}/api/v1/publisher/deployment/$encodedId")

        val dropReq =
            HttpRequest.newBuilder(dropUri)
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer $bearer")
                .DELETE()
                .build()
        val dropResp = client.send(dropReq, HttpResponse.BodyHandlers.ofString())
        if (dropResp.statusCode() != 204 && dropResp.statusCode() !in 200..299) {
            throw GradleException(
                "Central Portal drop failed for $deploymentId (HTTP ${dropResp.statusCode()}): ${dropResp.body()}"
            )
        }
        onStatus("Dropped Central Portal deployment $deploymentId (HTTP ${dropResp.statusCode()}).")
    }

    internal fun awaitRepo1Availability(
        client: HttpClient,
        repo1BaseUrl: String,
        expectedArtifacts: Set<String>,
        version: String,
        pollIntervalMs: Long,
        maxWaitMs: Long,
        onStatus: (String) -> Unit,
    ) {
        val base = repo1BaseUrl.trimEnd('/')
        val pending = expectedArtifacts.sorted().toMutableList()
        val deadlineMs = System.currentTimeMillis() + maxWaitMs
        while (pending.isNotEmpty()) {
            val stillMissing = mutableListOf<String>()
            for (coord in pending) {
                val idx = coord.indexOf(':')
                require(idx > 0 && idx < coord.lastIndex) { "Invalid Maven coordinate '$coord'" }
                val groupPath = coord.substring(0, idx).replace('.', '/')
                val artifact = coord.substring(idx + 1)
                val pomUrl = URI("$base/$groupPath/$artifact/$version/$artifact-$version.pom")
                val req =
                    HttpRequest.newBuilder(pomUrl)
                        .timeout(Duration.ofSeconds(30))
                        .method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .build()
                val ok =
                    try {
                        client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200
                    } catch (_: Exception) {
                        false
                    }
                if (!ok) stillMissing += coord
            }
            if (stillMissing.isEmpty()) {
                onStatus("All ${expectedArtifacts.size} artifacts are live on $base at $version.")
                return
            }
            onStatus(
                "Waiting for ${stillMissing.size}/${expectedArtifacts.size} artifacts on $base " +
                    "(e.g. ${stillMissing.take(3).joinToString()})..."
            )
            pending.clear()
            pending.addAll(stillMissing)
            if (System.currentTimeMillis() >= deadlineMs) {
                throw GradleException(
                    "Timed out waiting for ${stillMissing.size} artifact(s) on $base at $version: " +
                        stillMissing.joinToString()
                )
            }
            if (pollIntervalMs > 0L) Thread.sleep(pollIntervalMs)
        }
    }

    private fun pollStatusUntil(
        client: HttpClient,
        baseUrl: String,
        bearer: String,
        deploymentId: String,
        terminalStates: Set<String>,
        pollIntervalMs: Long,
        maxWaitMs: Long,
        onStatus: (String) -> Unit,
    ) {
        val deadlineMs = System.currentTimeMillis() + maxWaitMs
        val encodedId = URLEncoder.encode(deploymentId, StandardCharsets.UTF_8)
        val statusUri = URI("${baseUrl.trimEnd('/')}/api/v1/publisher/status?id=$encodedId")

        while (true) {
            val statusReq =
                HttpRequest.newBuilder(statusUri)
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer $bearer")
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build()
            // A status check that errors (network blip, HTTP 5xx) is retried until the deadline:
            // the
            // deployment itself is unaffected, and failing here after a publish would strand a
            // release.
            val statusResp =
                try {
                    client.send(statusReq, HttpResponse.BodyHandlers.ofString())
                } catch (e: java.io.IOException) {
                    onStatus("Status check for $deploymentId failed (${e.message}); retrying.")
                    null
                }
            if (statusResp == null || statusResp.statusCode() >= 500) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    throw GradleException(
                        "Central Portal status checks for $deploymentId kept failing until the deadline" +
                            (statusResp?.let { " (last HTTP ${it.statusCode()}: ${it.body()})" }
                                ?: "")
                    )
                }
                if (pollIntervalMs > 0L) Thread.sleep(pollIntervalMs)
                continue
            }
            if (statusResp.statusCode() !in 200..299) {
                throw GradleException(
                    "Central Portal status check failed for $deploymentId (HTTP ${statusResp.statusCode()}): ${statusResp.body()}"
                )
            }
            val body = statusResp.body()
            val state =
                STATE_REGEX.find(body)?.groupValues?.get(1)
                    ?: throw GradleException(
                        "Unexpected Central Portal status payload for $deploymentId: $body"
                    )
            onStatus("Deployment $deploymentId state: $state")

            if (state in terminalStates) return
            when (state) {
                "FAILED" ->
                    throw GradleException(
                        "Central Portal validation FAILED for $deploymentId:\n$body"
                    )
                "PENDING",
                "VALIDATING",
                "VALIDATED",
                "PUBLISHING" -> Unit
                else ->
                    throw GradleException(
                        "Unexpected Central Portal state '$state' for $deploymentId:\n$body"
                    )
            }

            if (System.currentTimeMillis() >= deadlineMs) {
                throw GradleException(
                    "Timed out waiting for Central Portal deployment $deploymentId (last state: $state)"
                )
            }
            if (pollIntervalMs > 0L) Thread.sleep(pollIntervalMs)
        }
    }

    private fun bearerToken(username: String, password: String): String =
        Base64.getEncoder()
            .encodeToString("$username:$password".toByteArray(StandardCharsets.UTF_8))

    private fun newHttpClient(): HttpClient =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()

    private fun buildMultipartBundle(boundary: String, bundleZip: File): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeAscii(s: String) = out.write(s.toByteArray(StandardCharsets.UTF_8))
        writeAscii("--$boundary\r\n")
        writeAscii(
            "Content-Disposition: form-data; name=\"bundle\"; filename=\"${bundleZip.name}\"\r\n"
        )
        writeAscii("Content-Type: application/octet-stream\r\n\r\n")
        out.write(bundleZip.readBytes())
        writeAscii("\r\n--$boundary--\r\n")
        return out.toByteArray()
    }
}

/** Gradle task validating `build/local-maven-repo` against Sonatype Central Portal rules. */
public abstract class ValidateLocalStagingTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val stagingDir: DirectoryProperty

    @get:Input public abstract val groupPrefix: Property<String>

    @get:Input public abstract val expectedVersion: Property<String>

    @get:Input public abstract val expectedArtifacts: SetProperty<String>

    @get:Input public abstract val requireSigning: Property<Boolean>

    @get:Input public abstract val allowSnapshots: Property<Boolean>

    @TaskAction
    public fun validate() {
        val errors =
            CentralPortalValidator.validateStagingRepo(
                stagingDir = stagingDir.get().asFile,
                groupPrefix = groupPrefix.get(),
                expectedVersion = expectedVersion.get(),
                expectedArtifacts = expectedArtifacts.get(),
                requireSigning = requireSigning.get(),
                allowSnapshots = allowSnapshots.get(),
            )
        if (errors.isNotEmpty()) {
            throw GradleException(
                "Central Portal staging validation failed (${errors.size} issue(s)):\n" +
                    errors.joinToString("\n") { "  - $it" }
            )
        }
        logger.lifecycle(
            "Central Portal staging validation passed: ${expectedArtifacts.get().size} artifacts at ${expectedVersion.get()}."
        )
    }
}

/** Gradle task packaging `build/local-maven-repo` into a Central Portal deployment zip bundle. */
public abstract class BundleCentralPortalTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val stagingDir: DirectoryProperty

    @get:OutputFile public abstract val outputZip: RegularFileProperty

    /**
     * Fail when the bundle is over Central's monthly budget. Only a run that uploads to Central
     * needs it: releases go to maven.crow.build, and Central gets hand-picked milestones.
     */
    @get:Input public abstract val enforceBudget: Property<Boolean>

    init {
        enforceBudget.convention(true)
    }

    @TaskAction
    public fun bundle() {
        val out = outputZip.get().asFile
        val count = CentralPortalBundler.createBundleZip(stagingDir.get().asFile, out)
        val bytes = ZipFile(out).use { zip -> zip.entries().asSequence().sumOf { it.size } }
        logger.lifecycle(
            "Created Central Portal bundle ${out.absolutePath} ($count files, ${bytes / 1024} KiB)."
        )
        val over = CentralPortalBundler.budgetViolations(count, bytes)
        if (over.isNotEmpty() && !enforceBudget.get()) {
            logger.warn(
                "Release bundle is over Central's budget (${over.joinToString()}); fine for " +
                    "maven.crow.build, but it can't go to Central as is."
            )
        } else if (over.isNotEmpty()) {
            throw GradleException(
                "Release bundle is over its size budget: ${over.joinToString()}. Central limits files and " +
                    "size per month; find what grew before releasing."
            )
        }
    }
}

/**
 * Gradle task uploading the signed bundle to Sonatype Central Portal as `USER_MANAGED`, waiting
 * until `VALIDATED`, and writing the deployment ID to [deploymentIdFile].
 */
public abstract class UploadToCentralPortalTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val bundleZip: RegularFileProperty

    @get:Input public abstract val deploymentName: Property<String>

    @get:Input public abstract val publishingType: Property<String>

    @get:Input public abstract val baseUrl: Property<String>

    @get:Input @get:Optional public abstract val username: Property<String>

    @get:Input @get:Optional public abstract val password: Property<String>

    @get:OutputFile public abstract val deploymentIdFile: RegularFileProperty

    @TaskAction
    public fun upload() {
        val zip = bundleZip.get().asFile
        val user =
            username.orNull?.takeIf { it.isNotBlank() }
                ?: throw GradleException(
                    "MAVEN_CENTRAL_USERNAME (or -PmavenCentralUsername) is required to upload to Central Portal."
                )
        val pass =
            password.orNull?.takeIf { it.isNotBlank() }
                ?: throw GradleException(
                    "MAVEN_CENTRAL_PASSWORD (or -PmavenCentralPassword) is required to upload to Central Portal."
                )
        ZipFile(zip).use { zf ->
            val names = zf.entries().asSequence().map { it.name }.toSet()
            val unsignedPoms = names.filter { it.endsWith(".pom") && "$it.asc" !in names }
            if (unsignedPoms.isNotEmpty()) {
                throw GradleException(
                    "Refusing to upload unsigned bundle to Central Portal (set SIGNING_KEY and -Pcrow.requireSigning=true). " +
                        "Unsigned POMs: ${unsignedPoms.take(3).joinToString()}"
                )
            }
        }
        val id =
            CentralPortalClient.uploadAndAwait(
                bundleZip = zip,
                deploymentName = deploymentName.get(),
                username = user,
                password = pass,
                publishingType = publishingType.get(),
                baseUrl = baseUrl.get(),
                onStatus = { msg -> logger.lifecycle(msg) },
            )
        val outFile = deploymentIdFile.get().asFile
        outFile.parentFile?.mkdirs()
        outFile.writeText("$id\n")
        logger.lifecycle("CENTRAL_DEPLOYMENT_ID=$id")
    }
}

/**
 * Gradle task publishing an already-`VALIDATED` Central Portal deployment and polling
 * `repo1.maven.org` until every expected artifact resolves.
 */
public abstract class PublishCentralDeploymentTask : DefaultTask() {
    @get:Input @get:Optional public abstract val deploymentId: Property<String>

    @get:Input public abstract val expectedArtifacts: SetProperty<String>

    @get:Input public abstract val expectedVersion: Property<String>

    @get:Input public abstract val baseUrl: Property<String>

    @get:Input public abstract val repo1BaseUrl: Property<String>

    @get:Input @get:Optional public abstract val username: Property<String>

    @get:Input @get:Optional public abstract val password: Property<String>

    @TaskAction
    public fun publish() {
        val id =
            deploymentId.orNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw GradleException(
                    "Pass -Pcrow.deploymentId=<id> (or CENTRAL_DEPLOYMENT_ID) to publish a deployment."
                )
        val user =
            username.orNull?.takeIf { it.isNotBlank() }
                ?: throw GradleException(
                    "MAVEN_CENTRAL_USERNAME is required to publish a Central Portal deployment."
                )
        val pass =
            password.orNull?.takeIf { it.isNotBlank() }
                ?: throw GradleException(
                    "MAVEN_CENTRAL_PASSWORD is required to publish a Central Portal deployment."
                )
        CentralPortalClient.publishDeploymentAndAwaitRepo1(
            deploymentId = id,
            username = user,
            password = pass,
            expectedArtifacts = expectedArtifacts.get(),
            version = expectedVersion.get(),
            baseUrl = baseUrl.get(),
            repo1BaseUrl = repo1BaseUrl.get(),
            onStatus = { msg -> logger.lifecycle(msg) },
        )
    }
}

/**
 * Gradle task polling `repo1.maven.org` until every expected artifact POM resolves (used by the
 * `resume` workflow path when Maven Central sync ran past the initial 45-minute cap).
 */
public abstract class AwaitRepo1ArtifactsTask : DefaultTask() {
    @get:Input public abstract val expectedArtifacts: SetProperty<String>

    @get:Input public abstract val expectedVersion: Property<String>

    @get:Input public abstract val repo1BaseUrl: Property<String>

    @TaskAction
    public fun await() {
        val client =
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
        CentralPortalClient.awaitRepo1Availability(
            client = client,
            repo1BaseUrl = repo1BaseUrl.get(),
            expectedArtifacts = expectedArtifacts.get(),
            version = expectedVersion.get(),
            pollIntervalMs = 30_000L,
            maxWaitMs = 45 * 60_000L,
            onStatus = { msg -> logger.lifecycle(msg) },
        )
    }
}

/**
 * Gradle task dropping an unpublished Central Portal deployment (`DELETE
 * /api/v1/publisher/deployment/{id}`).
 */
public abstract class DropCentralDeploymentTask : DefaultTask() {
    @get:Input @get:Optional public abstract val deploymentId: Property<String>

    @get:Input public abstract val baseUrl: Property<String>

    @get:Input @get:Optional public abstract val username: Property<String>

    @get:Input @get:Optional public abstract val password: Property<String>

    @TaskAction
    public fun drop() {
        val id =
            deploymentId.orNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw GradleException(
                    "Pass -Pcrow.deploymentId=<id> (or CENTRAL_DEPLOYMENT_ID) to drop a deployment."
                )
        val user =
            username.orNull?.takeIf { it.isNotBlank() }
                ?: throw GradleException(
                    "MAVEN_CENTRAL_USERNAME is required to drop a Central Portal deployment."
                )
        val pass =
            password.orNull?.takeIf { it.isNotBlank() }
                ?: throw GradleException(
                    "MAVEN_CENTRAL_PASSWORD is required to drop a Central Portal deployment."
                )
        CentralPortalClient.dropDeployment(
            deploymentId = id,
            username = user,
            password = pass,
            baseUrl = baseUrl.get(),
            onStatus = { msg -> logger.lifecycle(msg) },
        )
    }
}
