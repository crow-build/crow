package crow.build.android

import java.io.ByteArrayInputStream
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node

/** Library `AndroidManifest.xml` input from an unpacked AAR or sibling module. */
public data class LibraryManifestInput(
    public val sourceLabel: String,
    public val xml: String,
)

/** Thrown when manifest merging encounters a conflict or unsupported `tools:*` merge directive. */
public class ManifestMergeException(message: String) : IllegalArgumentException(message)

/**
 * Deterministic, fail-fast Android manifest merger (`BUILD.md`).
 *
 * Merges:
 * - Generated `CrowAppGenerator` manifest overlay
 * - Optional user `src/main/AndroidManifest.xml`
 * - Unpacked AAR `AndroidManifest.xml` files
 *
 * Handles `<uses-sdk>`, `<uses-permission>` (and `-sdk-23`), `<permission>` (and `-group`, `-tree`,
 * which libraries declare for their own use, such as androidx.core's
 * `${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`), `<queries>`, `<application>`
 * attributes + `<activity>` / `<service>` / `<receiver>` / `<provider>` / `<meta-data>` children
 * and `${applicationId}` placeholder substitution. **Fails fast** with [ManifestMergeException] if
 * any input manifest contains unsupported `tools:*` merge directives (`tools:replace`,
 * `tools:node`, `tools:remove`, etc.) — never silently drops them.
 */
public object ManifestMerger {
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private const val TOOLS_NS = "http://schemas.android.com/tools"
    private const val XMLNS_NS = "http://www.w3.org/2000/xmlns/"

    private val PERMISSION_TAGS =
        listOf(
            "permission",
            "permission-group",
            "permission-tree",
            "uses-permission",
            "uses-permission-sdk-23",
        )

    private val MERGEABLE_APP_CHILDREN =
        setOf(
            "activity",
            "activity-alias",
            "service",
            "receiver",
            "provider",
            "meta-data",
            "uses-library",
            "uses-native-library",
            "property",
            "profileable",
        )

    private val COMPONENT_TAGS =
        setOf("activity", "activity-alias", "service", "receiver", "provider")

    /** Produces the final merged `AndroidManifest.xml` ready for `aapt2 link`. */
    public fun merge(
        applicationId: String,
        minSdk: Int,
        targetSdk: Int,
        versionCode: Int,
        versionName: String,
        generatedManifestXml: String? = null,
        userManifestXml: String? = null,
        libraryManifests: List<LibraryManifestInput> = emptyList(),
        debuggable: Boolean = false,
    ): String =
        mergeWithPackage(
            applicationId = applicationId,
            packageName = applicationId,
            minSdk = minSdk,
            targetSdk = targetSdk,
            versionCode = versionCode,
            versionName = versionName,
            generatedManifestXml = generatedManifestXml,
            userManifestXml = userManifestXml,
            libraryManifests = libraryManifests,
            debuggable = debuggable,
        )

    /**
     * [debuggable] marks the app `android:debuggable` (debug builds, as AGP does: `run-as`, the
     * debugger and the dev agent's tooling need it). With `minSdk >= 23` native libraries are
     * stored uncompressed and page-aligned ([ApkPackager]), so `android:extractNativeLibs` is
     * `false` unless a manifest says otherwise.
     */
    internal fun mergeWithPackage(
        applicationId: String,
        packageName: String,
        minSdk: Int,
        targetSdk: Int,
        versionCode: Int,
        versionName: String,
        generatedManifestXml: String? = null,
        userManifestXml: String? = null,
        libraryManifests: List<LibraryManifestInput> = emptyList(),
        debuggable: Boolean = false,
    ): String {
        val fallbackPackage = packageName.ifBlank { applicationId }
        val dbf =
            DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching {
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }
            }
        val builder = dbf.newDocumentBuilder()

