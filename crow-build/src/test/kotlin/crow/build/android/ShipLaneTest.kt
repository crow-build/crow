package crow.build.android

import com.sun.net.httpserver.HttpServer
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Comprehensive tests for Step 6 Ship Lane (`AGENTIC-CLOUD.md §5.6`):
 * - `KeystoreManager` (`crow keys new` & `crow keys export-cert`, `0700`/`0600` perms, env passwords).
 * - `AndroidBuildPipeline` (`--release --bundle --apks`, bundled `proguard-android-optimize.txt`,
 *   library Java resources under `base/root/`, 16 KB `BundleConfig`, JAR signing).
 * - `ReleasePreflight` offline checks (pass + failure modes including 4 KB vs 16 KB ELF64 `.so`).
 * - `PlayPublisher` full Google Play Android Publisher API v3 flow against a local fake HTTP server
 *   (RS256 JWT exchange, `invalid_grant` retry, `--version-code auto` probe edit + already-used retry,
 *   resumable upload, mapping skip when empty, track aliases `closed`->`alpha`/`open`->`beta`,
 *   `--confirm-production`, `--notes` BCP-47/500-char checks, `--dry-run` validate, `edits.delete`
 *   in `finally`, draft-app error mapping).
 */
class ShipLaneTest {
    private val localRepoUrl: String by lazy {
        File(requireNotNull(System.getProperty("crow.local.repo"))).toURI().toString()
    }
    private val crowVersion: String by lazy {
        requireNotNull(System.getProperty("crow.version"))
    }
    private val compilerPluginJar: File by lazy {
        File(requireNotNull(System.getProperty("crow.plugin.jar")))
    }

    @Test
    fun keysNewAndExportCertUseStrictPermissionsAndReturnFlySecretsCommand() {
        val tmp = Files.createTempDirectory("crow-keys-test-").toFile()
        try {
            val generated =
                KeystoreManager.createUploadKeystore(
                    applicationId = "io.crow.shipdemo",
                    crowHome = tmp,
                )
            assertTrue(generated.keystoreFile.isFile)
            assertEquals("upload", generated.alias)
            assertTrue(generated.certPem.contains("-----BEGIN CERTIFICATE-----"))
            // Secrets never appear in anything printed: the command reads them from files.
            assertTrue(generated.flySecretsCommand.contains("CROW_RELEASE_STORE_BASE64="))
            assertFalse(generated.password in generated.flySecretsCommand)
            assertFalse(generated.password in generated.toString())
            assertTrue(generated.flySecretsCommand.contains(generated.credentialsFile.absolutePath))
            val creds =
                java.util.Properties().apply { generated.credentialsFile.inputStream().use(::load) }
            assertEquals(generated.password, creds.getProperty("storePassword"))
            assertEquals(generated.password, creds.getProperty("keyPassword"))
            assertEquals("upload", creds.getProperty("keyAlias"))
            assertEquals(generated.keystoreFile.absolutePath, creds.getProperty("storeFile"))
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(generated.credentialsFile.toPath()),
            )
            // The release lane reads the written file as a project's keystore.properties.
            generated.credentialsFile.copyTo(File(tmp, "keystore.properties"))
            ReleaseSigningResolver.resolveRelease(
                    projectDir = tmp,
                    manifestSigning = null,
                    envLookup = { null },
                )
                .use { assertEquals(generated.keystoreFile, it.credentials.keystoreFile) }

            // Verify 0600 on keystore file and 0700 on keys dir on POSIX.
            val filePerms = Files.getPosixFilePermissions(generated.keystoreFile.toPath())
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                filePerms,
            )
            val dirPerms = Files.getPosixFilePermissions(generated.keystoreFile.parentFile.toPath())
            assertEquals(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
                dirPerms,
            )

            // Refuses to overwrite without --overwrite.
            assertFailsWith<IllegalStateException> {
                KeystoreManager.createUploadKeystore("io.crow.shipdemo", crowHome = tmp)
            }

