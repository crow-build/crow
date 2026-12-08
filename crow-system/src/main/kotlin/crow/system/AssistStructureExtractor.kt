package crow.system

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.net.Uri
import android.text.InputType
import android.view.View

/**
 * Bounded, deterministic extractor converting Android's `AssistStructure` + `AssistContent` into a
 * [ScreenSnapshot] (`RAVEN-R8.md` §4.3).
 *
 * Security invariants enforced unconditionally before any text leaves `crow-system`:
 * - **Null structure / `FLAG_SECURE`:** Android withholds `FLAG_SECURE` windows (banking apps,
 *   password managers, vaults) by delivering a `null` or empty `AssistStructure`. [extract]
 *   returns `null` immediately without inspecting [AssistContent].
 * - **Visible nodes only:** Nodes with `visibility != View.VISIBLE` and their entire subtrees are
 *   skipped.
 * - **Password & sensitive field stripping:** Any node whose `inputType` carries a password
 *   variation (`TYPE_TEXT_VARIATION_PASSWORD`, `TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`,
 *   `TYPE_TEXT_VARIATION_WEB_PASSWORD`, `TYPE_NUMBER_VARIATION_PASSWORD`), whose `extras` or
 *   WebView `htmlInfo` marks it as a password/OTP/card input, whose `hint` names a password /
 *   passcode / OTP / credit-card field, or whose `autofillHints` contain password, credit-card, or
 *   OTP tokens is dropped without reading its text or content description.
 * - **Strict bounds:** Walks breadth-first up to [ScreenSnapshot.MAX_NODES] (200) visited nodes
 *   and caps flattened UTF-8 text at [ScreenSnapshot.MAX_TEXT_BYTES] (16 KB) on clean character
 *   boundaries.
 * - **Capped app label & sanitized `webUri`:** Resolves the foreground app's label capped at
 *   [ScreenSnapshot.MAX_APP_LABEL_LENGTH] (50) characters (Decision 6), and strips query strings,
 *   fragments, and embedded credentials from `webUri`.
 */
public object AssistStructureExtractor {

    /**
     * Extracts visible non-sensitive text from [structure] and optional [content], resolving the
     * foreground app label via [context]'s `PackageManager`.
     *
     * Returns `null` when [structure] is `null`, contains no windows, or yields no non-blank
     * visible text after filtering.
     */
    public fun extract(
        structure: AssistStructure?,
        content: AssistContent? = null,
        context: Context,
        capturedAtMillis: Long = System.currentTimeMillis(),
    ): ScreenSnapshot? {
        if (structure == null) return null
        val windowCount = runCatching { structure.windowNodeCount }.getOrDefault(0)
        if (windowCount <= 0) return null

        val roots = ArrayList<AssistNodeView>(windowCount)
        var fallbackPackage: String? = null
        for (i in 0 until windowCount) {
            val window = runCatching { structure.getWindowNodeAt(i) }.getOrNull() ?: continue
            val root = runCatching { window.rootViewNode }.getOrNull() ?: continue
            if (fallbackPackage == null) {
                val idPkg = runCatching { root.idPackage }.getOrNull()?.trim()
                if (!idPkg.isNullOrEmpty() && idPkg != "android") {
                    fallbackPackage = idPkg
                }
            }
            roots += PlatformAssistNodeView(root)
        }
        if (roots.isEmpty()) return null

        val pkg =
            runCatching { structure.activityComponent?.packageName }.getOrNull()?.takeIf {
                it.isNotBlank()
            }
                ?: runCatching { content?.intent?.component?.packageName }.getOrNull()?.takeIf {
                    it.isNotBlank()
                }
                ?: runCatching { content?.intent?.`package` }.getOrNull()?.takeIf {
                    it.isNotBlank()
                }
                ?: fallbackPackage
                ?: ""

        val rawWebUri = runCatching { content?.webUri }.getOrNull()
        return extractFromTree(
            packageName = pkg,
            appLabelResolver = { resolveAppLabel(context, it) },
            webUri = sanitizeWebUri(rawWebUri),
            roots = roots,
            capturedAtMillis = capturedAtMillis,
        )
    }

    internal interface AssistNodeView {
        val visibility: Int
        val inputType: Int
        val text: CharSequence?
        val contentDescription: CharSequence?
        val hint: String?
        val autofillHints: Array<String>?
        val isPasswordExtra: Boolean
        val htmlTag: String?
        val htmlAttributes: List<Pair<String, String>>?
        val childCount: Int

        fun childAt(index: Int): AssistNodeView?
    }