        fun parseXml(label: String, xml: String): Document {
            val doc =
                try {
                    builder.parse(ByteArrayInputStream(xml.encodeToByteArray()))
                } catch (t: Throwable) {
                    throw ManifestMergeException("Failed to parse $label: ${t.message}")
                }
            rejectToolsDirectives(label, doc.documentElement)
            return doc
        }

        val generatedDoc =
            generatedManifestXml
                ?.takeIf { it.isNotBlank() }
                ?.let { parseXml("generated Crow manifest", it) }
        val userDoc =
            userManifestXml
                ?.takeIf { it.isNotBlank() }
                ?.let { parseXml("user AndroidManifest.xml", it) }
        val libDocs = libraryManifests.map { it.sourceLabel to parseXml(it.sourceLabel, it.xml) }

        val outDoc = builder.newDocument()
        val manifestEl = outDoc.createElement("manifest")
        manifestEl.setAttributeNS(XMLNS_NS, "xmlns:android", ANDROID_NS)
        manifestEl.setAttribute("package", applicationId)
        manifestEl.setAttributeNS(ANDROID_NS, "android:versionCode", versionCode.toString())
        manifestEl.setAttributeNS(ANDROID_NS, "android:versionName", versionName)
        outDoc.appendChild(manifestEl)

        // <uses-sdk>
        val usesSdk = outDoc.createElement("uses-sdk")
        usesSdk.setAttributeNS(ANDROID_NS, "android:minSdkVersion", minSdk.toString())
        usesSdk.setAttributeNS(ANDROID_NS, "android:targetSdkVersion", targetSdk.toString())
        manifestEl.appendChild(usesSdk)

        // Collect all inputs in priority order: user > generated > libraries.
        val allDocs = buildList {
            if (userDoc != null) add("user" to userDoc)
            if (generatedDoc != null) add("generated" to generatedDoc)
            addAll(libDocs)
        }

        // Deduplicated permission declarations and requests, by tag and name.
        for (tag in PERMISSION_TAGS) {
            val seen = LinkedHashSet<String>()
            for ((_, doc) in allDocs) {
                for (permEl in directChildren(doc.documentElement, tag)) {
                    val name =
                        substitutePlaceholders(
                            getAndroidAttr(permEl, "name").orEmpty(),
                            applicationId,
                        )
                    if (name.isNotEmpty() && seen.add(name)) {
                        manifestEl.appendChild(importAndSubstitute(outDoc, permEl, applicationId))
                    }
                }
            }
        }

        // Deduplicated <uses-feature>
        val seenFeatures = LinkedHashSet<String>()
        for ((_, doc) in allDocs) {
            for (featEl in directChildren(doc.documentElement, "uses-feature")) {
                val key =
                    (getAndroidAttr(featEl, "name") ?: getAndroidAttr(featEl, "glEsVersion") ?: "")
                        .trim()
                if (key.isEmpty() || seenFeatures.add(key)) {
                    manifestEl.appendChild(importAndSubstitute(outDoc, featEl, applicationId))
                }
            }
        }

        // Merged <queries> (deduplicated deterministically by normalized element signature)
        val queryChildren = ArrayList<Node>()
        val seenQueries = HashSet<String>()
        for ((_, doc) in allDocs) {
            for (queriesEl in directChildren(doc.documentElement, "queries")) {
                val children = queriesEl.childNodes
                for (i in 0 until children.length) {
                    val c = children.item(i)
                    if (c is Element) {
                        val imported = importAndSubstitute(outDoc, c, applicationId) as Element
                        if (seenQueries.add(canonicalElementSignature(imported))) {
                            queryChildren += imported
                        }
                    }
                }
            }
        }
        if (queryChildren.isNotEmpty()) {
            val queriesOut = outDoc.createElement("queries")
            for (qc in queryChildren) queriesOut.appendChild(qc)
            manifestEl.appendChild(queriesOut)
        }

