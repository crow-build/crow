package crow.build.android

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.X509Certificate
import java.util.jar.JarFile
import java.util.zip.ZipFile

/** One check entry reported by [ReleasePreflight.checkBundle]. */
public data class PreflightCheck(
    public val name: String,
    public val ok: Boolean,
    public val detail: String,
    public val hint: String? = null,
)

/** Aggregate offline release preflight result (`AGENTIC-CLOUD.md §5.6`). */
public data class PreflightReport(
    public val ok: Boolean,
    public val applicationId: String?,
    public val versionCode: Int?,
    public val targetSdk: Int?,
    public val checks: List<PreflightCheck>,
) {
    /** Human-readable summary of all failed checks (or `"All preflight checks passed"`). */
    public fun summary(): String {
        val failed = checks.filter { !it.ok }
        if (failed.isEmpty()) return "All ${checks.size} offline release preflight checks passed."
        return failed.joinToString("\n") { c ->
            val h = c.hint?.let { " ($it)" }.orEmpty()
            "  - ${c.name}: ${c.detail}$h"
        }
    }
}

/**
 * Offline Play-readiness preflight checks executed on a signed `.aab` before uploading to Google
 * Play (`AGENTIC-CLOUD.md §5.6`):
 * 1. `android:debuggable` is false / absent.
 * 2. Launcher `android:icon` is declared.
 * 3. `applicationId` is not `com.example.*`.
 * 4. `targetSdk >= 35` (Google Play minimum target API).
 * 5. Zero `crow-live-android` classes in `base/dex/classes*.dex`.
 * 6. JAR-signed with a non-debug upload certificate (`CN=Android Debug` rejected).
 * 7. All 64-bit native `.so` libraries have 16 KB ELF `PT_LOAD` alignment (`p_align >= 16384`).
 */
public object ReleasePreflight {
    public const val MIN_PLAY_TARGET_SDK: Int = 35
    public const val PAGE_ALIGNMENT_16K: Long = 16_384L