    private class PlatformAssistNodeView(private val node: AssistStructure.ViewNode) :
        AssistNodeView {
        override val visibility: Int
            get() = runCatching { node.visibility }.getOrDefault(View.VISIBLE)

        override val inputType: Int
            get() = runCatching { node.inputType }.getOrDefault(0)

        override val text: CharSequence?
            get() = runCatching { node.text }.getOrNull()

        override val contentDescription: CharSequence?
            get() = runCatching { node.contentDescription }.getOrNull()

        override val hint: String?
            get() = runCatching { node.hint }.getOrNull()

        override val autofillHints: Array<String>?
            get() = runCatching { node.autofillHints }.getOrNull()

        override val isPasswordExtra: Boolean
            get() =
                runCatching {
                        val extras = node.extras ?: return@runCatching false
                        extras.getBoolean(EXTRA_IS_PASSWORD, false) ||
                            extras.getBoolean(EXTRA_A11Y_PASSWORD, false)
                    }
                    .getOrDefault(false)

        override val htmlTag: String?
            get() = runCatching { node.htmlInfo?.tag }.getOrNull()

        override val htmlAttributes: List<Pair<String, String>>?
            get() =
                runCatching {
                        node.htmlInfo?.attributes?.mapNotNull { pair ->
                            val k = pair.first ?: return@mapNotNull null
                            val v = pair.second ?: ""
                            k to v
                        }
                    }
                    .getOrNull()

        override val childCount: Int
            get() = runCatching { node.childCount }.getOrDefault(0)

        override fun childAt(index: Int): AssistNodeView? =
            runCatching { node.getChildAt(index) }.getOrNull()?.let(::PlatformAssistNodeView)
    }

    internal fun extractFromTree(
        packageName: String,
        appLabelResolver: (String) -> String,
        webUri: String?,
        roots: List<AssistNodeView>,
        capturedAtMillis: Long,
        maxNodes: Int = ScreenSnapshot.MAX_NODES,
        maxBytes: Int = ScreenSnapshot.MAX_TEXT_BYTES,
    ): ScreenSnapshot? {
        if (roots.isEmpty() || maxNodes <= 0 || maxBytes <= 0) return null

        val queue = ArrayDeque<AssistNodeView>(roots.size)
        for (root in roots) queue.addLast(root)

        val builder = StringBuilder()
        var usedBytes = 0
        var visited = 0

        while (queue.isNotEmpty() && visited < maxNodes && usedBytes < maxBytes) {
            val node = queue.removeFirst()
            visited++

            if (node.visibility != View.VISIBLE) continue

            if (isSensitiveField(node)) continue

            val piece =
                node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            if (piece != null) {
                val sepBytes = if (builder.isNotEmpty()) 1 else 0
                val remaining = maxBytes - usedBytes - sepBytes
                if (remaining <= 0) break
                val fitted = truncateUtf8(piece, remaining)
                if (fitted.isNotEmpty()) {
                    if (sepBytes > 0) {
                        builder.append('\n')
                        usedBytes += 1
                    }
                    builder.append(fitted)
                    usedBytes += fitted.toByteArray(Charsets.UTF_8).size
                }
                if (fitted.length < piece.length || usedBytes >= maxBytes) break
            }

            val children = node.childCount
            for (i in 0 until children) {
                val child = node.childAt(i) ?: continue
                queue.addLast(child)
            }
        }

        if (builder.isEmpty()) return null
        val cleanPkg = packageName.trim()
        val label = capAppLabel(appLabelResolver(cleanPkg).ifBlank { cleanPkg })
        return ScreenSnapshot(
            packageName = cleanPkg,
            appLabel = label,
            webUri = webUri,
            text = builder.toString(),
            capturedAtMillis = capturedAtMillis,
        )
    }

    internal fun isSensitiveField(node: AssistNodeView): Boolean {
        if (isPasswordInputType(node.inputType)) return true
        if (node.isPasswordExtra) return true
        if (hasSensitiveAutofillHints(node.autofillHints)) return true
        if (hasSensitiveHtmlInfo(node.htmlTag, node.htmlAttributes)) return true
        if (hasSensitiveHint(node.hint)) return true
        return false
    }

