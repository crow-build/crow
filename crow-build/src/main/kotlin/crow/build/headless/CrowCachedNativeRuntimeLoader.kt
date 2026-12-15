package crow.build.headless

import java.io.File
import java.io.IOException
import java.net.JarURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import javax.annotation.Priority
import org.robolectric.pluginapi.NativeRuntimeLoader
import org.robolectric.util.TempDirectory

/**
 * Caching [NativeRuntimeLoader] plugin for Robolectric SDK 35 headless workers.
 *
 * Robolectric 4.18.1 caches extracted fonts, ICU, and hyphenation assets in `java.io.tmpdir`, but
 * `DefaultNativeRuntimeLoader.loadLibrary` still decompresses the 10–16 MB native shared library
 * (`librobolectric-nativeruntime.{dylib,so}`) into a fresh [TempDirectory] on every worker start.
 * On macOS that also forces Gatekeeper/AMFI (`syspolicyd`) to re-scan the new inode on every
 * `dlopen()` (~400–2,000 ms), and on 1 vCPU Linux it repeats a 16 MB unzip/write + cold page fault.
 *
 * When [PROP_NATIVE_LIB_CACHE_DIR] is set, this loader caches the extracted native library
 * atomically keyed by the source archive identity (path, size, mtime) and loads it directly via
 * `System.load`, falling back cleanly to `DefaultNativeRuntimeLoader` on any mismatch or failure.
 */
@Priority(100)
internal class CrowCachedNativeRuntimeLoader : NativeRuntimeLoader {
    override fun ensureLoaded() {
        val loader = this.javaClass.classLoader
        val defaultCls =
            Class.forName("org.robolectric.nativeruntime.DefaultNativeRuntimeLoader", true, loader)
        val cacheDirRaw = System.getProperty(PROP_NATIVE_LIB_CACHE_DIR)?.trim().orEmpty()
        if (cacheDirRaw.isEmpty()) {
            invokeDefaultEnsureLoaded(defaultCls)
            return
        }

        val loadedField = defaultCls.getDeclaredField("loaded").apply { isAccessible = true }
        val loadedFlag = loadedField.get(null) as AtomicBoolean
        if (loadedFlag.get()) return

        synchronized(CrowCachedNativeRuntimeLoader::class.java) {
            if (loadedFlag.get()) return
            try {
                loadWithCachedLibrary(defaultCls, loader, File(cacheDirRaw), loadedFlag)
            } catch (_: Throwable) {
                // Fall back to Robolectric's stock loader if anything in the cached path fails.
                loadedFlag.set(false)
                invokeDefaultEnsureLoaded(defaultCls)
            }
        }
    }