        // Merge <application> attributes (user overrides generated, generated overrides library
        // defaults).
        val appEl = outDoc.createElement("application")
        manifestEl.appendChild(appEl)
        val mergedAppAttrs =
            LinkedHashMap<String, Pair<String?, String>>() // attrKey -> (nsUri, value)
        // Apply lowest priority first so higher priority overwrites cleanly.
        val priorityAsc = buildList {
            addAll(libDocs.reversed())
            if (generatedDoc != null) add("generated" to generatedDoc)
            if (userDoc != null) add("user" to userDoc)
        }
        for ((_, doc) in priorityAsc) {
            val srcApp =
                directChildren(doc.documentElement, "application").firstOrNull() ?: continue
            val docPkg =
                doc.documentElement.getAttribute("package").orEmpty().ifEmpty { fallbackPackage }
            val attrs = srcApp.attributes
            for (i in 0 until attrs.length) {
                val attr = attrs.item(i)
                if (attr.namespaceURI == XMLNS_NS || attr.nodeName.startsWith("xmlns")) continue
                val key =
                    if (attr.namespaceURI == ANDROID_NS) "android:${attr.localName}"
                    else attr.nodeName
                var value = substitutePlaceholders(attr.nodeValue, applicationId)
                if (key == "android:name") {
                    value = qualifyComponentName(value, docPkg)
                }
                mergedAppAttrs[key] = attr.namespaceURI to value
            }
        }
        if (debuggable) mergedAppAttrs["android:debuggable"] = ANDROID_NS to "true"
        if (minSdk >= 23)
            mergedAppAttrs.putIfAbsent("android:extractNativeLibs", ANDROID_NS to "false")
        for ((key, nsAndVal) in mergedAppAttrs) {
            val (ns, value) = nsAndVal
            if (ns != null) {
                appEl.setAttributeNS(ns, key, value)
            } else {
                appEl.setAttribute(key, value)
            }
        }

        // Merge <application> children (<activity>, <service>, <receiver>, <provider>, <meta-data>,
        // ...)
        // deduplicating by (tagName, effective name) with user > generated > libraries.
        val seenComponents = HashSet<String>()
        for ((_, doc) in allDocs) {
            val srcApp =
                directChildren(doc.documentElement, "application").firstOrNull() ?: continue
            val docPkg =
                doc.documentElement.getAttribute("package").orEmpty().ifEmpty { fallbackPackage }
            val children = srcApp.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i) as? Element ?: continue
                val tag = child.localName ?: child.tagName
                if (tag !in MERGEABLE_APP_CHILDREN) continue
                val rawName =
                    getAndroidAttr(child, "name")?.let { substitutePlaceholders(it, applicationId) }
                val isComponent = tag in COMPONENT_TAGS
                val effectiveName =
                    if (isComponent) rawName?.let { qualifyComponentName(it, docPkg) } else rawName
                val dedupeKey =
                    when {
                        effectiveName != null -> "$tag:$effectiveName"
                        tag == "profileable" -> "profileable"
                        else -> null
                    }
                if (dedupeKey != null && !seenComponents.add(dedupeKey)) continue