    internal fun isPasswordInputType(inputType: Int): Boolean {
        if (inputType == 0) return false
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (cls) {
            InputType.TYPE_CLASS_TEXT ->
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER ->
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    internal fun hasSensitiveAutofillHints(hints: Array<String>?): Boolean {
        if (hints.isNullOrEmpty()) return false
        return hints.any { matchesSensitive(it, SENSITIVE_AUTOFILL_TOKENS) }
    }

    internal fun hasSensitiveHtmlInfo(
        tag: String?,
        attributes: List<Pair<String, String>>?,
    ): Boolean {
        if (attributes.isNullOrEmpty()) return false
        val isInput = tag.equals("input", ignoreCase = true)
        for ((k, v) in attributes) {
            if (isInput && k.equals("type", ignoreCase = true) && v.equals("password", ignoreCase = true)) {
                return true
            }
            if (k.equals("autocomplete", ignoreCase = true) && matchesSensitive(v, SENSITIVE_AUTOFILL_TOKENS)) {
                return true
            }
        }
        return false
    }

    internal fun hasSensitiveHint(hint: String?): Boolean {
        if (hint.isNullOrBlank()) return false
        return matchesSensitive(hint, SENSITIVE_HINT_TOKENS)
    }

    internal fun sanitizeWebUri(uri: Uri?): String? {
        if (uri == null) return null
        val scheme = uri.scheme?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val port = uri.port
        val authority = if (port > 0) "$host:$port" else host
        val path = uri.encodedPath.orEmpty()
        return Uri.Builder()
            .scheme(scheme)
            .encodedAuthority(authority)
            .encodedPath(path)
            .build()
            .toString()
    }

    internal fun capAppLabel(raw: String): String =
        if (raw.length <= ScreenSnapshot.MAX_APP_LABEL_LENGTH) {
            raw
        } else {
            raw.take(ScreenSnapshot.MAX_APP_LABEL_LENGTH)
        }

    internal fun resolveAppLabel(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        val resolved =
            runCatching {
                    val pm = context.packageManager
                    val appInfo = pm.getApplicationInfo(packageName, 0)
                    pm.getApplicationLabel(appInfo).toString()
                }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: packageName
        return capAppLabel(resolved)
    }

    /**
     * Truncates [text] so its UTF-8 encoding is at most [maxBytes] bytes without splitting
     * multi-byte code points or UTF-16 surrogate pairs.
     */
    internal fun truncateUtf8(text: String, maxBytes: Int): String {
        if (maxBytes <= 0 || text.isEmpty()) return ""
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        var bytes = 0
        var idx = 0
        while (idx < text.length) {
            val cp = text.codePointAt(idx)
            val charCount = Character.charCount(cp)
            val cpBytes =
                when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
            if (bytes + cpBytes > maxBytes) break
            bytes += cpBytes
            idx += charCount
        }
        return text.substring(0, idx)
    }

    /**
     * Whether [raw] names a sensitive field. Long tokens match anywhere in the lowercased
     * letters-and-digits form (`"one-time-code"`, `"creditCardNumber"`); short ones such as `pin`
     * or `otp` must be a whole word, so `"shipping"` or `"spinner"` don't drop an ordinary field.
     */
    private fun matchesSensitive(raw: String, tokens: List<String>): Boolean {
        val normalized = buildString(raw.length) {
            for (ch in raw) if (ch.isLetterOrDigit()) append(ch.lowercaseChar())
        }
        val words = splitWords(raw)
        return tokens.any { token ->
            if (token.length > SHORT_TOKEN_LENGTH) token in normalized else token in words
        }
    }

    /** Splits on non-alphanumerics and camelCase humps: `"ccCsc"` → `cc`, `csc`. */
    private fun splitWords(raw: String): Set<String> {
        val words = HashSet<String>()
        val current = StringBuilder()
        fun flush() {
            if (current.isNotEmpty()) words += current.toString().lowercase()
            current.setLength(0)
        }
        for ((i, ch) in raw.withIndex()) {
            when {
                !ch.isLetterOrDigit() -> flush()
                ch.isUpperCase() && i > 0 && raw[i - 1].isLowerCase() -> {
                    flush()
                    current.append(ch)
                }
                else -> current.append(ch)
            }
        }
        flush()
        return words
    }

    private const val SHORT_TOKEN_LENGTH: Int = 4

    private const val EXTRA_IS_PASSWORD: String = "isPassword"
    private const val EXTRA_A11Y_PASSWORD: String = "android.view.accessibility.extra.PASSWORD"

    private val SENSITIVE_AUTOFILL_TOKENS: List<String> =
        listOf(
            "password",
            "passcode",
            "creditcard",
            "cardnumber",
            "securitycode",
            "cvv",
            "cvc",
            "csc",
            "ccnumber",
            "cccsc",
            "ccexp",
            "otp",
            "onetimecode",
            "2fa",
            "smsotp",
            "pin",
        )

    private val SENSITIVE_HINT_TOKENS: List<String> =
        listOf(
            "password",
            "passcode",
            "creditcard",
            "cardnumber",
            "securitycode",
            "cvv",
            "cvc",
            "otp",
            "onetimecode",
            "verificationcode",
            "2fa",
            "pin",
            "csc",
        )
}