    /** Runs all offline preflight checks on [aabFile]. */
    public fun checkBundle(
        aabFile: File,
        cacheDir: File,
        allowExampleAppId: Boolean = false,
        manifestXmlOverride: String? = null,
    ): PreflightReport {
        require(aabFile.isFile) { "Bundle file not found: ${aabFile.absolutePath}" }
        val checks = ArrayList<PreflightCheck>()

        val manifestXml =
            manifestXmlOverride ?: AabPackager.dumpBundle(aabFile, "manifest", cacheDir)

        val appId = extractAttr(manifestXml, "package")
        val versionCode = extractAttr(manifestXml, "android:versionCode")?.toIntOrNull()
        val targetSdk = extractAttr(manifestXml, "android:targetSdkVersion")?.toIntOrNull()
        val debuggable =
            extractAttr(manifestXml, "android:debuggable").equals("true", ignoreCase = true)
        val hasIcon = !extractAttr(manifestXml, "android:icon").isNullOrBlank()

        // 1. Not debuggable
        checks +=
            PreflightCheck(
                name = "not-debuggable",
                ok = !debuggable,
                detail = if (!debuggable) "android:debuggable is false" else "android:debuggable=\"true\" in bundle manifest",
                hint = if (debuggable) "Build with 'crow build --release --bundle'." else null,
            )

        // 2. Launcher icon
        checks +=
            PreflightCheck(
                name = "launcher-icon",
                ok = hasIcon,
                detail = if (hasIcon) "android:icon declared" else "Missing android:icon in merged manifest",
                hint = if (!hasIcon) "Add an adaptive launcher icon under src/main/res/mipmap-anydpi-v26/ic_launcher.xml." else null,
            )

        // 3. Real applicationId (not com.example.*)
        val isExample = appId?.startsWith("com.example.") == true || appId == "com.example"
        val appIdOk = !appId.isNullOrBlank() && (allowExampleAppId || !isExample)
        checks +=
            PreflightCheck(
                name = "application-id",
                ok = appIdOk,
                detail =
                    when {
                        appId.isNullOrBlank() -> "Missing package/applicationId in bundle manifest"
                        isExample && !allowExampleAppId -> "applicationId '$appId' uses reserved com.example.* prefix"
                        else -> "applicationId = $appId"
                    },
                hint =
                    if (!appIdOk) {
                        "Set a unique android.applicationId in crow.jsonc (Google Play rejects com.example.*)."
                    } else {
                        null
                    },
            )

        // 4. targetSdk >= Play minimum (35)
        val targetOk = targetSdk != null && targetSdk >= MIN_PLAY_TARGET_SDK
        checks +=
            PreflightCheck(
                name = "target-sdk",
                ok = targetOk,
                detail =
                    if (targetSdk != null) "targetSdk = $targetSdk (Play minimum $MIN_PLAY_TARGET_SDK)"
                    else "Missing android:targetSdkVersion in bundle manifest",
                hint =
                    if (!targetOk) "Set android.targetSdk >= $MIN_PLAY_TARGET_SDK in crow.jsonc."
                    else null,
            )

        // 5. Zero crow-live-android classes in DEX + 7. 16 KB ELF alignment for native .so libs
        val liveClasses = ArrayList<String>()
        val unalignedSos = ArrayList<String>()
        ZipFile(aabFile).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                if (e.name.startsWith("base/dex/") && e.name.endsWith(".dex")) {
                    val dexBytes = zf.getInputStream(e).use { it.readBytes() }
                    for (desc in scanDexClassDescriptors(dexBytes)) {
                        if (desc.startsWith("Lcrow/live/android/")) {
                            liveClasses += desc
                        }
                    }
                } else if (e.name.startsWith("base/lib/") && e.name.endsWith(".so")) {
                    val soBytes = zf.getInputStream(e).use { it.readBytes() }
                    val minAlign = readElf64MinLoadAlignment(soBytes)
                    if (minAlign != null && minAlign < PAGE_ALIGNMENT_16K) {
                        unalignedSos += "${e.name} (p_align=$minAlign)"
                    }
                }
            }
        }
        checks +=
            PreflightCheck(
                name = "no-dev-agent",
                ok = liveClasses.isEmpty(),
                detail =
                    if (liveClasses.isEmpty()) "0 crow-live-android classes in DEX"
                    else "Found ${liveClasses.size} debug crow-live-android class(es): ${liveClasses.take(3).joinToString()}",
                hint =
                    if (liveClasses.isNotEmpty()) "Ensure release builds never bundle crow-live-android."
                    else null,
            )

        // 6. Signed with non-debug certificate
        val certCheck = verifyNonDebugSignature(aabFile)
        checks += certCheck

        // 7. 16 KB ELF alignment
        checks +=
            PreflightCheck(
                name = "elf-16kb-alignment",
                ok = unalignedSos.isEmpty(),
                detail =
                    if (unalignedSos.isEmpty()) "All native libraries satisfy 16 KB ELF alignment"
                    else "Unaligned 64-bit native libs: ${unalignedSos.joinToString()}",
                hint =
                    if (unalignedSos.isNotEmpty()) "Rebuild native .so dependencies with -Wl,-z,max-page-size=16384."
                    else null,
            )

        return PreflightReport(
            ok = checks.all { it.ok },
            applicationId = appId,
            versionCode = versionCode,
            targetSdk = targetSdk,
            checks = checks,
        )
    }

    private fun verifyNonDebugSignature(aabFile: File): PreflightCheck {
        return try {
            val subjects = LinkedHashSet<String>()
            JarFile(aabFile, true).use { jf ->
                val entries = jf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory || e.name.startsWith("META-INF/")) continue
                    // Must read entry stream to trigger JarFile signature verification.
                    jf.getInputStream(e).use { inp ->
                        val buf = ByteArray(8192)
                        while (inp.read(buf) >= 0) {
                            // consume
                        }
                    }
                    val certs = e.certificates ?: continue
                    for (c in certs) {
                        if (c is X509Certificate) {
                            subjects += c.subjectX500Principal.name
                        }
                    }
                    if (subjects.isNotEmpty()) break
                }
            }
            if (subjects.isEmpty()) {
                PreflightCheck(
                    name = "release-signing",
                    ok = false,
                    detail = "Bundle is unsigned",
                    hint = "Sign with an upload keystore via CROW_RELEASE_* or keystore.properties.",
                )
            } else if (subjects.any { it.contains("CN=Android Debug", ignoreCase = true) }) {
                PreflightCheck(
                    name = "release-signing",
                    ok = false,
                    detail = "Bundle is signed with a debug certificate (${subjects.first()})",
                    hint = "Generate an upload keystore with 'crow keys new' and sign release builds with it.",
                )
            } else {
                PreflightCheck(
                    name = "release-signing",
                    ok = true,
                    detail = "Signed (${subjects.first()})",
                )
            }
        } catch (t: Throwable) {
            PreflightCheck(
                name = "release-signing",
                ok = false,
                detail = "Signature verification failed: ${t.message ?: t::class.simpleName}",
                hint = "Re-build and sign the bundle with 'crow build --release --bundle'.",
            )
        }
    }

    internal fun extractAttr(xml: String, attrName: String): String? {
        val m = Regex("""\b${Regex.escape(attrName)}="([^"]*)"""").find(xml) ?: return null
        return m.groupValues[1]
    }

    /** Parses DEX `class_defs` descriptors (`Lpkg/Class;`) directly without external tools. */
    internal fun scanDexClassDescriptors(dexBytes: ByteArray): List<String> {
        if (dexBytes.size < 112) return emptyList()
        if (
            dexBytes[0] != 'd'.code.toByte() ||
                dexBytes[1] != 'e'.code.toByte() ||
                dexBytes[2] != 'x'.code.toByte() ||
                dexBytes[3] != '\n'.code.toByte()
        ) {
            return emptyList()
        }
        val buf = ByteBuffer.wrap(dexBytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringIdsSize = buf.getInt(56)
        val stringIdsOff = buf.getInt(60)
        val typeIdsSize = buf.getInt(64)
        val typeIdsOff = buf.getInt(68)
        val classDefsSize = buf.getInt(96)
        val classDefsOff = buf.getInt(100)
        if (classDefsSize <= 0 || classDefsOff <= 0 || typeIdsOff <= 0 || stringIdsOff <= 0) {
            return emptyList()
        }
        val out = ArrayList<String>(classDefsSize)
        for (i in 0 until classDefsSize) {
            val pos = classDefsOff + i * 32
            if (pos + 4 > dexBytes.size) break
            val classIdx = buf.getInt(pos)
            if (classIdx !in 0 until typeIdsSize) continue
            val typeOff = typeIdsOff + classIdx * 4
            if (typeOff + 4 > dexBytes.size) continue
            val descIdx = buf.getInt(typeOff)
            if (descIdx !in 0 until stringIdsSize) continue
            val strIdOff = stringIdsOff + descIdx * 4
            if (strIdOff + 4 > dexBytes.size) continue
            val dataOff = buf.getInt(strIdOff)
            if (dataOff !in 0 until dexBytes.size) continue
            var p = dataOff
            var shift = 0
            while (p < dexBytes.size && shift < 35) {
                val b = dexBytes[p++].toInt() and 0xFF
                if ((b and 0x80) == 0) break
                shift += 7
            }
            val start = p
            while (p < dexBytes.size && dexBytes[p].toInt() != 0) p++
            out += dexBytes.copyOfRange(start, p).decodeToString()
        }
        return out
    }

    /**
     * Reads the smallest `PT_LOAD` segment `p_align` from a 64-bit ELF shared library, or `null`
     * for non-64-bit / non-ELF binaries (32-bit ABIs don't require 16 KB alignment).
     */
    internal fun readElf64MinLoadAlignment(bytes: ByteArray): Long? {
        if (bytes.size < 64) return null
        // ELF magic: 0x7F 'E' 'L' 'F', EI_CLASS == 2 (ELF64)
        if (
            bytes[0] != 0x7F.toByte() ||
                bytes[1] != 'E'.code.toByte() ||
                bytes[2] != 'L'.code.toByte() ||
                bytes[3] != 'F'.code.toByte() ||
                bytes[4] != 2.toByte()
        ) {
            return null
        }
        val order = if (bytes[5] == 2.toByte()) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val buf = ByteBuffer.wrap(bytes).order(order)
        val ePhoff = buf.getLong(32).toInt()
        val ePhentsize = buf.getShort(54).toInt() and 0xFFFF
        val ePhnum = buf.getShort(56).toInt() and 0xFFFF
        if (ePhoff <= 0 || ePhentsize < 56 || ePhnum <= 0) return null
        var minAlign: Long? = null
        for (i in 0 until ePhnum) {
            val off = ePhoff + i * ePhentsize
            if (off + 56 > bytes.size) break
            val pType = buf.getInt(off)
            if (pType == 1) { // PT_LOAD
                val pAlign = buf.getLong(off + 48)
                minAlign = if (minAlign == null) pAlign else minOf(minAlign, pAlign)
            }
        }
        return minAlign
    }
}