                val imported = importAndSubstitute(outDoc, child, applicationId) as Element
                if (isComponent && effectiveName != null) {
                    imported.setAttributeNS(ANDROID_NS, "android:name", effectiveName)
                }
                if (tag == "activity-alias") {
                    getAndroidAttr(imported, "targetActivity")?.let { target ->
                        imported.setAttributeNS(
                            ANDROID_NS,
                            "android:targetActivity",
                            qualifyComponentName(target, docPkg),
                        )
                    }
                }
                if (tag == "activity") {
                    getAndroidAttr(imported, "parentActivityName")?.let { parentAct ->
                        imported.setAttributeNS(
                            ANDROID_NS,
                            "android:parentActivityName",
                            qualifyComponentName(parentAct, docPkg),
                        )
                    }
                }
                appEl.appendChild(imported)
            }
        }

        return serializeXml(outDoc)
    }

    private fun rejectToolsDirectives(sourceLabel: String, el: Element) {
        val attrs = el.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            if (attr.namespaceURI == XMLNS_NS) continue
            val isTools = attr.namespaceURI == TOOLS_NS || attr.nodeName.startsWith("tools:")
            if (isTools) {
                throw ManifestMergeException(
                    "Unsupported Android manifest merger directive '${attr.nodeName}=\"${attr.nodeValue}\"' " +
                        "on <${el.tagName}> in $sourceLabel. Crow Build Phase B1 fails fast on tools:* merge directives " +
                        "instead of silently dropping them; resolve the conflict explicitly or build with Gradle."
                )
            }
        }
        val children = el.childNodes
        for (i in 0 until children.length) {
            val c = children.item(i)
            if (c is Element) rejectToolsDirectives(sourceLabel, c)
        }
    }

    private fun importAndSubstitute(
        outDoc: Document,
        src: Element,
        applicationId: String,
    ): Node {
        val imported = outDoc.importNode(src, true) as Element
        substituteTree(imported, applicationId)
        return imported
    }

    private fun substituteTree(el: Element, applicationId: String) {
        val attrs = el.attributes
        val toRemove = ArrayList<String>()
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            if (attr.namespaceURI == XMLNS_NS || attr.nodeName.startsWith("xmlns")) {
                toRemove += attr.nodeName
                continue
            }
            val orig = attr.nodeValue
            val replaced = substitutePlaceholders(orig, applicationId)
            if (replaced != orig) {
                attr.nodeValue = replaced
            }
        }
        for (rem in toRemove) el.removeAttribute(rem)
        val children = el.childNodes
        for (i in 0 until children.length) {
            val c = children.item(i)
            if (c is Element) substituteTree(c, applicationId)
        }
    }

    private fun substitutePlaceholders(value: String, applicationId: String): String =
        value.replace("\${applicationId}", applicationId)

    private fun qualifyComponentName(name: String, pkg: String): String =
        when {
            name.startsWith(".") -> "$pkg$name"
            '.' !in name -> "$pkg.$name"
            else -> name
        }

    private fun directChildren(parent: Element, tagName: String): List<Element> {
        val out = ArrayList<Element>()
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n is Element && (n.localName == tagName || n.tagName == tagName)) out += n
        }
        return out
    }

    private fun getAndroidAttr(el: Element, localName: String): String? {
        val nsVal = el.getAttributeNS(ANDROID_NS, localName)
        if (!nsVal.isNullOrEmpty()) return nsVal
        val prefVal = el.getAttribute("android:$localName")
        return prefVal.takeIf { it.isNotEmpty() }
    }

    private fun canonicalElementSignature(el: Element): String = buildString {
        append('<').append(el.localName ?: el.tagName)
        val attrs = ArrayList<Pair<String, String>>()
        val map = el.attributes
        for (i in 0 until map.length) {
            val a = map.item(i)
            val k = if (a.namespaceURI == ANDROID_NS) "android:${a.localName}" else a.nodeName
            attrs += k to a.nodeValue
        }
        attrs.sortBy { it.first }
        for ((k, v) in attrs) {
            append(' ').append(k).append('=').append(v)
        }
        append('>')
        val childSigs = ArrayList<String>()
        val children = el.childNodes
        for (i in 0 until children.length) {
            val c = children.item(i)
            if (c is Element) childSigs += canonicalElementSignature(c)
        }
        childSigs.sort()
        for (cs in childSigs) append(cs)
        append("</>")
    }

    private fun serializeXml(doc: Document): String {
        val tf = TransformerFactory.newInstance()
        val transformer =
            tf.newTransformer().apply {
                setOutputProperty(OutputKeys.INDENT, "yes")
                setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4")
            }
        val writer = StringWriter()
        transformer.transform(DOMSource(doc), StreamResult(writer))
        return writer.toString()
    }
}
