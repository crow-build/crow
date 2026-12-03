package crow.build.resolve

import com.sun.net.httpserver.HttpServer
import crow.build.android.TestRunner
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope

/**
 * End-to-end `crow test` integration test (DX-TESTING-0.1.1.md §1.4) proving a plain-JVM test
 * using `crow.runtime.TestProcessHost`, `TestAppHost`, and `TestNavRuntime` resolves
 * `"build.crow:crow-runtime-test": "bom"` and executes cleanly under [TestRunner] without Gradle
 * or Robolectric.
 */
class RuntimeTestUnderCrowTestTest {
    @Test
    fun testProcessHostRunsUnderCrowTest() {
        val signalsJar = File(requireNotNull(System.getProperty("crow.signals.jar")))
        val runtimeJar = File(requireNotNull(System.getProperty("crow.runtime.jar")))
        val runtimeTestJar = File(requireNotNull(System.getProperty("crow.runtime.test.jar")))
        val coroutinesJar =
            File(CoroutineScope::class.java.protectionDomain.codeSource.location.toURI())
        assertTrue(signalsJar.isFile, "Missing crow-signals jar: $signalsJar")
        assertTrue(runtimeJar.isFile, "Missing crow-runtime jar: $runtimeJar")
        assertTrue(runtimeTestJar.isFile, "Missing crow-runtime-test jar: $runtimeTestJar")
        assertTrue(coroutinesJar.isFile, "Missing kotlinx-coroutines jar: $coroutinesJar")

        val root = Files.createTempDirectory("crow-runtime-test-runner-").toFile()
        try {
            val repo = File(root, "repo").apply { mkdirs() }
            val crowVer = "0.1.1"
            val coroutinesVer = "1.10.2"

            stageArtifact(
                repo = repo,
                group = "org.jetbrains.kotlinx",
                artifact = "kotlinx-coroutines-core-jvm",
                version = coroutinesVer,
                jar = coroutinesJar,
                deps = emptyList(),
            )
            stageArtifact(
                repo = repo,
                group = "build.crow",
                artifact = "crow-signals",
                version = crowVer,
                jar = signalsJar,
                deps = listOf("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:$coroutinesVer"),
            )
            stageArtifact(
                repo = repo,
                group = "build.crow",
                artifact = "crow-runtime",
                version = crowVer,
                jar = runtimeJar,
                deps = listOf("build.crow:crow-signals:$crowVer"),
            )
            stageArtifact(
                repo = repo,
                group = "build.crow",
                artifact = "crow-runtime-test",
                version = crowVer,
                jar = runtimeTestJar,
                deps =
                    listOf(
                        "build.crow:crow-signals:$crowVer",
                        "build.crow:crow-runtime:$crowVer",
                    ),
            )
            stageBom(
                repo = repo,
                version = crowVer,
                artifacts = listOf("crow-signals", "crow-runtime", "crow-runtime-test"),
            )

            withHttpRepo(repo) { url ->
                val proj = File(root, "app").apply { mkdirs() }
                val cache = File(root, "cache").apply { mkdirs() }
                File(proj, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "schemaVersion": 1,
                          "name": "runtime-test-app",
                          "package": "com.example.rt",
                          "crow": "$crowVer",
                          "repositories": ["$url"],
                          "dependencies": {
                            "build.crow:crow-runtime": "bom"
                          },
                          "testDependencies": {
                            "build.crow:crow-runtime-test": "bom"
                          }
                        }
                        """
                            .trimIndent()
                    )
                File(proj, "src/main/kotlin/com/example/rt/SessionStore.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        package com.example.rt

                        import crow.runtime.ProcessHost
                        import crow.runtime.ProcessKey

                        object SessionStore {
                            val key = ProcessKey<String>("session.user")
                            fun currentUser(host: ProcessHost): String =
                                host.getOrPut(key) { "guest" }
                        }
                        """
                            .trimIndent()
                    )
                }
                File(proj, "src/test/kotlin/com/example/rt/SessionStoreTest.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        package com.example.rt

                        import crow.runtime.BackStack
                        import crow.runtime.PermissionStatus
                        import crow.runtime.TestAppHost
                        import crow.runtime.TestNavRuntime
                        import crow.runtime.TestProcessHost
                        import crow.runtime.onPermissionResult
                        import kotlin.test.Test
                        import kotlin.test.assertEquals
                        import kotlin.test.assertTrue

                        class SessionStoreTest {
                            @Test
                            fun usesTestProcessHostAndTestAppHostAndNavRuntime() {
                                TestProcessHost().use { process ->
                                    assertEquals("guest", SessionStore.currentUser(process))
                                    process.put(SessionStore.key, "ada")
                                    assertEquals("ada", SessionStore.currentUser(process))

                                    val events = ArrayList<Map<String, PermissionStatus>>()
                                    val stop = process.onPermissionResult { events += it }
                                    val appHost = TestAppHost(processHost = process)
                                    appHost.setPermission(
                                        "android.permission.POST_NOTIFICATIONS",
                                        PermissionStatus.Denied,
                                        onPromptResult = PermissionStatus.Granted,
                                    )
                                    appHost.requestPermission("android.permission.POST_NOTIFICATIONS") {}
                                    stop()
                                    assertEquals(1, events.size)
                                }

                                TestNavRuntime().use { rt ->
                                    val stack = BackStack("Home")
                                    rt.mountNavHost(stack) { entry, scope ->
                                        (scope as TestNavRuntime.TestStage).label = entry.route
                                    }
                                    stack.push("Detail")
                                    rt.flush()
                                    assertTrue(rt.back())
                                    assertEquals("Home", stack.top.route)
                                }
                            }
                        }
                        """
                            .trimIndent()
                    )
                }

                val result =
                    TestRunner()
                        .run(
                            proj,
                            TestRunner.Options(cacheDir = cache, crowCompilerPluginJar = null),
                        )
                assertTrue(
                    result.ok,
                    "Expected crow test with TestProcessHost to pass: ${result.errorMessage}\n${result.cases}\n${result.diagnostics}",
                )
                assertEquals(1, result.passed)
                assertEquals(0, result.failed)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun stageArtifact(
        repo: File,
        group: String,
        artifact: String,
        version: String,
        jar: File,
        deps: List<String>,
    ) {
        val dir = File(repo, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
        val depXml =
            deps.joinToString("\n") { coord ->
                val (g, a, v) = coord.split(':')
                "<dependency><groupId>$g</groupId><artifactId>$a</artifactId><version>$v</version><scope>compile</scope></dependency>"
            }
        File(dir, "$artifact-$version.pom")
            .writeText(
                """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>$group</groupId>
                  <artifactId>$artifact</artifactId>
                  <version>$version</version>
                  <dependencies>$depXml</dependencies>
                </project>
                """
                    .trimIndent()
            )
        jar.copyTo(File(dir, "$artifact-$version.jar"), overwrite = true)
    }

    private fun stageBom(repo: File, version: String, artifacts: List<String>) {
        val dir = File(repo, "build/crow/crow-bom/$version").apply { mkdirs() }
        val entries =
            artifacts.joinToString("\n") { a ->
                "<dependency><groupId>build.crow</groupId><artifactId>$a</artifactId><version>$version</version></dependency>"
            }
        File(dir, "crow-bom-$version.pom")
            .writeText(
                """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>build.crow</groupId>
                  <artifactId>crow-bom</artifactId>
                  <version>$version</version>
                  <packaging>pom</packaging>
                  <dependencyManagement><dependencies>$entries</dependencies></dependencyManagement>
                </project>
                """
                    .trimIndent()
            )
    }

    private fun withHttpRepo(repo: File, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val rel = ex.requestURI.path.removePrefix("/")
            val f = File(repo, rel)
            if (f.isFile) {
                val bytes = f.readBytes()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } else {
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }
}
