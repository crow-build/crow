package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.resolve.CrowLock
import crow.build.resolve.ResolvedArtifact
import crow.build.resolve.ResolvedGraph
import crow.build.resolve.UnpackedAar
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files
import java.util.Properties
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TestResourcesBuilderTest {
    @Test
    fun buildsLinksAssetsAndCachesByContentHash() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-test-res-").toFile()
        try {
            val proj = File(root, "app").apply { mkdirs() }
            val cacheDir = File(root, "cache").apply { mkdirs() }
            File(proj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "res-test",
                      "package": "com.example.restest",
                      "android": {
                        "applicationId": "com.example.restest",
                        "minSdk": 26,
                        "compileSdk": 36,
                        "targetSdk": 36
                      }
                    }
                    """
                        .trimIndent()
                )
            File(proj, "src/main/res/values/strings.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """<resources><string name="app_greeting">Hello Crow</string></resources>"""
                )
            }
            File(proj, "src/main/assets/app-only.txt").apply {
                parentFile.mkdirs()
                writeText("from-app")
            }
            File(proj, "src/main/assets/shared.txt").apply {
                parentFile.mkdirs()
                writeText("app-wins")
            }

            val aarDir = File(root, "aar-symbols").apply { mkdirs() }
            val aarManifest =
                File(aarDir, "AndroidManifest.xml").apply {
                    writeText("""<manifest package="crow.symbols"/>""")
                }
            val aarAssets =
                File(aarDir, "assets").apply {
                    mkdirs()
                    File(this, "fonts/symbols.ttf").apply {
                        parentFile.mkdirs()
                        writeText("fake-ttf-bytes")
                    }
                    File(this, "shared.txt").writeText("aar-loses")
                }
            val fakeAarJar = File(aarDir, "classes.jar").apply { writeBytes(ByteArray(0)) }
            val fakeAarFile = File(aarDir, "crow-symbols.aar").apply { writeText("aar-v1") }
            val unpackedAar =
                UnpackedAar(
                    coordinate = "build.crow:crow-symbols:0.1.0",
                    sha256 = CrowLock.sha256Hex(fakeAarFile),
                    rootDir = aarDir,
                    jars = listOf(fakeAarJar),
                    resDir = null,
                    manifestFile = aarManifest,
                    rTxtFile = null,
                    proguardFiles = emptyList(),
                    jniDir = null,
                    assetsDir = aarAssets,
                )
            val resolved =
                ResolvedGraph(
                    lock =
                        CrowLock(
                            manifestHash = "test",
                            repositories = emptyList(),
                            artifacts = emptyMap(),
                        ),
                    artifacts =
                        listOf(
                            ResolvedArtifact(
                                group = "build.crow",
                                artifact = "crow-symbols",
                                version = "0.1.0",
                                packaging = "aar",
                                url = "https://example.invalid/crow-symbols-0.1.0.aar",
                                sha256 = unpackedAar.sha256,
                                localFile = fakeAarFile,
                                metadataKind = "pom",
                                dependencies = emptyList(),
                                unpackedAar = unpackedAar,
                            )
                        ),
                    localProjects = emptyList(),
                )

            val manifest = ManifestLoader.load(proj).manifest
            val first =
                TestResourcesBuilder.build(
                    projectDir = proj,
                    manifest = manifest,
                    resolved = resolved,
                    mainSources = emptyList(),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = cacheDir,
                )

            assertFalse(first.cacheHit, "First build should not be a cache hit")
            assertTrue(first.mergedManifest.isFile)
            assertTrue(first.resourceApk.isFile)
            assertTrue(first.rClassesJar.isFile)

            // Verify merged assets exist inside test-resources.ap_ AND app overrides AAR.
            ZipFile(first.resourceApk).use { zip ->
                val fontEntry = zip.getEntry("assets/fonts/symbols.ttf")
                assertNotNull(fontEntry, "AAR asset fonts/symbols.ttf must be linked into .ap_")
                assertEquals("fake-ttf-bytes", zip.getInputStream(fontEntry).reader().readText())

                val sharedEntry = zip.getEntry("assets/shared.txt")
                assertNotNull(sharedEntry, "Merged shared.txt must be in .ap_")
                assertEquals("app-wins", zip.getInputStream(sharedEntry).reader().readText())

                val appEntry = zip.getEntry("assets/app-only.txt")
                assertNotNull(appEntry, "App asset must be in .ap_")
            }

            // Verify test_config.properties and fallback robolectric.properties.
            val testConfigFile =
                File(first.testConfigClasspathDir, "com/android/tools/test_config.properties")
            assertTrue(testConfigFile.isFile)
            val props = Properties().apply { testConfigFile.inputStream().use(::load) }
            assertEquals("com.example.restest", props.getProperty("android_custom_package"))
            assertEquals(
                first.mergedManifest.absolutePath,
                props.getProperty("android_merged_manifest"),
            )
            assertEquals(first.resourceApk.absolutePath, props.getProperty("android_resource_apk"))
            assertEquals(
                first.mergedAssetsDir.absolutePath,
                props.getProperty("android_merged_assets"),
            )

            val fallbackRobo = File(first.fallbackRobolectricConfigDir, "robolectric.properties")
            assertTrue(fallbackRobo.isFile)
            val roboProps = Properties().apply { fallbackRobo.inputStream().use(::load) }
            assertEquals("34", roboProps.getProperty("sdk"))
            assertEquals("NATIVE", roboProps.getProperty("graphicsMode"))

            // Second build with unchanged inputs is a content-hash cache hit.
            val second =
                TestResourcesBuilder.build(
                    projectDir = proj,
                    manifest = manifest,
                    resolved = resolved,
                    mainSources = emptyList(),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = cacheDir,
                )
            assertTrue(second.cacheHit, "Unchanged inputs must hit content-hash cache")

            // Mutating an asset invalidates the content hash and rebuilds.
            File(proj, "src/main/assets/app-only.txt").writeText("from-app-v2")
            val third =
                TestResourcesBuilder.build(
                    projectDir = proj,
                    manifest = manifest,
                    resolved = resolved,
                    mainSources = emptyList(),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = cacheDir,
                )
            assertFalse(third.cacheHit, "Asset edit must invalidate cache")
            ZipFile(third.resourceApk).use { zip ->
                val entry = zip.getEntry("assets/app-only.txt")
                assertNotNull(entry)
                assertEquals("from-app-v2", zip.getInputStream(entry).reader().readText())
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
