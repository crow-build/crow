package crow.codegen.app

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource

private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

/**
 * Fails when a hand-written `src/main/AndroidManifest.xml` sets an `android:theme` that differs
 * from [configuredTheme]: `android.theme` in `crow.jsonc`, or `crowApp { theme }` in a Gradle project
 * without one (`Crow.Theme` unless set).
 *
 * The manifest's value wins at merge time, so without this check `android.background`,
 * `android.backgroundDark` and `android.splash` silently do nothing. Only `<application>` and the
 * launcher activity are checked: those decide the splash and the window behind the first frame,
 * while a theme on another activity is a deliberate per-screen choice. Both build paths call this
 * so they reject the same manifests.
 *
 * Unparseable XML is left to the manifest merger, which reports it with a better message.
 *
 * @param usesCrowJsonc Whether the project has a `crow.jsonc`: the error names the file its theme is
 *   really set in.
 * @throws CrowAppException naming the element, both themes, and the one-line fix.
 */
public fun checkSourceManifestTheme(
    sourceManifestXml: String?,
    configuredTheme: String,
    usesCrowJsonc: Boolean = true,
) {
    val app = parseApplicationElement(sourceManifestXml) ?: return
    val launcher = childElements(app, "activity").firstOrNull(::isLauncher)
    val errors = buildList {
        androidAttr(app, "theme")?.let { theme ->
            if (theme != configuredTheme)
                add(sourceThemeError("<application>", theme, configuredTheme, usesCrowJsonc))
        }
        launcher?.let { activity ->
            val theme = androidAttr(activity, "theme") ?: return@let
            if (theme != configuredTheme) {
                val name = androidAttr(activity, "name").orEmpty()
                add(
                    sourceThemeError(
                        "<activity android:name=\"$name\">",
                        theme,
                        configuredTheme,
                        usesCrowJsonc,
                    )
                )
            }
        }
    }
    if (errors.isNotEmpty()) throw CrowAppException(errors)
}

private fun sourceThemeError(
    element: String,
    manifestTheme: String,
    configuredTheme: String,
    usesCrowJsonc: Boolean,
): String {
    val found = "src/main/AndroidManifest.xml sets android:theme=\"$manifestTheme\" on $element"
    if (configuredTheme != CrowThemeResources.THEME) {
        val setting = if (usesCrowJsonc) "crow.jsonc android.theme" else "crowApp { theme }"
        val home = if (usesCrowJsonc) "android.theme in crow.jsonc" else "crowApp { theme }"
        return "$found, but $setting is \"$configuredTheme\". Set the theme in one place: remove " +
            "android:theme from the manifest and keep $home."
    }
    return if (usesCrowJsonc) {
        "$found, which replaces Crow.Theme, so android.background, android.backgroundDark and " +
            "android.splash in crow.jsonc do nothing. Remove android:theme from the manifest to use " +
            "Crow.Theme, or keep your theme by moving it to crow.jsonc: " +
            "\"android\": { \"theme\": \"$manifestTheme\" }."
    } else {
        "$found, which replaces Crow.Theme, so the background and splash set in crowApp { } do " +
            "nothing. Remove android:theme from the manifest to use Crow.Theme, or keep your theme " +
            "by moving it to the build script: crowApp { theme.set(\"$manifestTheme\") }."
    }
}

private fun parseApplicationElement(xml: String?): Element? {
    if (xml.isNullOrBlank()) return null
    val doc =
        try {
            val factory =
                DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                    // A manifest never needs a DTD; refusing one rules out XXE and network lookups.
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                }
            factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        } catch (_: Exception) {
            return null
        }
    return childElements(doc.documentElement ?: return null, "application").firstOrNull()
}

private fun isLauncher(activity: Element): Boolean =
    childElements(activity, "intent-filter").any { filter ->
        childElements(filter, "action").any {
            androidAttr(it, "name") == "android.intent.action.MAIN"
        } &&
            childElements(filter, "category").any {
                androidAttr(it, "name") == "android.intent.category.LAUNCHER"
            }
    }

private fun androidAttr(el: Element, name: String): String? =
    el.getAttributeNS(ANDROID_NS, name).trim().takeIf { it.isNotEmpty() }

private fun childElements(parent: Element, tag: String): List<Element> {
    val nodes = parent.childNodes
    return (0 until nodes.length).mapNotNull { i ->
        (nodes.item(i) as? Element)?.takeIf { (it.localName ?: it.tagName) == tag }
    }
}
