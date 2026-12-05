package crow.gradle

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CentralPortalTasksTest {
    private fun digestHex(bytes: ByteArray, algorithm: String): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }

    private fun writeArtifactWithChecksums(
        dir: File,
        fileName: String,
        content: ByteArray,
        signed: Boolean,
    ): File {
        dir.mkdirs()
        val f = File(dir, fileName)
        f.writeBytes(content)
        File(dir, "$fileName.md5").writeText(digestHex(content, "MD5"))
        File(dir, "$fileName.sha1").writeText(digestHex(content, "SHA-1"))
        if (signed) {
            val sig =
                "-----BEGIN PGP SIGNATURE-----\nfake\n-----END PGP SIGNATURE-----\n".toByteArray()
            File(dir, "$fileName.asc").writeBytes(sig)
            // Also create redundant .asc checksums to verify CentralPortalBundler strips them.
            File(dir, "$fileName.asc.md5").writeText(digestHex(sig, "MD5"))
            File(dir, "$fileName.asc.sha1").writeText(digestHex(sig, "SHA-1"))
        }
        return f
    }

    private fun validPom(
        group: String,
        artifact: String,
        version: String,
        packaging: String = "jar",
    ): ByteArray =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <groupId>$group</groupId>
          <artifactId>$artifact</artifactId>
          <version>$version</version>
          <packaging>$packaging</packaging>
          <name>$artifact</name>
          <description>Test module $artifact</description>
          <url>https://github.com/crow-build/crow</url>
          <licenses>
            <license>
              <name>Apache-2.0</name>
              <url>https://www.apache.org/licenses/LICENSE-2.0.txt</url>
            </license>
          </licenses>
          <developers>
            <developer>
              <id>crow-build</id>
              <name>Crow Contributors</name>
            </developer>
          </developers>
          <scm>
            <url>https://github.com/crow-build/crow</url>
            <connection>scm:git:git://github.com/crow-build/crow.git</connection>
            <developerConnection>scm:git:ssh://git@github.com/crow-build/crow.git</developerConnection>
          </scm>
        </project>
        """
            .trimIndent()
            .toByteArray(StandardCharsets.UTF_8)

    private fun stageValidLibraryAndMarker(root: File, signed: Boolean) {
        val libDir = File(root, "build/crow/crow-signals/0.1.0")
        writeArtifactWithChecksums(
            libDir,
            "crow-signals-0.1.0.pom",
            validPom("build.crow", "crow-signals", "0.1.0"),
            signed,
        )
        writeArtifactWithChecksums(libDir, "crow-signals-0.1.0.jar", byteArrayOf(1, 2, 3), signed)
        writeArtifactWithChecksums(
            libDir,
            "crow-signals-0.1.0-sources.jar",
            byteArrayOf(4, 5, 6),
            signed,
        )
        writeArtifactWithChecksums(
            libDir,
            "crow-signals-0.1.0-javadoc.jar",
            byteArrayOf(7, 8, 9),
            signed,
        )
        File(root, "build/crow/crow-signals/maven-metadata.xml").writeText("<metadata/>")
        File(root, "build/crow/crow-signals/maven-metadata.xml.sha1").writeText("0000")

        val markerDir = File(root, "build/crow/app/build.crow.app.gradle.plugin/0.1.0")
        writeArtifactWithChecksums(
            markerDir,
            "build.crow.app.gradle.plugin-0.1.0.pom",
            validPom("build.crow.app", "build.crow.app.gradle.plugin", "0.1.0", packaging = "pom"),
            signed,
        )
    }

    @Test
    fun validatorPassesValidSignedStagingAndBundlerExcludesMetadataAndAscChecksums() {
        val dir = Files.createTempDirectory("central-valid-").toFile()
        try {
            stageValidLibraryAndMarker(dir, signed = true)
            val errors =
                CentralPortalValidator.validateStagingRepo(
                    stagingDir = dir,
                    groupPrefix = "build.crow",
                    expectedVersion = "0.1.0",
                    expectedArtifacts =
                        setOf(
                            "build.crow:crow-signals",
                            "build.crow.app:build.crow.app.gradle.plugin",
                        ),
                    requireSigning = true,
                )
            assertEquals(emptyList(), errors)

            val jar = File(dir, "build/crow/crow-signals/0.1.0/crow-signals-0.1.0.jar")
            File(jar.path + ".sha256").writeText("optional")
            File(jar.path + ".sha512").writeText("optional")
            val zipFile = File(dir, "bundle.zip")
            val count = CentralPortalBundler.createBundleZip(dir, zipFile)
            assertTrue(count > 0)
            ZipFile(zipFile).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                assertTrue("build/crow/crow-signals/0.1.0/crow-signals-0.1.0.jar" in names)
                assertTrue("build/crow/crow-signals/0.1.0/crow-signals-0.1.0.jar.asc" in names)
                assertTrue(
                    "build/crow/app/build.crow.app.gradle.plugin/0.1.0/build.crow.app.gradle.plugin-0.1.0.pom" in
                        names
                )
                assertFalse(
                    names.any { it.contains("maven-metadata.xml") },
                    "maven-metadata.xml must be excluded: $names",
                )
                assertFalse(
                    names.any { it.endsWith(".asc.md5") || it.endsWith(".asc.sha1") },
                    ".asc checksums must be excluded: $names",
                )
                assertFalse(
                    names.any { it.endsWith(".sha256") || it.endsWith(".sha512") },
                    "optional checksums must be excluded: $names",
                )
                assertTrue("build/crow/crow-signals/0.1.0/crow-signals-0.1.0.jar.sha1" in names)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // Releases go to maven.crow.build; only a run that uploads to Central keeps its budget.
    @Test
    fun anOverBudgetBundleFailsOnlyWhenTheBudgetIsEnforced() {
        val dir = Files.createTempDirectory("crow-budget").toFile()
        try {
            val staging = File(dir, "staging/build/crow/lib/1.0").apply { mkdirs() }
            repeat(CentralPortalBundler.MAX_BUNDLE_FILES + 1) { File(staging, "f$it.txt").writeText("x") }
            val project = org.gradle.testfixtures.ProjectBuilder.builder().withProjectDir(dir).build()
            fun bundle(enforce: Boolean?) =
                project.tasks
                    .register("bundle${enforce}", BundleCentralPortalTask::class.java) {
                        stagingDir.set(File(dir, "staging"))
                        outputZip.set(File(dir, "out-$enforce.zip"))
                        if (enforce != null) enforceBudget.set(enforce)
                    }
                    .get()
            bundle(enforce = false).bundle()
            assertTrue(File(dir, "out-false.zip").isFile)
            assertFailsWith<org.gradle.api.GradleException> { bundle(enforce = true).bundle() }
            // Enforced unless a run says otherwise.
            assertFailsWith<org.gradle.api.GradleException> { bundle(enforce = null).bundle() }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bundleBudgetFlagsTooManyFilesOrTooManyBytes() {
        assertEquals(emptyList(), CentralPortalBundler.budgetViolations(516, 15L * 1024 * 1024))
        assertEquals(1, CentralPortalBundler.budgetViolations(774, 15L * 1024 * 1024).size)
        assertEquals(1, CentralPortalBundler.budgetViolations(516, 46L * 1024 * 1024).size)
    }

    @Test
    fun validatorRejectsUnverifiedNamespaceMissingJavadocBadChecksumAndMissingSignature() {
        val dir = Files.createTempDirectory("central-invalid-").toFile()
        try {
            stageValidLibraryAndMarker(dir, signed = true)
            val rogueDir = File(dir, "crow/app/crow.app.gradle.plugin/0.1.0")
            writeArtifactWithChecksums(
                rogueDir,
                "crow.app.gradle.plugin-0.1.0.pom",
                validPom("crow.app", "crow.app.gradle.plugin", "0.1.0", packaging = "pom"),
                signed = true,
            )
            File(dir, "build/crow/crow-signals/0.1.0/crow-signals-0.1.0-javadoc.jar").delete()
            File(dir, "build/crow/crow-signals/0.1.0/crow-signals-0.1.0-sources.jar.sha1")
                .writeText("deadbeef")
            File(dir, "build/crow/crow-signals/0.1.0/crow-signals-0.1.0.jar.asc").delete()

            val errors =
                CentralPortalValidator.validateStagingRepo(
                    stagingDir = dir,
                    groupPrefix = "build.crow",
                    expectedVersion = "0.1.0",
                    expectedArtifacts =
                        setOf(
                            "build.crow:crow-signals",
                            "build.crow.app:build.crow.app.gradle.plugin",
                            "build.crow:crow-missing",
                        ),
                    requireSigning = true,
                )
            assertTrue(
                errors.any { "outside verified namespace 'build.crow'" in it },
                "Expected namespace error: $errors",
            )
            assertTrue(
                errors.any { "Missing or empty -javadoc.jar" in it },
                "Expected javadoc error: $errors",
            )
            assertTrue(
                errors.any { "SHA-1 checksum mismatch" in it },
                "Expected checksum error: $errors",
            )
            assertTrue(
                errors.any { "Missing PGP signature" in it && "crow-signals-0.1.0.jar.asc" in it },
                "Expected sig error: $errors",
            )
            assertTrue(
                errors.any { "Missing expected publication: build.crow:crow-missing:0.1.0" in it },
                "Expected missing pub error: $errors",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun clientUploadsUserManagedAndStopsAtValidatedThenPublishesAndPollsRepo1() {
        val dir = Files.createTempDirectory("central-lifecycle-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val expectedBearer =
                "Bearer " + Base64.getEncoder().encodeToString("tok-user:tok-pass".toByteArray())
            val statusCalls = AtomicInteger(0)
            val publishCalls = AtomicInteger(0)
            val repo1Polls = AtomicInteger(0)
            var capturedUploadQuery = ""
            var capturedAuth = ""
            var capturedUploadBody = ""

            server.createContext("/api/v1/publisher/upload") { ex ->
                capturedUploadQuery = ex.requestURI.rawQuery.orEmpty()
                capturedAuth = ex.requestHeaders.getFirst("Authorization").orEmpty()
                capturedUploadBody = ex.requestBody.readBytes().decodeToString()
                val resp = "dep-uuid-1234".toByteArray()
                ex.sendResponseHeaders(201, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/api/v1/publisher/status") { ex ->
                assertEquals("POST", ex.requestMethod)
                assertEquals(expectedBearer, ex.requestHeaders.getFirst("Authorization"))
                assertEquals("id=dep-uuid-1234", ex.requestURI.rawQuery)
                val state =
                    when (statusCalls.incrementAndGet()) {
                        1 -> "VALIDATING"
                        2 -> "VALIDATED"
                        3 -> "PUBLISHING"
                        else -> "PUBLISHED"
                    }
                val resp =
                    """{"deploymentId":"dep-uuid-1234","deploymentState":"$state"}""".toByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/api/v1/publisher/deployment/dep-uuid-1234") { ex ->
                assertEquals("POST", ex.requestMethod)
                assertEquals(expectedBearer, ex.requestHeaders.getFirst("Authorization"))
                publishCalls.incrementAndGet()
                ex.sendResponseHeaders(204, -1)
            }
            server.createContext("/maven2/") { ex ->
                assertEquals("HEAD", ex.requestMethod)
                val attempt = repo1Polls.incrementAndGet()
                // Simulate initial mirror lag: first two HEAD requests return 404, then 200.
                val code = if (attempt <= 2) 404 else 200
                ex.sendResponseHeaders(code, -1)
            }
            server.start()

            val bundle =
                File(dir, "crow-0.1.0-central-bundle.zip").apply {
                    writeBytes("PK-test".toByteArray())
                }
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val id =
                CentralPortalClient.uploadAndAwait(
                    bundleZip = bundle,
                    deploymentName = "crow-0.1.0",
                    username = "tok-user",
                    password = "tok-pass",
                    publishingType = "USER_MANAGED",
                    baseUrl = baseUrl,
                    pollIntervalMs = 10L,
                    maxWaitMs = 5_000L,
                )

            assertEquals("dep-uuid-1234", id)
            assertEquals(expectedBearer, capturedAuth)
            assertTrue("name=crow-0.1.0" in capturedUploadQuery)
            assertTrue("publishingType=USER_MANAGED" in capturedUploadQuery)
            assertTrue("name=\"bundle\"" in capturedUploadBody)
            assertTrue("PK-test" in capturedUploadBody)
            assertEquals(
                2,
                statusCalls.get(),
                "USER_MANAGED must stop polling as soon as VALIDATED is reached",
            )

            CentralPortalClient.publishDeploymentAndAwaitRepo1(
                deploymentId = id,
                username = "tok-user",
                password = "tok-pass",
                expectedArtifacts =
                    setOf("build.crow:crow-bom", "build.crow.app:build.crow.app.gradle.plugin"),
                version = "0.1.0",
                baseUrl = baseUrl,
                repo1BaseUrl = "$baseUrl/maven2",
                statusPollIntervalMs = 10L,
                statusMaxWaitMs = 5_000L,
                repo1PollIntervalMs = 10L,
                repo1MaxWaitMs = 5_000L,
            )
            assertEquals(1, publishCalls.get())
            assertEquals(4, statusCalls.get())
            assertTrue(
                repo1Polls.get() >= 4,
                "Expected retry after initial 404s on repo1: ${repo1Polls.get()}",
            )
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun aFailingStatusCheckAfterPublishIsRetriedNotFatal() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val statusCalls = AtomicInteger(0)
            server.createContext("/api/v1/publisher/deployment/dep-blip") { ex ->
                ex.sendResponseHeaders(204, -1)
            }
            server.createContext("/api/v1/publisher/status") { ex ->
                when (statusCalls.incrementAndGet()) {
                    1 -> ex.sendResponseHeaders(502, -1)
                    else -> {
                        val resp = """{"deploymentState":"PUBLISHED"}""".toByteArray()
                        ex.sendResponseHeaders(200, resp.size.toLong())
                        ex.responseBody.use { it.write(resp) }
                    }
                }
                ex.close()
            }
            server.start()
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            CentralPortalClient.publishDeploymentAndAwaitRepo1(
                deploymentId = "dep-blip",
                username = "u",
                password = "p",
                expectedArtifacts = emptySet(),
                version = "0.1.0",
                baseUrl = baseUrl,
                statusPollIntervalMs = 10L,
                statusMaxWaitMs = 5_000L,
            )
            assertEquals(2, statusCalls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun clientDropsDeploymentWithDeleteAndFailsOnHttpError() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val expectedBearer = "Bearer " + Base64.getEncoder().encodeToString("u:p".toByteArray())
            val deleted = AtomicInteger(0)
            server.createContext("/api/v1/publisher/deployment/dep-ok") { ex ->
                assertEquals("DELETE", ex.requestMethod)
                assertEquals(expectedBearer, ex.requestHeaders.getFirst("Authorization"))
                deleted.incrementAndGet()
                ex.sendResponseHeaders(204, -1)
            }
            server.createContext("/api/v1/publisher/deployment/dep-missing") { ex ->
                val body = "not found".toByteArray()
                ex.sendResponseHeaders(404, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()
            val baseUrl = "http://127.0.0.1:${server.address.port}"

            CentralPortalClient.dropDeployment(
                deploymentId = "dep-ok",
                username = "u",
                password = "p",
                baseUrl = baseUrl,
            )
            assertEquals(1, deleted.get())

            val err =
                assertFailsWith<Exception> {
                    CentralPortalClient.dropDeployment(
                        deploymentId = "dep-missing",
                        username = "u",
                        password = "p",
                        baseUrl = baseUrl,
                    )
                }
            assertTrue("HTTP 404" in err.message.orEmpty(), err.message)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun clientFailsLoudlyWhenCentralValidationFails() {
        val dir = Files.createTempDirectory("central-fail-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/api/v1/publisher/upload") { ex ->
                ex.requestBody.readBytes()
                val resp = "dep-fail-99".toByteArray()
                ex.sendResponseHeaders(201, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.createContext("/api/v1/publisher/status") { ex ->
                val resp =
                    """{"deploymentId":"dep-fail-99","deploymentState":"FAILED","errors":{"pkg":["Missing signature"]}}"""
                        .toByteArray()
                ex.sendResponseHeaders(200, resp.size.toLong())
                ex.responseBody.use { it.write(resp) }
            }
            server.start()

            val bundle =
                File(dir, "crow-0.1.0-central-bundle.zip").apply { writeBytes("PK".toByteArray()) }
            val ex =
                assertFailsWith<Exception> {
                    CentralPortalClient.uploadAndAwait(
                        bundleZip = bundle,
                        deploymentName = "crow-0.1.0",
                        username = "u",
                        password = "p",
                        baseUrl = "http://127.0.0.1:${server.address.port}",
                        pollIntervalMs = 10L,
                        maxWaitMs = 5_000L,
                    )
                }
            assertTrue(
                "Missing signature" in ex.message.orEmpty(),
                "Expected Central error details: ${ex.message}",
            )
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }
}
