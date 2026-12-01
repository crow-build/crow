package crow.build.resolve

import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Regression tests for STEP 2 fixes in `crow.build.resolve` (B1–B6, RK2, RK6, DB7). */
class ResolveAuditRegressionTest {

    private fun writeRepoFile(repo: File, rel: String, content: String) {
        val f = File(repo, rel)
        f.parentFile.mkdirs()
        f.writeText(content)
    }

    private fun createFakeJar(dest: File, entryName: String = "Marker.txt") {
        dest.parentFile.mkdirs()
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            zos.putNextEntry(ZipEntry(entryName).apply { time = 0L })
            zos.write("payload-$entryName".encodeToByteArray())
            zos.closeEntry()
        }
    }

    private fun writePomAndJar(
        repo: File,
        group: String,
        artifact: String,
        version: String,
        depsXml: String = "",
    ) {
        val base = "${group.replace('.', '/')}/$artifact/$version"
        writeRepoFile(
            repo,
            "$base/$artifact-$version.pom",
            """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>$group</groupId>
              <artifactId>$artifact</artifactId>
              <version>$version</version>
              <dependencies>$depsXml</dependencies>
            </project>
            """
                .trimIndent(),
        )
        createFakeJar(File(repo, "$base/$artifact-$version.jar"), "$artifact-$version.txt")
    }

    @Test
    fun b1_releaseResolveAfterDebugLockDoesNotLeakExtraDependencies() {
        val root = Files.createTempDirectory("crow-audit-b1-").toFile()
        try {
            val repo = File(root, "repo").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }

            writePomAndJar(repo, "com.example", "core", "1.0.0")
            writePomAndJar(repo, "build.crow", "crow-live-android", "0.1.0")

            val repoPath = repo.absolutePath.replace("\\", "/")
            val manifest =
                ManifestLoader.parseString(
                    """
                {
                  "name": "demo",
                  "package": "com.example.demo",
                  "crow": "0.1.0",
                  "repositories": ["$repoPath"],
                  "dependencies": {
                    "com.example:core": "1.0.0"
                  }
                }
                """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val resolver = MavenResolver(cacheDir = cache)
            // Debug hot-reload build adds crow-live-android as an extraDependency and saves lock.
            val debugGraph =
                resolver.resolve(
                    projectDir = proj,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidRuntime,
                    extraDependencies =
                        mapOf("build.crow:crow-live-android" to DependencySpec.Version("0.1.0")),
                )
            assertNotNull(
                debugGraph.artifacts.firstOrNull { it.ga == "build.crow:crow-live-android" }
            )

            // Subsequent release build has NO extraDependencies and MUST NOT pull crow-live-android
            // from lock!
            val releaseGraph =
                resolver.resolve(
                    projectDir = proj,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidRuntime,
                    extraDependencies = emptyMap(),
                    existingLock = debugGraph.lock,
                    locked = false,
                )
            assertNull(
                releaseGraph.artifacts.firstOrNull { it.ga == "build.crow:crow-live-android" },
                "Release resolution leaked extraDependency crow-live-android from crow.lock: ${releaseGraph.artifacts.map { it.gav }}",
            )
            assertEquals(listOf("com.example:core:1.0.0"), releaseGraph.artifacts.map { it.gav })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun b2_lockedModeEnforcesLockOnColdCacheAndRejectsUnlockedArtifacts() {
        val root = Files.createTempDirectory("crow-audit-b2-").toFile()
        try {
            val repo = File(root, "repo").apply { mkdirs() }
            val warmCache = File(root, "cache-warm").apply { mkdirs() }
            val coldCache = File(root, "cache-cold").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }

            writePomAndJar(repo, "com.example", "alpha", "1.0.0")
            val repoPath = repo.absolutePath.replace("\\", "/")
            val manifest =
                ManifestLoader.parseString(
                    """
                {
                  "name": "locked-demo",
                  "package": "com.example.locked",
                  "repositories": ["$repoPath"],
                  "dependencies": {
                    "com.example:alpha": "1.0.0"
                  }
                }
                """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val warmResolver = MavenResolver(cacheDir = warmCache)
            val initial = warmResolver.resolve(proj, manifest, ResolutionQuery.AndroidRuntime)

            // 1. Missing artifact in lock with matching manifestHash MUST fail in --locked mode
            // (not silently download!).
            val emptyArtifactsLock = initial.lock.copy(artifacts = emptyMap())
            assertFailsWith<DependencyResolutionException> {
                MavenResolver(cacheDir = coldCache)
                    .resolve(
                        projectDir = proj,
                        manifest = manifest,
                        query = ResolutionQuery.AndroidRuntime,
                        existingLock = emptyArtifactsLock,
                        locked = true,
                    )
            }

            // 2. Cold cache with valid lock succeeds by downloading locked URL and verifying
            // SHA-256 even if POM is deleted!
            File(repo, "com/example/alpha/1.0.0/alpha-1.0.0.pom").delete()
            val coldResolved =
                MavenResolver(cacheDir = coldCache)
                    .resolve(
                        projectDir = proj,
                        manifest = manifest,
                        query = ResolutionQuery.AndroidRuntime,
                        existingLock = initial.lock,
                        locked = true,
                    )
            assertEquals(listOf("com.example:alpha:1.0.0"), coldResolved.artifacts.map { it.gav })

            // 3. Cold cache with tampered binary MUST fail checksum verification in --locked mode.
            val coldCache2 = File(root, "cache-cold-2").apply { mkdirs() }
            File(repo, "com/example/alpha/1.0.0/alpha-1.0.0.jar")
                .writeBytes("tampered!".encodeToByteArray())
            assertFailsWith<DependencyResolutionException> {
                MavenResolver(cacheDir = coldCache2)
                    .resolve(
                        projectDir = proj,
                        manifest = manifest,
                        query = ResolutionQuery.AndroidRuntime,
                        existingLock = initial.lock,
                        locked = true,
                    )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun b3_transitiveExcludesWildcardDiamondIntersectionAndGhostPruning() {
        val root = Files.createTempDirectory("crow-audit-b3-").toFile()
        try {
            val repo = File(root, "repo").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }

            // 1. Star-star (*:*) exclude on com.ex:all-excluded drops all its transitives.
            writePomAndJar(repo, "com.ex", "dropped", "1.0.0")
            writePomAndJar(
                repo,
                "com.ex",
                "all-excluded",
                "1.0.0",
                """<dependency><groupId>com.ex</groupId><artifactId>dropped</artifactId><version>1.0.0</version></dependency>""",
            )

            // 2. Diamond exclude intersection:
            //    path A -> shared:1.0.0 (excludes needed)
            //    path B -> shared:1.0.0 (does NOT exclude needed)
            //    `needed` MUST be present because path B requires it!
            writePomAndJar(repo, "com.ex", "needed", "1.0.0")
            writePomAndJar(
                repo,
                "com.ex",
                "shared",
                "1.0.0",
                """<dependency><groupId>com.ex</groupId><artifactId>needed</artifactId><version>1.0.0</version></dependency>""",
            )
            writePomAndJar(
                repo,
                "com.ex",
                "path-a",
                "1.0.0",
                """
                <dependency>
                  <groupId>com.ex</groupId><artifactId>shared</artifactId><version>1.0.0</version>
                  <exclusions><exclusion><groupId>com.ex</groupId><artifactId>needed</artifactId></exclusion></exclusions>
                </dependency>
                """
                    .trimIndent(),
            )
            writePomAndJar(
                repo,
                "com.ex",
                "path-b",
                "1.0.0",
                """<dependency><groupId>com.ex</groupId><artifactId>shared</artifactId><version>1.0.0</version></dependency>""",
            )

            // 3. Ghost dependency pruning:
            //    old-holder -> upgraded:1.0.0 -> ghost:1.0.0
            //    new-holder -> upgraded:2.0.0 (no longer depends on ghost!)
            //    `ghost` MUST NOT be in resolved artifacts!
            writePomAndJar(repo, "com.ex", "ghost", "1.0.0")
            writePomAndJar(
                repo,
                "com.ex",
                "upgraded",
                "1.0.0",
                """<dependency><groupId>com.ex</groupId><artifactId>ghost</artifactId><version>1.0.0</version></dependency>""",
            )
            writePomAndJar(repo, "com.ex", "upgraded", "2.0.0")
            writePomAndJar(
                repo,
                "com.ex",
                "old-holder",
                "1.0.0",
                """<dependency><groupId>com.ex</groupId><artifactId>upgraded</artifactId><version>1.0.0</version></dependency>""",
            )
            writePomAndJar(
                repo,
                "com.ex",
                "new-holder",
                "1.0.0",
                """<dependency><groupId>com.ex</groupId><artifactId>upgraded</artifactId><version>2.0.0</version></dependency>""",
            )

            val repoPath = repo.absolutePath.replace("\\", "/")
            val manifest =
                ManifestLoader.parseString(
                    """
                {
                  "name": "graph-test",
                  "package": "com.example.graph",
                  "repositories": ["$repoPath"],
                  "dependencies": {
                    "com.ex:all-excluded": { "version": "1.0.0", "excludes": ["*:*"] },
                    "com.ex:path-a": "1.0.0",
                    "com.ex:path-b": "1.0.0",
                    "com.ex:old-holder": "1.0.0",
                    "com.ex:new-holder": "1.0.0"
                  }
                }
                """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )

            val graph =
                MavenResolver(cacheDir = cache)
                    .resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            val gas = graph.artifacts.map { it.ga }.toSet()

            assertFalse("com.ex:dropped" in gas, "*:* exclude must drop com.ex:dropped, got $gas")
            assertTrue(
                "com.ex:needed" in gas,
                "Diamond exclude intersection must keep com.ex:needed via path-b, got $gas",
            )
            assertFalse(
                "com.ex:ghost" in gas,
                "Superseded upgraded:1.0.0's ghost dependency must be pruned, got $gas",
            )
            assertEquals("2.0.0", graph.artifacts.first { it.ga == "com.ex:upgraded" }.version)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun b4_compareVersionsOrdersPrereleasesWithNumericSuffixesAndSatisfiesTotalOrder() {
        val ordered =
            listOf(
                "1.0.0-snapshot",
                "1.0.0-alpha01",
                "1.0.0-alpha02",
                "1.0.0-alpha10",
                "1.0.0-beta",
                "1.0.0-beta01",
                "1.0.0-beta02",
                "1.0.0-rc",
                "1.0.0-rc1",
                "1.0.0-rc2",
                "1.0.0-rc10",
                "1.0.0",
                "1.0.1",
                "1.1.0",
                "2.0.0-alpha01",
                "2.0.0",
            )
        // Property check: reflexivity, antisymmetry, strict monotonicity & transitivity across all
        // pairs.
        for (i in ordered.indices) {
            assertEquals(
                0,
                MavenResolver.compareVersions(ordered[i], ordered[i]),
                "Reflexivity failed for ${ordered[i]}",
            )
            for (j in i + 1 until ordered.size) {
                val a = ordered[i]
                val b = ordered[j]
                val ab = MavenResolver.compareVersions(a, b)
                val ba = MavenResolver.compareVersions(b, a)
                assertTrue(ab < 0, "Expected $a < $b, got $ab")
                assertTrue(ba > 0, "Expected $b > $a, got $ba")
            }
        }
    }

    @Test
    fun b5_cyclicBomImportDoesNotOverflowStackAndExplicitManagementWins() {
        val root = Files.createTempDirectory("crow-audit-b5-").toFile()
        try {
            val repo = File(root, "repo").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }

            // Cyclic BOM A <-> BOM B
            writeRepoFile(
                repo,
                "com/ex/bom-a/1.0.0/bom-a-1.0.0.pom",
                """
                <project>
                  <groupId>com.ex</groupId><artifactId>bom-a</artifactId><version>1.0.0</version>
                  <packaging>pom</packaging>
                  <dependencyManagement><dependencies>
                    <dependency>
                      <groupId>com.ex</groupId><artifactId>bom-b</artifactId><version>1.0.0</version>
                      <type>pom</type><scope>import</scope>
                    </dependency>
                    <dependency>
                      <groupId>com.ex</groupId><artifactId>managed</artifactId><version>1.0.0</version>
                    </dependency>
                  </dependencies></dependencyManagement>
                </project>
                """
                    .trimIndent(),
            )
            writeRepoFile(
                repo,
                "com/ex/bom-b/1.0.0/bom-b-1.0.0.pom",
                """
                <project>
                  <groupId>com.ex</groupId><artifactId>bom-b</artifactId><version>1.0.0</version>
                  <packaging>pom</packaging>
                  <dependencyManagement><dependencies>
                    <dependency>
                      <groupId>com.ex</groupId><artifactId>bom-a</artifactId><version>1.0.0</version>
                      <type>pom</type><scope>import</scope>
                    </dependency>
                  </dependencies></dependencyManagement>
                </project>
                """
                    .trimIndent(),
            )
            writeRepoFile(
                repo,
                "com/ex/consumer/1.0.0/consumer-1.0.0.pom",
                """
                <project>
                  <groupId>com.ex</groupId><artifactId>consumer</artifactId><version>1.0.0</version>
                  <dependencyManagement><dependencies>
                    <dependency>
                      <groupId>com.ex</groupId><artifactId>managed</artifactId><version>2.0.0</version>
                    </dependency>
                    <dependency>
                      <groupId>com.ex</groupId><artifactId>bom-a</artifactId><version>1.0.0</version>
                      <type>pom</type><scope>import</scope>
                    </dependency>
                  </dependencies></dependencyManagement>
                  <dependencies>
                    <dependency><groupId>com.ex</groupId><artifactId>managed</artifactId></dependency>
                  </dependencies>
                </project>
                """
                    .trimIndent(),
            )
            createFakeJar(File(repo, "com/ex/consumer/1.0.0/consumer-1.0.0.jar"))
            writePomAndJar(repo, "com.ex", "managed", "1.0.0")
            writePomAndJar(repo, "com.ex", "managed", "2.0.0")

            val repoPath = repo.absolutePath.replace("\\", "/")
            val manifest =
                ManifestLoader.parseString(
                    """
                {
                  "name": "bom-cycle",
                  "package": "com.example.bomcycle",
                  "repositories": ["$repoPath"],
                  "dependencies": {
                    "com.ex:consumer": "1.0.0"
                  }
                }
                """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )
            val graph =
                MavenResolver(cacheDir = cache)
                    .resolve(proj, manifest, ResolutionQuery.AndroidRuntime)
            val managed = assertNotNull(graph.artifacts.firstOrNull { it.ga == "com.ex:managed" })
            assertEquals(
                "2.0.0",
                managed.version,
                "Explicit earlier dependencyManagement must beat later BOM import",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun b6AndRk6_aarUnpackerNormalizesSha256HandlesPartialTargetDirAndReadsNonProRules() {
        val root = Files.createTempDirectory("crow-audit-b6-").toFile()
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val aar = File(root, "lib.aar")
            ZipOutputStream(FileOutputStream(aar)).use { zos ->
                fun add(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name).apply { time = 0L })
                    zos.write(content.encodeToByteArray())
                    zos.closeEntry()
                }
                add("AndroidManifest.xml", """<manifest package="com.ex.lib"/>""")
                add("META-INF/proguard/rules.pro", "-keep class com.ex.A\n")
                add("META-INF/proguard/extra.txt", "-keep class com.ex.B\n")
                add("META-INF/proguard/extensionless", "-keep class com.ex.C\n")
            }
            val upperSha = CrowLock.sha256Hex(aar).uppercase()
            val lowerSha = upperSha.lowercase()

            // Simulate a crashed partial unpack dir with a stale leftover file and NO .unpacked-ok
            // marker.
            val staleTarget = File(cache, "unpacked/$lowerSha").apply { mkdirs() }
            val staleFile = File(staleTarget, "stale-leftover.txt").apply { writeText("corrupt") }

            val unpacked = AarUnpacker.unpack("com.ex:lib:1.0", aar, upperSha, cache)
            assertEquals(
                lowerSha,
                unpacked.sha256,
                "UnpackedAar.sha256 must be normalized lowercase",
            )
            assertFalse(
                staleFile.exists(),
                "Stale leftover file from partial unpack must be cleaned up",
            )
            assertEquals(
                listOf("extensionless", "extra.txt", "rules.pro"),
                unpacked.proguardFiles.map { it.name },
                "All non-hidden files under META-INF/proguard/ should be collected",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rk2_relativeRepoPathResolvesAgainstProjectDirAndFileUriSupportsSpaces() {
        val root = Files.createTempDirectory("crow audit rk2 ").toFile()
        try {
            val repo = File(root, "my local repo").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val proj = File(root, "my app").apply { mkdirs() }

            writePomAndJar(repo, "com.ex", "spaced", "1.0.0")

            // 1. Relative repo path ("../my local repo") resolved relative to projectDir, NOT
            // daemon CWD.
            val manifestRel =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "rel-repo",
                      "package": "com.example.relrepo",
                      "repositories": ["../my local repo"],
                      "dependencies": {
                        "com.ex:spaced": "1.0.0"
                      }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )
            val g1 =
                MavenResolver(cacheDir = cache)
                    .resolve(proj, manifestRel, ResolutionQuery.AndroidRuntime)
            assertEquals(listOf("com.ex:spaced:1.0.0"), g1.artifacts.map { it.gav })

            // 2. Raw unencoded file: URL containing spaces.
            val rawFileUrl = "file://${repo.absolutePath}"
            val manifestFileUrl =
                ManifestLoader.parseString(
                    """
                {
                  "name": "space-uri",
                  "package": "com.example.spaceuri",
                  "repositories": ["$rawFileUrl"],
                  "dependencies": {
                    "com.ex:spaced": "1.0.0"
                  }
                }
                """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )
            val g2 =
                MavenResolver(cacheDir = cache)
                    .resolve(proj, manifestFileUrl, ResolutionQuery.AndroidRuntime)
            assertEquals(listOf("com.ex:spaced:1.0.0"), g2.artifacts.map { it.gav })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun db7_crowLockParseRejectsUnsupportedLockVersionAndMalformedEntries() {
        assertFailsWith<IllegalArgumentException> {
            CrowLock.parse(
                """{"lockVersion": 2, "manifestHash": "sha256:abc", "repositories": [], "artifacts": {}}"""
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CrowLock.parse(
                """{"lockVersion": 1, "manifestHash": "sha256:abc", "repositories": [], "artifacts": {"a:b:1": "not-an-object"}}"""
            )
        }
    }
}