            // Export cert to file matches.
            val pemOut = File(tmp, "upload_cert.pem")
            val exported =
                KeystoreManager.exportUploadCertificate(
                    keystoreFile = generated.keystoreFile,
                    alias = generated.alias,
                    storePassword = generated.password,
                    outFile = pemOut,
                )
            assertEquals(generated.certPem, exported)
            assertEquals(generated.certPem, pemOut.readText())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun buildReleaseBundleAndApksPassesOfflinePreflightAndChecksElfAlignment() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-aab-e2e-").toFile()
        try {
            val scaffolded =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "ship-demo",
                        packageName = "io.crow.shipdemo",
                        designSystem = ProjectScaffolder.DesignSystem.None,
                        cwd = root,
                    ),
                    crowVersion = crowVersion,
                )
            val proj = scaffolded.projectDir
            val crowJsonc = File(proj, "crow.jsonc")
            crowJsonc.writeText(
                crowJsonc
                    .readText()
                    .replaceFirst(
                        "{",
                        "{\n  \"repositories\": [\"$localRepoUrl\", \"https://repo1.maven.org/maven2\", \"https://dl.google.com/dl/android/maven2\"],",
                    )
            )

            val keys =
                KeystoreManager.createUploadKeystore(
                    applicationId = "io.crow.shipdemo",
                    crowHome = File(root, "crow-home"),
                )
            val cacheDir = MavenResolver.defaultCacheDir()
            val buildRes =
                AndroidBuildPipeline()
                    .build(
                        projectDir = proj,
                        options =
                            AndroidBuildOptions(
                                release = true,
                                minify = true,
                                bundle = true,
                                apks = true,
                                androidSdkDir = sdkTools.sdkDir,
                                cacheDir = cacheDir,
                                crowCompilerPluginJar = compilerPluginJar,
                                env =
                                    mapOf(
                                        "CROW_RELEASE_STORE_BASE64" to
                                            java.util.Base64.getEncoder()
                                                .encodeToString(keys.keystoreFile.readBytes()),
                                        "CROW_RELEASE_STORE_PASSWORD" to keys.password,
                                        "CROW_RELEASE_KEY_ALIAS" to keys.alias,
                                        "CROW_RELEASE_KEY_PASSWORD" to keys.password,
                                    ),
                            ),
                    )
            assertTrue(buildRes.ok, "Release bundle build failed: ${buildRes.errorMessage}\n${buildRes.diagnostics}")
            val aab = assertNotNull(buildRes.aabFile)
            val apks = assertNotNull(buildRes.apksFile)
            assertTrue(aab.isFile && aab.length() > 1024)
            assertTrue(apks.isFile && apks.length() > 1024)
            assertNotNull(buildRes.mappingFile)

            // Verify AAB structure: manifest, resources.pb, dex, BundleConfig.pb, JAR signature.
            ZipFile(aab).use { zf ->
                val names = zf.entries().asSequence().map { it.name }.toSet()
                assertTrue("base/manifest/AndroidManifest.xml" in names)
                assertTrue("base/resources.pb" in names)
                assertTrue("BundleConfig.pb" in names)
                assertTrue(names.any { it.startsWith("base/dex/classes") && it.endsWith(".dex") })
                assertTrue(names.any { it.startsWith("META-INF/") && it.endsWith(".SF") })
            }

            // Offline preflight passes on the signed release AAB.
            val report = ReleasePreflight.checkBundle(aab, cacheDir)
            assertTrue(report.ok, "Expected preflight pass:\n${report.summary()}")

            // Preflight catches debuggable, com.example.*, and targetSdk < 35.
            val badManifest =
                """<manifest package="com.example.bad" android:versionCode="1"><uses-sdk android:targetSdkVersion="33"/><application android:debuggable="true"/></manifest>"""
            val failedReport =
                ReleasePreflight.checkBundle(
                    aabFile = aab,
                    cacheDir = cacheDir,
                    manifestXmlOverride = badManifest,
                )
            assertFalse(failedReport.ok)
            val failedNames = failedReport.checks.filter { !it.ok }.map { it.name }.toSet()
            assertTrue("not-debuggable" in failedNames)
            assertTrue("launcher-icon" in failedNames)
            assertTrue("application-id" in failedNames)
            assertTrue("target-sdk" in failedNames)

            // Verify ELF64 16 KB vs 4 KB PT_LOAD alignment parser.
            assertEquals(16_384L, ReleasePreflight.readElf64MinLoadAlignment(syntheticElf64(16_384L)))
            assertEquals(4_096L, ReleasePreflight.readElf64MinLoadAlignment(syntheticElf64(4_096L)))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun playPublisherFullFlowAutoVersionCodeDryRunErrorMappingAndCleanup() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pkcs8Pem =
            "-----BEGIN PRIVATE KEY-----\n" +
                Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded) +
                "\n-----END PRIVATE KEY-----\n"
        val account = PlayServiceAccount("crow-bot@example.com", pkcs8Pem)

        val requests = CopyOnWriteArrayList<String>()
        val editSeq = AtomicInteger(0)
        val tokenFailOnce = AtomicInteger(1)
        val alreadyUsedOnce = AtomicInteger(1)
        var simulateDraftAppError = false
        var lastTrackBody = ""

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val base = "http://127.0.0.1:$port"

        server.createContext("/token") { ex ->
            requests += "POST /token"
            ex.requestBody.readBytes()
            if (tokenFailOnce.getAndDecrement() > 0) {
                val body = """{"error":"invalid_grant","error_description":"Invalid JWT: Token must be a short-lived token"}"""
                ex.sendResponseHeaders(400, body.length.toLong())
                ex.responseBody.use { it.write(body.encodeToByteArray()) }
            } else {
                val body = """{"access_token":"ya29.fake-token","token_type":"Bearer","expires_in":3600}"""
                ex.sendResponseHeaders(200, body.length.toLong())
                ex.responseBody.use { it.write(body.encodeToByteArray()) }
            }
        }

        server.createContext("/upload/") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            requests += "${ex.requestMethod} $path?$query"
            val bodyBytes = ex.requestBody.readBytes()
            when {
                path.endsWith("/bundles") && ex.requestMethod == "POST" -> {
                    ex.responseHeaders.add("Location", "$base/upload/session/1")
                    ex.sendResponseHeaders(200, 0)
                    ex.responseBody.close()
                }
                path == "/upload/session/1" && ex.requestMethod == "PUT" -> {
                    val vcText = bodyBytes.decodeToString().removePrefix("AAB-VC-").trim()
                    val vc = vcText.toIntOrNull() ?: 1
                    if (alreadyUsedOnce.getAndDecrement() > 0) {
                        val err = """{"error":{"code":403,"message":"Version code $vc has already been used."}}"""
                        ex.sendResponseHeaders(403, err.length.toLong())
                        ex.responseBody.use { it.write(err.encodeToByteArray()) }
                    } else {
                        val reply = """{"versionCode":$vc,"sha256":"deadbeef"}"""
                        ex.sendResponseHeaders(200, reply.length.toLong())
                        ex.responseBody.use { it.write(reply.encodeToByteArray()) }
                    }
                }
                path.contains("/deobfuscationFiles/proguard") -> {
                    val reply = """{"deobfuscationFile":{"symbolType":"proguard"}}"""
                    ex.sendResponseHeaders(200, reply.length.toLong())
                    ex.responseBody.use { it.write(reply.encodeToByteArray()) }
                }
                else -> {
                    ex.sendResponseHeaders(404, 0)
                    ex.responseBody.close()
                }
            }
        }

        server.createContext("/api/") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            val method = ex.requestMethod
            val body = ex.requestBody.readBytes().decodeToString()
            requests += "$method $path${if (query.isNotEmpty()) "?$query" else ""}"
            when {
                method == "POST" && path.endsWith("/edits") -> {
                    val id = "edit-${editSeq.incrementAndGet()}"
                    val reply = """{"id":"$id","expiryTimeSeconds":"9999999999"}"""
                    ex.sendResponseHeaders(200, reply.length.toLong())
                    ex.responseBody.use { it.write(reply.encodeToByteArray()) }
                }
                method == "GET" && path.endsWith("/tracks") -> {
                    val reply = """{"tracks":[{"track":"internal","releases":[{"versionCodes":["10","12"]}]}]}"""
                    ex.sendResponseHeaders(200, reply.length.toLong())
                    ex.responseBody.use { it.write(reply.encodeToByteArray()) }
                }
                method == "PUT" && path.contains("/tracks/") -> {
                    lastTrackBody = body
                    if (simulateDraftAppError) {
                        val err = """{"error":{"code":400,"message":"Only releases with status draft may be created on draft app."}}"""
                        ex.sendResponseHeaders(400, err.length.toLong())
                        ex.responseBody.use { it.write(err.encodeToByteArray()) }
                    } else {
                        ex.sendResponseHeaders(200, body.length.toLong())
                        ex.responseBody.use { it.write(body.encodeToByteArray()) }
                    }
                }
                method == "POST" && (path.endsWith(":validate") || path.endsWith(":commit")) -> {
                    val reply = """{"id":"ok"}"""
                    ex.sendResponseHeaders(200, reply.length.toLong())
                    ex.responseBody.use { it.write(reply.encodeToByteArray()) }
                }
                method == "DELETE" && path.contains("/edits/") -> {
                    ex.sendResponseHeaders(204, -1)
                }
                else -> {
                    ex.sendResponseHeaders(404, 0)
                    ex.responseBody.close()
                }
            }
        }
        server.start()

        val tmp = Files.createTempDirectory("crow-play-test-").toFile()
        try {
            val publisher = PlayPublisher()

            // Local validation guards (zero network calls).
            assertFailsWith<IllegalArgumentException> {
                publisher.validateOptions(
                    PlayPublishOptions("io.crow.demo", track = "production", confirmProduction = false)
                )
            }
            assertFailsWith<IllegalArgumentException> {
                publisher.validateOptions(
                    PlayPublishOptions(
                        "io.crow.demo",
                        notes = listOf(PlayReleaseNote("not_a_tag!", "ok")),
                    )
                )
            }
            assertFailsWith<IllegalArgumentException> {
                publisher.validateOptions(
                    PlayPublishOptions(
                        "io.crow.demo",
                        notes = listOf(PlayReleaseNote("en-US", "x".repeat(501))),
                    )
                )
            }
            assertEquals("alpha", publisher.validateOptions(PlayPublishOptions("io.crow.demo", track = "closed")))
            assertEquals("beta", publisher.validateOptions(PlayPublishOptions("io.crow.demo", track = "open")))

            val mappingFile = File(tmp, "mapping.txt").apply { writeText("a -> b:\n") }
            val builtCodes = ArrayList<Int?>()

            // 1. Auto versionCode + JWT invalid_grant retry + already-used retry + mapping + commit.
            val res =
                publisher.publish(
                    serviceAccount = account,
                    options =
                        PlayPublishOptions(
                            applicationId = "io.crow.demo",
                            track = "closed", // alias -> alpha
                            rollout = 0.25,
                            notes = listOf(PlayReleaseNote("en-US", "Bug fixes")),
                            changesNotSentForReview = true,
                            autoVersionCode = true,
                            apiBaseUrl = "$base/api",
                            uploadBaseUrl = "$base/upload",
                            tokenUriOverride = "$base/token",
                        ),
                ) { vc ->
                    builtCodes += vc
                    val aab = File(tmp, "app-$vc.aab").apply { writeText("AAB-VC-$vc") }
                    PlayBuildArtifact(aab, mappingFile, vc)
                }

            assertTrue(res.ok)
            assertTrue(res.committed)
            assertTrue(res.mappingUploaded)
            assertEquals("alpha", res.track)
            assertEquals("inProgress", res.status)
            // Highest on Play was 12 -> tried 13 (already used -> deleted edit) -> succeeded on 14!
            assertEquals(listOf<Int?>(13, 14), builtCodes)
            assertEquals(14, res.versionCode)
            assertTrue(lastTrackBody.contains("0.25"), lastTrackBody)
            assertTrue(lastTrackBody.contains("Bug fixes"), lastTrackBody)
            // Probe edit (edit-1) and failed edit (edit-2) were BOTH deleted!
            assertTrue("DELETE /api/applications/io.crow.demo/edits/edit-1" in requests, requests.toString())
            assertTrue("DELETE /api/applications/io.crow.demo/edits/edit-2" in requests, requests.toString())
            assertTrue(
                "POST /api/applications/io.crow.demo/edits/edit-3:commit?changesNotSentForReview=true" in requests,
                requests.toString(),
            )

            // 2. Dry run validates, skips empty mapping, deletes edit, and never commits.
            requests.clear()
            val emptyMapping = File(tmp, "empty-mapping.txt").apply { writeText("") }
            val dryRes =
                publisher.publish(
                    serviceAccount = account,
                    options =
                        PlayPublishOptions(
                            applicationId = "io.crow.demo",
                            track = "internal",
                            dryRun = true,
                            apiBaseUrl = "$base/api",
                            uploadBaseUrl = "$base/upload",
                            tokenUriOverride = "$base/token",
                        ),
                ) {
                    val aab = File(tmp, "dry.aab").apply { writeText("AAB-VC-15") }
                    PlayBuildArtifact(aab, emptyMapping, 15)
                }
            assertTrue(dryRes.dryRun)
            assertFalse(dryRes.committed)
            assertFalse(dryRes.mappingUploaded)
            assertTrue(requests.any { it.endsWith(":validate") }, requests.toString())
            assertTrue(requests.any { it.startsWith("DELETE /api/applications/io.crow.demo/edits/") })
            assertFalse(requests.any { it.endsWith(":commit") })

            // 3. Draft-app error mapping + edits.delete in finally.
            requests.clear()
            simulateDraftAppError = true
            val draftErr =
                assertFailsWith<IllegalStateException> {
                    publisher.publish(
                        serviceAccount = account,
                        options =
                            PlayPublishOptions(
                                applicationId = "io.crow.demo",
                                track = "internal",
                                apiBaseUrl = "$base/api",
                                uploadBaseUrl = "$base/upload",
                                tokenUriOverride = "$base/token",
                            ),
                    ) {
                        val aab = File(tmp, "draft.aab").apply { writeText("AAB-VC-16") }
                        PlayBuildArtifact(aab, null, 16)
                    }
                }
            assertTrue(draftErr.message.orEmpty().contains("--draft"), draftErr.message)
            assertTrue(requests.any { it.startsWith("DELETE /api/applications/io.crow.demo/edits/") })
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }
    }

    private fun syntheticElf64(pAlign: Long): ByteArray {
        val bytes = ByteArray(128)
        bytes[0] = 0x7F
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 2 // ELF64
        bytes[5] = 1 // little-endian
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong(32, 64L) // e_phoff = 64
        buf.putShort(54, 56) // e_phentsize = 56
        buf.putShort(56, 1) // e_phnum = 1
        // Program header at offset 64: p_type = 1 (PT_LOAD), p_align at +48 = pAlign
        buf.putInt(64, 1)
        buf.putLong(64 + 48, pAlign)
        return bytes
    }
}