    private fun invokeDefaultEnsureLoaded(defaultCls: Class<*>) {
        val fallback = defaultCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        defaultCls.getMethod("ensureLoaded").invoke(fallback)
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadWithCachedLibrary(
        defaultCls: Class<*>,
        loader: ClassLoader,
        cacheDir: File,
        loadedFlag: AtomicBoolean,
    ) {
        val isSupportedMethod = defaultCls.getDeclaredMethod("isSupported").apply { isAccessible = true }
        if (isSupportedMethod.invoke(null) != true) {
            invokeDefaultEnsureLoaded(defaultCls)
            return
        }

        val nativeLibPathMethod = defaultCls.getDeclaredMethod("nativeLibraryPath").apply { isAccessible = true }
        val libraryNameMethod = defaultCls.getDeclaredMethod("libraryName").apply { isAccessible = true }
        val nativeLibResourcePath = nativeLibPathMethod.invoke(null) as String
        val libraryName = libraryNameMethod.invoke(null) as String
        val resourceUrl =
            loader.getResource(nativeLibResourcePath)
                ?: throw IOException("Native runtime resource not found: $nativeLibResourcePath")

        val cachedLibFile = resolveOrExtractCachedLibrary(cacheDir, resourceUrl, libraryName)

        val delegate = defaultCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val extractDir = TempDirectory("nativeruntime")
        defaultCls.getDeclaredField("extractDirectory").apply { isAccessible = true }.set(delegate, extractDir)
        defaultCls
            .getDeclaredField("hyphenDataDirectory")
            .apply { isAccessible = true }
            .set(delegate, extractDir.basePath)

        val sdkInt =
            Class.forName("android.os.Build\$VERSION", true, loader)
                .getField("SDK_INT")
                .getInt(null)
        if (sdkInt >= 26) {
            defaultCls.getDeclaredMethod("maybeCopyFonts").apply { isAccessible = true }.invoke(delegate)
            defaultCls.getDeclaredMethod("maybeCopyHyphenData").apply { isAccessible = true }.invoke(delegate)
        }
        defaultCls.getDeclaredMethod("maybeCopyIcuData").apply { isAccessible = true }.invoke(delegate)
        defaultCls
            .getDeclaredMethod("maybeCopyExtraResources", TempDirectory::class.java)
            .apply { isAccessible = true }
            .invoke(delegate, extractDir)

        val isAndroidV =
            defaultCls.getDeclaredMethod("isAndroidVOrGreater").apply { isAccessible = true }.invoke(null) == true
        val savedProps: Map<String, String?> =
            if (isAndroidV) {
                val saveMethod = defaultCls.getDeclaredMethod("saveSystemProperties").apply { isAccessible = true }
                val saved = saveMethod.invoke(delegate) as Map<String, String?>
                val coreClasses =
                    defaultCls.getDeclaredMethod("getCoreClassNatives").apply { isAccessible = true }.invoke(delegate)
                        as List<String>
                val gfxClasses =
                    defaultCls.getDeclaredMethod("getGraphicsNatives").apply { isAccessible = true }.invoke(delegate)
                        as List<String>
                System.setProperty("use_base_native_hostruntime", "true")
                System.setProperty("core_native_classes", coreClasses.joinToString(","))
                System.setProperty("graphics_native_classes", gfxClasses.joinToString(","))
                System.setProperty("method_binding_format", "\$\$robo\$\$\${method}\$nativeBinding")
                saved
            } else {
                emptyMap()
            }

        try {
            loadNativeLibraryWithRetry(cachedLibFile, cacheDir, resourceUrl, libraryName)
        } finally {
            if (isAndroidV) {
                defaultCls
                    .getDeclaredMethod("restoreSystemProperties", Map::class.java)
                    .apply { isAccessible = true }
                    .invoke(delegate, savedProps)
            }
        }

        val hyphenBase =
            defaultCls.getDeclaredField("hyphenDataDirectory").apply { isAccessible = true }.get(delegate) as Path
        val hyphenDir = hyphenBase.resolve("hyphen-data").toFile().absolutePath
        if (isAndroidV) {
            defaultCls
                .getDeclaredMethod("invokeDeferredStaticInitializers")
                .apply { isAccessible = true }
                .invoke(delegate)
            defaultCls
                .getDeclaredMethod("setNativeSystemProperty", String::class.java, String::class.java)
                .apply { isAccessible = true }
                .invoke(null, "ro.hyphen.data.dir", hyphenDir)
            Class.forName("android.graphics.Typeface", true, loader)
                .getMethod("loadPreinstalledSystemFontMap")
                .invoke(null)
        } else {
            System.setProperty("hyphen.data.dir", hyphenDir)
        }
        if (sdkInt >= 28) {
            Class.forName("android.text.Hyphenator", true, loader).getMethod("init").invoke(null)
        }
        loadedFlag.set(true)
    }

    private fun loadNativeLibraryWithRetry(
        cachedLibFile: File,
        cacheDir: File,
        resourceUrl: URL,
        libraryName: String,
    ) {
        try {
            System.load(cachedLibFile.absolutePath)
        } catch (err: UnsatisfiedLinkError) {
            // If a cached binary was corrupted or truncated, wipe and re-extract once.
            val dir = cachedLibFile.parentFile
            runCatching { File(dir, COMPLETE_MARKER).delete() }
            runCatching { cachedLibFile.delete() }
            val fresh = resolveOrExtractCachedLibrary(cacheDir, resourceUrl, libraryName)
            System.load(fresh.absolutePath)
        }
    }

    internal companion object {
        internal const val PROP_NATIVE_LIB_CACHE_DIR: String = "crow.headless.nativeLibCacheDir"
        private const val COMPLETE_MARKER: String = ".complete"

        internal fun resolveOrExtractCachedLibrary(
            cacheDir: File,
            resourceUrl: URL,
            libraryName: String,
        ): File {
            val key = computeArchiveKey(resourceUrl, libraryName)
            val entryDir = File(cacheDir, key).apply { mkdirs() }
            val targetFile = File(entryDir, libraryName)
            val markerFile = File(entryDir, COMPLETE_MARKER)
            if (markerFile.isFile && targetFile.isFile && targetFile.length() > 0L) {
                return targetFile
            }
            val tmp = File(entryDir, "$libraryName.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}")
            try {
                resourceUrl.openStream().use { input ->
                    tmp.outputStream().buffered(64 * 1024).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                moveAtomically(tmp, targetFile)
                markerFile.writeText("${targetFile.length()}\n")
                return targetFile
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }

        private fun computeArchiveKey(url: URL, libraryName: String): String {
            val identity =
                try {
                    val conn = url.openConnection()
                    if (conn is JarURLConnection) {
                        val jarFile = File(conn.jarFileURL.toURI())
                        "${jarFile.canonicalPath}:${jarFile.length()}:${jarFile.lastModified()}:$libraryName"
                    } else {
                        "${url.toExternalForm()}:$libraryName"
                    }
                } catch (_: Throwable) {
                    "${url.toExternalForm()}:$libraryName"
                }
            val digest = MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray())
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }

        private fun moveAtomically(src: File, dst: File) {
            try {
                Files.move(
                    src.toPath(),
                    dst.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
