package crow.build.android

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManifestMergerAndRClassTest {
    @Test
    fun mergesManifestsSubstitutesApplicationIdAndFailsFastOnToolsDirectives() {
        val generated =
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <uses-permission android:name="android.permission.INTERNET" />
                <application android:label="Coffee" android:supportsRtl="true">
                    <activity android:name="com.example.coffee.CrowMainActivity" android:exported="true" />
                </application>
            </manifest>
            """
                .trimIndent()

        val libAar =
            LibraryManifestInput(
                sourceLabel = "AAR com.example:push:1.0 AndroidManifest.xml",
                xml =
                    """
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.push">
                        <uses-permission android:name="android.permission.INTERNET" />
                        <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
                        <queries>
                            <intent><action android:name="android.intent.action.VIEW" /></intent>
                        </queries>
                        <application>
                            <provider
                                android:name=".InitProvider"
                                android:authorities="${'$'}{applicationId}.push-init"
                                android:exported="false" />
                        </application>
                    </manifest>
                    """
                        .trimIndent(),
            )

        val merged =
            ManifestMerger.merge(
                applicationId = "com.example.coffee",
                minSdk = 26,
                targetSdk = 36,
                versionCode = 3,
                versionName = "1.0.3",
                generatedManifestXml = generated,
                libraryManifests = listOf(libAar),
            )
        assertTrue("""package="com.example.coffee"""" in merged, merged)
        assertTrue("""android:minSdkVersion="26"""" in merged, merged)
        assertTrue("""android:targetSdkVersion="36"""" in merged, merged)
        assertTrue("""android:authorities="com.example.coffee.push-init"""" in merged, merged)
        assertTrue("""android:name="com.example.push.InitProvider"""" in merged, merged)
        assertTrue("android.permission.POST_NOTIFICATIONS" in merged, merged)
        // INTERNET deduplicated (appears once)
        assertEquals(1, Regex("android\\.permission\\.INTERNET").findAll(merged).count())

        // Fail fast on unsupported tools:* directives!
        val badLib =
            LibraryManifestInput(
                sourceLabel = "AAR com.bad:lib:1.0 AndroidManifest.xml",
                xml =
                    """
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                              xmlns:tools="http://schemas.android.com/tools"
                              package="com.bad.lib">
                        <application tools:replace="android:allowBackup" android:allowBackup="true" />
                    </manifest>
                    """
                        .trimIndent(),
            )
        val ex =
            assertFailsWith<ManifestMergeException> {
                ManifestMerger.merge(
                    applicationId = "com.example.coffee",
                    minSdk = 26,
                    targetSdk = 36,
                    versionCode = 1,
                    versionName = "1.0",
                    generatedManifestXml = generated,
                    libraryManifests = listOf(badLib),
                )
            }
        assertTrue("tools:replace" in ex.message.orEmpty(), ex.message)
        assertTrue("com.bad:lib:1.0" in ex.message.orEmpty(), ex.message)
    }

    @Test
    fun emitsValidRClassBytecodeWithScalarsStyleableArraysAndNonFinalLibFields() {
        val rTxt =
            """
            int string app_name 0x7f050001
            int id root_container 0x7f040002
            int[] styleable CrowCard { 0x7f010001, 0x7f010002, 0x010100d4 }
            int styleable CrowCard_elevation 0
            int styleable CrowCard_cornerRadius 1
            int[] styleable EmptyStyleable { }
            """
                .trimIndent()

        val entries = RClassEmitter.parseRTxt(rTxt)
        val appClasses = RClassEmitter.emitClasses("com.example.rtest", entries, nonFinal = false)
        val libClasses = RClassEmitter.emitClasses("com.example.rlib", entries, nonFinal = true)

        val loader =
            object : ClassLoader(this::class.java.classLoader) {
                private val map =
                    (appClasses + libClasses).mapKeys { (k, _) ->
                        k.removeSuffix(".class").replace('/', '.')
                    }

                override fun findClass(name: String): Class<*> {
                    val bytes = map[name] ?: throw ClassNotFoundException(name)
                    return defineClass(name, bytes, 0, bytes.size)
                }
            }

        val rString = loader.loadClass("com.example.rtest.R\$string")
        val appNameField = rString.getField("app_name")
        assertTrue(Modifier.isFinal(appNameField.modifiers), "App R scalar field should be final")
        assertEquals(0x7f050001, appNameField.getInt(null))

        val rStyleable = loader.loadClass("com.example.rtest.R\$styleable")
        val cardArr = rStyleable.getField("CrowCard").get(null) as IntArray
        assertContentEquals(intArrayOf(0x7f010001, 0x7f010002, 0x010100d4), cardArr)
        assertEquals(0, rStyleable.getField("CrowCard_elevation").getInt(null))
        assertEquals(1, rStyleable.getField("CrowCard_cornerRadius").getInt(null))
        val emptyArr = rStyleable.getField("EmptyStyleable").get(null) as IntArray
        assertEquals(0, emptyArr.size)

        // Library R class uses non-final fields initialized via <clinit> so kotlinc never inlines
        // IDs.
        val libString = loader.loadClass("com.example.rlib.R\$string")
        val libAppName = libString.getField("app_name")
        assertFalse(
            Modifier.isFinal(libAppName.modifiers),
            "Library R scalar field must be non-final",
        )
        assertEquals(0x7f050001, libAppName.getInt(null))
    }

    @Test
    fun apkPackagerAlignsResourcesTo4BytesAndNativeSoLibsTo16Kb() {
        val dir = Files.createTempDirectory("crow-apk-align-").toFile()
        try {
            val baseApk = File(dir, "base.apk")
            ZipOutputStream(FileOutputStream(baseApk)).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml").apply { time = 0L })
                zos.write("manifest-bytes".encodeToByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("resources.arsc").apply { time = 0L })
                zos.write(ByteArray(128) { 0x42 })
                zos.closeEntry()
            }
            val dex = File(dir, "classes.dex").apply { writeBytes(ByteArray(64) { 0x11 }) }
            val jniDir = File(dir, "jni").apply { mkdirs() }
            File(jniDir, "arm64-v8a/libcrowui.so").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(256) { 0x7F })
            }

            val outApk =
                ApkPackager.packageApk(
                    baseApk = baseApk,
                    dexFiles = listOf(dex),
                    jniDirs = listOf(jniDir),
                    outputUnsignedApk = File(dir, "aligned.apk"),
                )

            val entries = readLocalEntryHeaders(outApk)
            val arsc = entries["resources.arsc"] ?: error("Missing resources.arsc")
            val so = entries["lib/arm64-v8a/libcrowui.so"] ?: error("Missing libcrowui.so")
            assertEquals(
                0L,
                arsc.dataOffset % 4L,
                "resources.arsc must be 4-byte aligned, was ${arsc.dataOffset}",
            )
            assertEquals(
                0L,
                so.dataOffset % 16384L,
                ".so lib must be 16KB aligned, was ${so.dataOffset}",
            )

            // Verify 0xD935 Android alignment extra block format ([u16 0xD935][u16 dataSize>=2][u16
            // alignment][zeros])
            // across all possible remainders by testing varying manifest content lengths (0..15
            // bytes).
            for (extraLen in 0..15) {
                val probeBase = File(dir, "base-$extraLen.apk")
                ZipOutputStream(FileOutputStream(probeBase)).use { zos ->
                    zos.putNextEntry(ZipEntry("AndroidManifest.xml").apply { time = 0L })
                    zos.write(ByteArray(10 + extraLen) { (0x30 + it).toByte() })
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("resources.arsc").apply { time = 0L })
                    zos.write(ByteArray(32) { 0x42 })
                    zos.closeEntry()
                }
                val probeApk =
                    ApkPackager.packageApk(
                        baseApk = probeBase,
                        dexFiles = emptyList(),
                        jniDirs = listOf(jniDir),
                        outputUnsignedApk = File(dir, "probe-$extraLen.apk"),
                    )
                val probeEntries = readLocalEntryHeaders(probeApk)
                val pArsc = probeEntries["resources.arsc"] ?: error("Missing resources.arsc")
                val pSo =
                    probeEntries["lib/arm64-v8a/libcrowui.so"] ?: error("Missing libcrowui.so")
                assertEquals(0L, pArsc.dataOffset % 4L, "len=$extraLen arsc not 4-byte aligned")
                assertEquals(0L, pSo.dataOffset % 16384L, "len=$extraLen .so not 16KB aligned")
                assertValidAlignmentExtra(pArsc.extra, 4)
                assertValidAlignmentExtra(pSo.extra, 16384)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestMergerUsesManifestPackageNameWhenXmlPackageAbsent() {
        val userXml =
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:name=".CoffeeApp">
                    <activity android:name=".MainActivity" android:exported="true" />
                </application>
            </manifest>
            """
                .trimIndent()
        val merged =
            ManifestMerger.mergeWithPackage(
                applicationId = "com.example.coffee.debug",
                packageName = "com.example.coffee",
                minSdk = 26,
                targetSdk = 36,
                versionCode = 1,
                versionName = "1.0.0",
                userManifestXml = userXml,
            )
        assertTrue("""package="com.example.coffee.debug"""" in merged, merged)
        assertTrue("""android:name="com.example.coffee.CoffeeApp"""" in merged, merged)
        assertTrue("""android:name="com.example.coffee.MainActivity"""" in merged, merged)
    }

    @Test
    fun adbRunnerParsesDevicesCorrectlyAndValidatesLaunchComponents() {
        val sampleOutput =
            """
            * daemon not running; starting now at tcp:5037
            * daemon started successfully
            List of devices attached
            emulator-5554	device
            80005de64a22           device usb:1-1 product:demo
            emulator-5556	offline
            emulator-5558	unauthorized

            """
                .trimIndent()
        assertEquals(listOf("emulator-5554", "80005de64a22"), parseAdbDevicesOutput(sampleOutput))
        assertEquals(emptyList(), parseAdbDevicesOutput("List of devices attached\n\n"))

        val fakeAdb = File("/nonexistent/adb")
        val runner = AdbRunner(fakeAdb)
        assertFailsWith<IllegalArgumentException> {
            runner.launchActivity("com.example.app; rm -rf /", ".MainActivity")
        }
        assertFailsWith<IllegalArgumentException> {
            runner.launchActivity("com.example.app", ".MainActivity && reboot")
        }
        assertFailsWith<IllegalArgumentException> {
            runner.launchActivity("com.example.app", "\$(id)")
        }
        validateAdbApplicationId("com.example.hellocrow")
        validateAdbActivityClass(".MainActivity")
        validateAdbActivityClass("com.example.hellocrow.MainActivity")
    }

    // The dev agent listens on the app's abstract socket (only adb and the app may connect), never
    // on
    // a device TCP port any app could reach.
    @Test
    fun devAgentForwardTargetsTheAppsAbstractSocket() {
        assertEquals(
            listOf("forward", "tcp:19876", "localabstract:crow-dev:com.example.hellocrow"),
            devAgentForwardArgs(19876, "com.example.hellocrow"),
        )
        val runner = AdbRunner(File("/nonexistent/adb"))
        assertFailsWith<IllegalArgumentException> { runner.forwardToDevAgent(19876, "x;rm -rf /") }
    }

    private data class LocalHeaderInfo(
        val dataOffset: Long,
        val extra: ByteArray,
    )

    private fun assertValidAlignmentExtra(extra: ByteArray, expectedAlignment: Int) {
        if (extra.isEmpty()) return
        assertTrue(extra.size >= 6, "0xD935 extra field must be >= 6 bytes, was ${extra.size}")
        val buf = ByteBuffer.wrap(extra).order(ByteOrder.LITTLE_ENDIAN)
        val tag = buf.short.toInt() and 0xFFFF
        val dataSize = buf.short.toInt() and 0xFFFF
        val align = buf.short.toInt() and 0xFFFF
        assertEquals(0xD935, tag, "Expected 0xD935 extra field tag")
        assertEquals(extra.size - 4, dataSize, "dataSize must equal extra.size - 4")
        assertTrue(dataSize >= 2, "dataSize must be >= 2, was $dataSize")
        assertEquals(
            expectedAlignment,
            align,
            "alignment field at bytes 4..5 must equal $expectedAlignment",
        )
        for (i in 6 until extra.size) {
            assertEquals(0.toByte(), extra[i], "padding byte at index $i must be zero")
        }
    }

    private fun readLocalEntryHeaders(zipFile: File): Map<String, LocalHeaderInfo> {
        val out = LinkedHashMap<String, LocalHeaderInfo>()
        RandomAccessFile(zipFile, "r").use { raf ->
            var pos = 0L
            val len = raf.length()
            val header = ByteArray(30)
            while (pos + 30 <= len) {
                raf.seek(pos)
                raf.readFully(header)
                val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val sig = buf.int
                if (sig != 0x04034B50) break
                buf.short // version
                val flags = buf.short.toInt() and 0xFFFF
                buf.short // method
                buf.short // time
                buf.short // date
                buf.int // crc
                val compSize = buf.int.toLong() and 0xFFFFFFFFL
                buf.int // uncompSize
                val nameLen = buf.short.toInt() and 0xFFFF
                val extraLen = buf.short.toInt() and 0xFFFF
                val nameBytes = ByteArray(nameLen)
                raf.readFully(nameBytes)
                val extraBytes = ByteArray(extraLen)
                if (extraLen > 0) raf.readFully(extraBytes)
                val name = nameBytes.decodeToString()
                val dataOffset = pos + 30L + nameLen + extraLen
                out[name] = LocalHeaderInfo(dataOffset = dataOffset, extra = extraBytes)
                if ((flags and 0x08) != 0) {
                    // Data descriptor present (DEFLATED entry); scan forward for next PK\x03\x04 or
                    // PK\x01\x02
                    val scan = dataOffset
                    raf.seek(scan)
                    val remaining = ByteArray((len - scan).toInt())
                    raf.readFully(remaining)
                    var nextOffset = len
                    for (i in 0 until remaining.size - 3) {
                        if (
                            remaining[i] == 0x50.toByte() &&
                                remaining[i + 1] == 0x4B.toByte() &&
                                ((remaining[i + 2] == 0x03.toByte() &&
                                    remaining[i + 3] == 0x04.toByte()) ||
                                    (remaining[i + 2] == 0x01.toByte() &&
                                        remaining[i + 3] == 0x02.toByte()))
                        ) {
                            nextOffset = scan + i
                            break
                        }
                    }
                    pos = nextOffset
                } else {
                    pos = dataOffset + compSize
                }
            }
        }
        return out
    }
}
