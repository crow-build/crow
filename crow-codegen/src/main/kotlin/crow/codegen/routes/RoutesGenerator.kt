package crow.codegen.routes

// Turns a routes folder into `Routes` (a class per page) and its `RouteTable` (ROUTING.md §7-8).
// Pure: sources in, Kotlin out, or every problem found, each at its file and line.

/** A file under the routes folder: its path from the folder (`users/_id.kt`) and its text. */
public data class RouteSource(
    public val path: String,
    public val text: String,
)

/** The routes folder has problems; [errors] are `file:line: message`, sorted. */
public class RoutesException(public val errors: List<String>) : Exception(errors.joinToString("\n"))

/** A routes folder's file or folder name, by the grammar of ROUTING.md §8.3. */
private sealed class Seg(val written: String) {
    /** A URL segment; inner `_` becomes `-`. */
    class Static(written: String) : Seg(written)

    /** `_name`: a path param. */
    class Param(written: String, val name: String) : Seg(written)

    /** `__name`: a catch-all (files only, last). */
    class Rest(written: String, val name: String) : Seg(written)

    /** `_group_name`: no URL segment (folders only). */
    class Group(written: String) : Seg(written)

    companion object {
        fun of(name: String): Seg =
            when {
                name.startsWith("_group_") -> Group(name)
                name.startsWith("__") -> Rest(name, name.removePrefix("__"))
                name.startsWith("_") -> Param(name, name.removePrefix("_"))
                else -> Static(name)
            }
    }
}

private val RESERVED_FILES = setOf("_layout", "_not_found", "_error")
private val NAME = Regex("[a-z][a-z0-9_]*")

private val BUILTINS =
    mapOf(
        "String" to "kotlin.String",
        "Int" to "kotlin.Int",
        "Long" to "kotlin.Long",
        "Float" to "kotlin.Float",
        "Double" to "kotlin.Double",
        "Boolean" to "kotlin.Boolean",
        "Char" to "kotlin.Char",
        "Unit" to "kotlin.Unit",
        "List" to "kotlin.collections.List",
        "Throwable" to "kotlin.Throwable",
    )
private val SCALARS = setOf("String", "Int", "Long", "Float", "Double", "Boolean")

private fun camel(snake: String): String =
    snake
        .split('_')
        .filter { it.isNotEmpty() }
        .mapIndexed { i, w -> if (i == 0) w else w.replaceFirstChar(Char::uppercaseChar) }
        .joinToString("")

private fun pascal(snake: String): String = camel(snake).replaceFirstChar(Char::uppercaseChar)

private fun quote(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""

/** A parameter of a page, as its route class carries it. */
private class RouteParam(
    val name: String,
    /** The type as written, without `?` (`Long`, `ProfileTab`, `List<String>`). */
    val base: String,
    val qualified: String,
    val nullable: Boolean,
    /** Its default, qualified (`app.ProfileTab.Posts`), or null for none. */
    val default: String?,
    val kind: Kind,
) {
    enum class Kind {
        Path,
        Rest,
        Query,
    }

    val isEnum: Boolean
        get() = base !in SCALARS && kind != Kind.Rest

    val fieldType: String
        get() = qualified + if (nullable) "?" else ""
}

private class Page(
    val source: String,
    val line: Int,
    val folders: List<String>,
    val base: String,
    val classPath: List<String>,
    val pattern: String,
    val function: String,
    val params: List<RouteParam>,
    val config: String?,
) {
    val ref: String
        get() = "Routes." + classPath.joinToString(".")

    val isObject: Boolean
        get() = params.isEmpty()

    val folder: String
        get() = folders.joinToString("/")

    fun instance(): String? =
        when {
            isObject -> ref
            params.all { it.default != null || it.nullable } -> "$ref()"
            else -> null
        }
}

private class Layout(
    val source: String,
    val line: Int,
    val folder: String,
    val function: String,
    val tabs: List<String>?,
)

private class Special(
    val source: String,
    val line: Int,
    val folder: String,
    val function: String,
    val arity: Int,
)

/**
 * Generates `Routes.kt` in [packageName] from the routes folder's [sources]. Throws
 * [RoutesException].
 */
public fun generateRoutes(sources: List<RouteSource>, packageName: String): String =
    Generator(packageName).run(sources)

private class Generator(private val packageName: String) {
    private val errors = ArrayList<String>()
    private val pages = ArrayList<Page>()
    private val layouts = HashMap<String, Layout>()
    private val errorPages = HashMap<String, Special>()
    private val notFoundPages = HashMap<String, Special>()

    private fun error(file: String, line: Int, message: String) {
        errors += "$file:$line: $message"
    }

    fun run(sources: List<RouteSource>): String {
        for (s in sources.sortedBy { it.path }) {
            // Route names are lowercase; a file named like a Kotlin type (`Styles.kt`) is plain
            // code
            // the pages share, not a route.
            if (!s.path.endsWith(".kt") || s.path.substringAfterLast('/').first().isUpperCase())
                continue
            val file =
                try {
                    scanKotlin(s.text)
                } catch (e: ScanException) {
                    error(s.path, e.line, e.message ?: "can't read this file")
                    continue
                }
            read(s.path, file)
        }
        checkCollisions()
        val tabs = tabsLayouts()
        val initial = initialRoute()
        if (errors.isNotEmpty()) throw RoutesException(errors.sorted())
        return emit(tabs, initial)
    }

    // --- Reading files ------------------------------------------------------------------------

    private fun read(path: String, file: KotlinFile) {
        val parts = path.removeSuffix(".kt").split('/')
        val folders = parts.dropLast(1)
        val base = parts.last()
        for (f in folders) {
            val seg = Seg.of(f)
            when {
                f in RESERVED_FILES ->
                    return error(path, 1, "$f is a reserved name: a folder can't use it")
                seg is Seg.Rest ->
                    return error(
                        path,
                        1,
                        "folder $f: a catch-all is a file (`$f.kt`), and it comes last",
                    )
                !checkName(path, seg) -> return
            }
        }
        if (file.packageName.isEmpty())
            return error(
                path,
                1,
                "a routes file needs a package line (the generated table calls its functions by qualified name)",
            )
        val folder = folders.joinToString("/")
        when (base) {
            "_layout" -> readLayout(path, folder, file)
            "_error" ->
                readSpecial(path, folder, file, 2, "(error: Throwable, retry: () -> Unit)")?.let {
                    errorPages[folder] = it
                }
            "_not_found" ->
                readSpecial(path, folder, file, -1, "(url: String) or ()")?.let {
                    notFoundPages[folder] = it
                }
            else -> readPage(path, folders, base, file)
        }
    }

    private fun checkName(path: String, seg: Seg): Boolean {
        val name =
            when (seg) {
                is Seg.Static -> seg.written
                is Seg.Param -> seg.name
                is Seg.Rest -> seg.name
                is Seg.Group -> seg.written.removePrefix("_group_")
            }
        if (!NAME.matches(name)) {
            error(
                path,
                1,
                "${seg.written}: route names are lowercase letters, digits and _, starting with a letter",
            )
            return false
        }
        if (
            seg is Seg.Param &&
                (name in setOf("layout", "not_found", "error") || name.startsWith("group_"))
        ) {
            error(path, 1, "${seg.written} is reserved (_layout, _not_found, _error, _group_…)")
            return false
        }
        return true
    }

    private fun readPage(path: String, folders: List<String>, base: String, file: KotlinFile) {
        val baseSeg = Seg.of(base)
        if (baseSeg is Seg.Group)
            return error(path, 1, "a group (_group_…) is a folder, not a page")
        if (base != "index" && !checkName(path, baseSeg)) return
        val annotated = file.functions.filter { f -> f.annotations.any { it.name == "Page" } }
        if (annotated.size != 1) {
            return error(
                path,
                1,
                if (annotated.isEmpty()) "no @Page function: a page file has one `@Page @Ui fun`"
                else
                    "more than one @Page function (lines ${annotated.joinToString { it.line.toString() }})",
            )
        }
        val fn = annotated.single()
        if (fn.annotations.none { it.name == "Ui" })
            error(path, fn.line, "${fn.name} is a @Page but not @Ui")
        if (fn.isPrivate)
            error(path, fn.line, "${fn.name} is private: the generated table calls it")

        // The URL: folders and file, or @Page(path = "…").
        val segs = folders.map(Seg::of) + listOfNotNull(baseSeg.takeIf { base != "index" })
        val override =
            fn.annotations
                .first { it.name == "Page" }
                .args
                .firstNotNullOfOrNull { arg ->
                    val value =
                        if (arg.size >= 3 && arg[0].text == "path" && arg[1].text == "=")
                            arg.drop(2)
                        else if (arg.size == 1) arg else null
                    value?.singleOrNull()?.takeIf { it.kind == Token.Kind.Str }
                }
        val pattern: String
        val pathParams: List<Pair<String, RouteParam.Kind>>
        if (override != null) {
            val text = override.text.trim('"')
            if ('$' in text || !text.startsWith("/"))
                return error(path, override.line, "@Page(path) is a plain string starting with /")
            pattern = text
            pathParams =
                text
                    .split('/')
                    .filter { it.startsWith("{") }
                    .map {
                        if (it.endsWith("...}"))
                            it.removePrefix("{").removeSuffix("...}") to RouteParam.Kind.Rest
                        else it.removePrefix("{").removeSuffix("}") to RouteParam.Kind.Path
                    }
        } else {
            val urlParts = segs.mapNotNull { s ->
                when (s) {
                    is Seg.Static -> s.written.replace('_', '-')
                    is Seg.Param -> "{${camel(s.name)}}"
                    is Seg.Rest -> "{${camel(s.name)}...}"
                    is Seg.Group -> null
                }
            }
            pattern = "/" + urlParts.joinToString("/")
            pathParams = segs.mapNotNull { s ->
                when (s) {
                    is Seg.Param -> camel(s.name) to RouteParam.Kind.Path
                    is Seg.Rest -> camel(s.name) to RouteParam.Kind.Rest
                    else -> null
                }
            }
        }

        // Parameters: path params are the page's identity, the rest are query params.
        val params = ArrayList<RouteParam>()
        val byName = fn.params.associateBy { it.name }
        for ((name, kind) in pathParams) {
            val p = byName[name]
            if (p == null) {
                error(
                    path,
                    fn.line,
                    "the URL $pattern has {$name}, but ${fn.name} has no parameter $name",
                )
                continue
            }
            routeParam(path, file, p, kind)?.let { params += it }
        }
        for (p in fn.params) if (pathParams.none { it.first == p.name })
            routeParam(path, file, p, RouteParam.Kind.Query)?.let { params += it }

        val classPath =
            folders.map(Seg::of).filter { it !is Seg.Group }.map { classNameOf(it) } +
                (if (base == "index") "Index" else classNameOf(baseSeg))

        val configs = file.vals.filter { it.initializer.firstOrNull()?.text == "routeConfig" }
        if (configs.size > 1) error(path, configs[1].line, "more than one routeConfig in this file")
        val config = configs.firstOrNull()
        if (config != null && config.isPrivate)
            error(path, config.line, "${config.name} is private: the generated table reads it")

        pages +=
            Page(
                path,
                fn.line,
                folders,
                base,
                classPath,
                pattern,
                "${file.packageName}.${fn.name}",
                params,
                config?.let { "${file.packageName}.${it.name}" },
            )
    }

    private fun classNameOf(seg: Seg): String =
        when (seg) {
            is Seg.Static -> pascal(seg.written)
            is Seg.Param -> pascal(seg.name)
            is Seg.Rest -> pascal(seg.name)
            is Seg.Group -> error("groups have no class")
        }

    private fun routeParam(
        path: String,
        file: KotlinFile,
        p: Param,
        kind: RouteParam.Kind,
    ): RouteParam? {
        val written = p.typeText
        val nullable = written.endsWith("?")
        val base = written.removeSuffix("?")
        if (p.name == "url")
            return fail(path, p, "a page parameter can't be named url (the route's URL property)")
        if (base == "Char")
            return fail(
                path,
                p,
                "parameter ${p.name}: use String, Int, Long, Float, Double, Boolean or an enum",
            )
        val default = p.default?.let { constant(path, file, p, it) ?: return null }
        when (kind) {
            RouteParam.Kind.Rest ->
                if (base != "List<String>" || nullable)
                    return fail(path, p, "catch-all ${p.name} is a List<String>")
            RouteParam.Kind.Path -> {
                if (nullable)
                    return fail(
                        path,
                        p,
                        "path param ${p.name} can't be nullable: it's part of the URL",
                    )
                if (p.default != null)
                    return fail(
                        path,
                        p,
                        "path param ${p.name} can't have a default: it's part of the URL",
                    )
                if (base in setOf("Float", "Double"))
                    return fail(
                        path,
                        p,
                        "path param ${p.name}: use String, Int, Long, Boolean or an enum",
                    )
            }
            RouteParam.Kind.Query -> {
                if (!nullable && p.default == null)
                    return fail(
                        path,
                        p,
                        "query param ${p.name} needs a default (or a nullable type, defaulting to null)",
                    )
                if (nullable && default != null && default != "null")
                    return fail(
                        path,
                        p,
                        "nullable query param ${p.name} defaults to null (a URL can't tell an explicit null from the default)",
                    )
            }
        }
        if (kind != RouteParam.Kind.Rest && ('<' in base || '(' in base))
            return fail(
                path,
                p,
                "parameter ${p.name}: $written can't be in a URL (String, Int, Long, Float, Double, Boolean or an enum)",
            )
        return RouteParam(
            p.name,
            base,
            qualify(base, file),
            nullable,
            default ?: if (nullable) "null" else null,
            kind,
        )
    }

    private fun fail(path: String, p: Param, message: String): RouteParam? {
        error(path, p.line, message)
        return null
    }

    /** A default value, qualified: a literal, a constant or an enum entry (ROUTING.md §8.2). */
    private fun constant(path: String, file: KotlinFile, p: Param, tokens: List<Token>): String? {
        val t = tokens
        val ok =
            when {
                t.size == 1 && t[0].kind == Token.Kind.Str -> '$' !in t[0].text
                t.size == 1 && (t[0].kind == Token.Kind.Number || t[0].kind == Token.Kind.Char) ->
                    true
                t.size == 1 && t[0].text in setOf("true", "false", "null") -> true
                t.size == 2 && t[0].text == "-" && t[1].kind == Token.Kind.Number -> true
                t.isNotEmpty() &&
                    t.size % 2 == 1 &&
                    t.withIndex().all { (i, tok) ->
                        if (i % 2 == 0) tok.kind == Token.Kind.Identifier else tok.text == "."
                    } -> {
                    return qualify(t.joinToString(""), file)
                }
                else -> false
            }
        if (!ok) {
            error(
                path,
                p.line,
                "the default of ${p.name} must be a literal, a constant or an enum entry (it's copied onto the generated route class)",
            )
            return null
        }
        return t.joinToString("")
    }

    /**
     * [name] (`ProfileTab`, `Tab.Posts`, `DEFAULT`) by its qualified name: imports, built-ins, then
     * the file's package.
     */
    private fun qualify(name: String, file: KotlinFile): String {
        if ('<' in name) {
            // List<String>: qualify the outer name and its arguments.
            val outer = name.substringBefore('<')
            val inner = name.substringAfter('<').removeSuffix(">")
            return qualify(outer, file) +
                "<" +
                inner.split(',').joinToString(", ") { qualify(it.trim(), file) } +
                ">"
        }
        val first = name.substringBefore('.')
        val rest = name.removePrefix(first)
        file.imports[first]?.let {
            return it + rest
        }
        BUILTINS[first]?.let {
            return it + rest
        }
        if ('.' in name && first.first().isLowerCase()) return name // already qualified
        return file.packageName + "." + name
    }

    private fun readLayout(path: String, folder: String, file: KotlinFile) {
        val fns =
            file.functions.filter { f ->
                f.annotations.any { it.name == "Layout" || it.name == "TabsLayout" }
            }
        if (fns.size != 1)
            return error(
                path,
                1,
                "a _layout file has one `@Layout @Ui fun` or `@TabsLayout(\"a\", \"b\") @Ui fun`",
            )
        val fn = fns.single()
        if (fn.isPrivate)
            error(path, fn.line, "${fn.name} is private: the generated table calls it")
        val tabsAnnotation = fn.annotations.firstOrNull { it.name == "TabsLayout" }
        val tabs = tabsAnnotation?.let { a ->
            a.args.map { arg ->
                val tok = arg.singleOrNull()
                if (tok == null || tok.kind != Token.Kind.Str || '$' in tok.text) {
                    error(path, a.line, "@TabsLayout takes the tabs' names as plain strings")
                    ""
                } else {
                    tok.text.trim('"')
                }
            }
        }
        if (tabs != null && tabs.isEmpty())
            error(path, fn.line, "@TabsLayout needs at least one tab")
        if (fn.params.size != 1)
            error(
                path,
                fn.line,
                if (tabs != null) "${fn.name} takes the tabs (`@Once tabs: TabsScope`)"
                else "${fn.name} takes its content (`content: @Ui () -> Unit`)",
            )
        layouts[folder] = Layout(path, fn.line, folder, "${file.packageName}.${fn.name}", tabs)
    }

    private fun readSpecial(
        path: String,
        folder: String,
        file: KotlinFile,
        arity: Int,
        shape: String,
    ): Special? {
        val fns =
            file.functions.filter { f -> f.annotations.any { it.name == "Ui" } && !f.isPrivate }
        if (fns.size != 1) {
            error(path, 1, "this file has one public @Ui function $shape")
            return null
        }
        val fn = fns.single()
        if (arity >= 0 && fn.params.size != arity || arity < 0 && fn.params.size > 1) {
            error(path, fn.line, "${fn.name} takes $shape")
            return null
        }
        return Special(path, fn.line, folder, "${file.packageName}.${fn.name}", fn.params.size)
    }

    // --- Checks across files ------------------------------------------------------------------

    private fun checkCollisions() {
        val namespaces = HashMap<List<String>, Page>()
        for (p in pages) for (k in 1 until p.classPath.size) namespaces.putIfAbsent(
            p.classPath.take(k),
            p,
        )
        val byClass = pages.groupBy { it.classPath }
        for ((cls, ps) in byClass) {
            if (ps.size > 1)
                error(
                    ps[1].source,
                    ps[1].line,
                    "${ps[1].ref} is also ${ps[0].source}: two pages can't have the same name",
                )
            val inside = namespaces[cls]
            if (inside != null) {
                val p = ps[0]
                val folderName = p.base
                error(
                    p.source,
                    p.line,
                    "${p.source} and the folder of ${inside.source} both name ${p.ref}: move it to ${(p.folders + folderName).joinToString("/")}/index.kt",
                )
            }
        }
        for ((pattern, ps) in pages.groupBy { it.pattern }) {
            if (ps.size > 1)
                error(
                    ps[1].source,
                    ps[1].line,
                    "${ps[1].source} and ${ps[0].source} have the same URL $pattern",
                )
        }
        for (s in notFoundPages.values) if ('{' in urlOf(s.folder))
            error(
                s.source,
                s.line,
                "a _not_found covers a static folder (not one under a path param)",
            )
    }

    /** The URL of folder [folder] (groups skipped; params as `{name}`). */
    private fun urlOf(folder: String): String =
        "/" +
            folder
                .split('/')
                .filter { it.isNotEmpty() }
                .map(Seg::of)
                .mapNotNull { s ->
                    when (s) {
                        is Seg.Static -> s.written.replace('_', '-')
                        is Seg.Param -> "{${camel(s.name)}}"
                        else -> null
                    }
                }
                .joinToString("/")

    /** Each tabs layout, with its tabs' roots and wrappers. */
    private class TabsInfo(val layout: Layout, val roots: List<Page>, val wraps: List<Layout?>)

    private fun tabsLayouts(): Map<String, TabsInfo> {
        val out = LinkedHashMap<String, TabsInfo>()
        val tabFolders = HashSet<String>()
        for (l in layouts.values.sortedBy { it.folder }) {
            val names = l.tabs ?: continue
            val roots = ArrayList<Page>()
            val wraps = ArrayList<Layout?>()
            for (name in names) {
                val child = if (l.folder.isEmpty()) name else "${l.folder}/$name"
                val root =
                    pages.firstOrNull { it.folder == l.folder && it.base == name }
                        ?: pages.firstOrNull { it.folder == child && it.base == "index" }
                if (root == null) {
                    error(
                        l.source,
                        l.line,
                        "tab $name has no page: add $child.kt or $child/index.kt",
                    )
                    continue
                }
                if (root.instance() == null)
                    error(
                        root.source,
                        root.line,
                        "${root.ref} is a tab's first screen, so it can't need parameters (give its query params defaults)",
                    )
                roots += root
                wraps += layouts[child]?.takeIf { it.tabs == null }
                tabFolders += child
            }
            out[l.folder] = TabsInfo(l, roots, wraps)
        }
        for (l in layouts.values) {
            if (l.tabs == null && l.folder.isNotEmpty() && l.folder !in tabFolders) {
                error(
                    l.source,
                    l.line,
                    "a @Layout wraps the whole app (routes/_layout.kt) or a tab (in the tab's folder); other folders come in v2",
                )
            }
        }
        return out
    }

    /** The tabs steps from the root stack to a node at [folders] and optional [file]. */
    private fun chainOf(folders: List<String>, file: String?): List<Pair<String, Int>> {
        val steps = ArrayList<Pair<String, Int>>()
        for (d in 0..folders.size) {
            val here = folders.take(d).joinToString("/")
            val names = layouts[here]?.tabs ?: continue
            val next = if (d < folders.size) folders[d] else file ?: continue
            val index = names.indexOf(next)
            if (index >= 0) steps += tabsId(here) to index
        }
        return steps
    }

    private fun tabsId(folder: String): String = folder.ifEmpty { "_root" }

    private fun initialRoute(): String? {
        pages
            .firstOrNull { it.pattern == "/" }
            ?.let { home ->
                return home.instance()
                    ?: run {
                        error(home.source, home.line, "the start page can't need parameters")
                        null
                    }
            }
        val firstTabs =
            layouts.values
                .filter {
                    it.tabs != null &&
                        chainOf(it.folder.split('/').filter(String::isNotEmpty), null).isEmpty()
                }
                .minByOrNull { it.folder }
        val name = firstTabs?.tabs?.firstOrNull()
        val root = name?.let { n ->
            pages.firstOrNull { it.folder == firstTabs.folder && it.base == n }
                ?: pages.firstOrNull {
                    it.folder ==
                        (if (firstTabs.folder.isEmpty()) n else "${firstTabs.folder}/$n") &&
                        it.base == "index"
                }
        }
        if (root == null) {
            if (pages.isNotEmpty() || layouts.isNotEmpty())
                error("routes", 1, "no start page: add index.kt (the URL /) or a tabs layout")
            else error("routes", 1, "the routes folder has no pages")
            return null
        }
        return root.instance()
    }

    // --- Writing ------------------------------------------------------------------------------

    private fun emit(tabs: Map<String, TabsInfo>, initial: String?): String {
        val out = StringBuilder()
        out.appendLine(
            "// Generated by the crow.routes Gradle plugin from the routes folder: don't edit."
        )
        out.appendLine(
            "@file:Suppress(\"RedundantVisibilityModifier\", \"RemoveRedundantQualifierName\", \"unused\")"
        )
        out.appendLine()
        out.appendLine("package $packageName")
        out.appendLine()
        out.appendLine(
            "/** The app's pages, a class per page file (ROUTING.md §8): `Routes.Users.Id(5)`. */"
        )
        out.appendLine("public object Routes {")
        emitNamespace(out, emptyList(), 1)
        out.appendLine()
        out.appendLine(
            "    /** Every page, tabs layout and not-found page: what `Router(Routes.table)` takes. */"
        )
        out.appendLine("    public val table: crow.router.RouteTable by lazy { buildRouteTable() }")
        out.appendLine("}")
        out.appendLine()

        val sortedPages = pages.sortedBy { it.source }
        out.appendLine(
            "private fun buildRouteTable(): crow.router.RouteTable = crow.router.RouteTable("
        )
        out.appendLine("    pages = listOf(")
        for ((i, p) in sortedPages.withIndex()) emitSpec(out, p, i)
        out.appendLine("    ),")
        out.appendLine("    tabs = listOf(")
        for ((folder, info) in tabs) {
            val chain = chainOf(folder.split('/').filter(String::isNotEmpty), null)
            out.appendLine("        crow.router.TabsSpec(")
            out.appendLine("            id = ${quote(tabsId(folder))},")
            out.appendLine("            tabs = listOf(")
            for ((k, root) in info.roots.withIndex()) {
                val tabNames = info.layout.tabs ?: continue
                val name = tabNames[k]
                val wrap = info.wraps[k]?.let { wrapLambda(it.function) } ?: "null"
                out.appendLine(
                    "                crow.router.TabSpec(${quote(name)}, ${root.instance()}, wrap = $wrap),"
                )
            }
            out.appendLine("            ),")
            out.appendLine("            chain = ${chainList(chain)},")
            out.appendLine(
                "            render = { tabs, scope -> crow.runtime.invokeUi({ ${info.layout.function}(tabs) }, scope) },"
            )
            out.appendLine("        ),")
        }
        out.appendLine("    ),")
        out.appendLine("    notFound = listOf(")
        for (s in notFoundPages.values.sortedBy { it.folder }) {
            val call = if (s.arity == 1) "${s.function}(url)" else "${s.function}()"
            out.appendLine(
                "        crow.router.NotFoundSpec(${quote(urlOf(s.folder))}) { url, scope -> crow.runtime.invokeUi({ $call }, scope) },"
            )
        }
        out.appendLine("    ),")
        out.appendLine("    initial = $initial,")
        val rootWrap = layouts[""]?.takeIf { it.tabs == null }
        out.appendLine("    wrap = ${rootWrap?.let { wrapLambda(it.function) } ?: "null"},")
        out.appendLine(")")
        for ((i, p) in sortedPages.withIndex()) emitDecoder(out, p, i)
        return out.toString()
    }

    private fun wrapLambda(function: String): String =
        "{ content, scope -> crow.runtime.invokeUi({ $function { content(crow.runtime.currentUiScope()) } }, scope) }"

    private fun chainList(chain: List<Pair<String, Int>>): String =
        if (chain.isEmpty()) "emptyList()"
        else
            "listOf(" +
                chain.joinToString { (id, i) -> "crow.router.TabStep(${quote(id)}, $i)" } +
                ")"

    private fun emitNamespace(out: StringBuilder, path: List<String>, depth: Int) {
        val indent = "    ".repeat(depth)
        val here =
            pages
                .filter {
                    it.classPath.size == path.size + 1 && it.classPath.take(path.size) == path
                }
                .sortedBy { it.classPath.last() }
        val subspaces =
            pages
                .filter {
                    it.classPath.size > path.size + 1 && it.classPath.take(path.size) == path
                }
                .map { it.classPath[path.size] }
                .distinct()
                .sorted()
        var first = true
        for (p in here) {
            if (!first) out.appendLine()
            first = false
            emitRouteClass(out, p, indent)
        }
        for (name in subspaces) {
            if (!first) out.appendLine()
            first = false
            out.appendLine("${indent}public object $name {")
            emitNamespace(out, path + name, depth + 1)
            out.appendLine("$indent}")
        }
    }

    private fun emitRouteClass(out: StringBuilder, p: Page, indent: String) {
        out.appendLine("$indent/** `${p.pattern}`, from ${p.source}. */")
        val name = p.classPath.last()
        if (p.isObject) {
            out.appendLine("${indent}public data object $name : crow.router.Route {")
            out.appendLine("$indent    override val url: String get() = ${quote(p.pattern)}")
            out.appendLine("$indent}")
            return
        }
        val fields =
            p.params.joinToString(", ") { f ->
                "public val ${f.name}: ${f.fieldType}" + (f.default?.let { " = $it" } ?: "")
            }
        out.appendLine("${indent}public data class $name($fields) : crow.router.Route {")
        val path = p.params.filter { it.kind == RouteParam.Kind.Path }
        val rest = p.params.firstOrNull { it.kind == RouteParam.Kind.Rest }
        val query = p.params.filter { it.kind == RouteParam.Kind.Query }
        val args = ArrayList<String>()
        args += quote(p.pattern)
        if (path.isNotEmpty())
            args +=
                "mapOf(" +
                    path.joinToString { f -> "${quote(f.name)} to ${encode(f, f.name)}" } +
                    ")"
        if (rest != null) args += "rest = ${rest.name}"
        if (query.isNotEmpty()) {
            args +=
                "query = listOf(" +
                    query.joinToString { f ->
                        val value =
                            when {
                                f.nullable -> "${f.name}?.let { ${encode(f, "it")} }"
                                else ->
                                    "if (${f.name} == ${f.default}) null else ${encode(f, f.name)}"
                            }
                        "${quote(f.name)} to ($value)"
                    } +
                    ")"
        }
        out.appendLine(
            "$indent    override val url: String get() = crow.router.buildUrl(${args.joinToString(", ")})"
        )
        out.appendLine("$indent}")
    }

    /** [expr] (a non-null value of [f]'s type) as URL text. */
    private fun encode(f: RouteParam, expr: String): String =
        when {
            f.base == "String" -> expr
            f.isEnum -> "$expr.name.lowercase()"
            else -> "$expr.toString()"
        }

    /** Reading [f] from URL text [text] (a `String?`): null when it doesn't parse. */
    private fun decode(f: RouteParam, text: String): String =
        when (f.base) {
            "String" -> text
            "Int" -> "crow.router.RouteCodec.int($text)"
            "Long" -> "crow.router.RouteCodec.long($text)"
            "Float" -> "crow.router.RouteCodec.float($text)"
            "Double" -> "crow.router.RouteCodec.double($text)"
            "Boolean" -> "crow.router.RouteCodec.boolean($text)"
            else -> "crow.router.RouteCodec.enum<${f.qualified}>($text)"
        }

    private fun emitSpec(out: StringBuilder, p: Page, i: Int) {
        val error = nearestErrorPage(p.folders)
        val identity =
            p.params
                .filter { it.kind != RouteParam.Kind.Query }
                .let { ids ->
                    when (ids.size) {
                        0 -> "Unit"
                        1 -> "it.${ids[0].name}"
                        else -> "listOf(" + ids.joinToString { "it.${it.name}" } + ")"
                    }
                }
        val call =
            "${p.function}(" +
                p.params.joinToString(", ") { "${it.name} = route.value.${it.name}" } +
                ")"
        out.appendLine("        crow.router.RouteSpec(")
        out.appendLine("            id = ${quote(p.source.removeSuffix(".kt"))},")
        out.appendLine("            pattern = ${quote(p.pattern)},")
        out.appendLine("            type = ${p.ref}::class,")
        out.appendLine("            chain = ${chainList(chainOf(p.folders, p.base))},")
        out.appendLine("            config = ${p.config ?: "crow.router.RouteConfig()"},")
        if (error != null)
            out.appendLine(
                "            error = { error, retry, scope -> crow.runtime.invokeUi({ ${error.function}(error, retry) }, scope) },"
            )
        out.appendLine("            decode = ::decode$i,")
        out.appendLine("            identity = { $identity },")
        // Query params are passed as live props: a query change updates the page in place.
        out.appendLine(
            "            render = { route, scope -> crow.runtime.invokeUi({ $call }, scope) },"
        )
        out.appendLine("        ),")
    }

    private fun nearestErrorPage(folders: List<String>): Special? {
        for (d in folders.size downTo 0) errorPages[folders.take(d).joinToString("/")]?.let {
            return it
        }
        return null
    }

    private fun emitDecoder(out: StringBuilder, p: Page, i: Int) {
        out.appendLine()
        out.appendLine(
            "private fun decode$i(path: Map<String, String>, query: Map<String, String>, rest: List<String>): ${p.ref}? {"
        )
        if (p.isObject) {
            out.appendLine("    return ${p.ref}")
            out.appendLine("}")
            return
        }
        for (f in p.params) {
            val v = "${f.name}_"
            when (f.kind) {
                RouteParam.Kind.Path ->
                    out.appendLine(
                        "    val $v = ${decode(f, "path[${quote(f.name)}]")} ?: return null"
                    )
                RouteParam.Kind.Rest -> out.appendLine("    val $v = rest")
                RouteParam.Kind.Query -> {
                    val key = quote(f.name)
                    out.appendLine(
                        "    val $v = if ($key in query) ${decode(f, "query[$key]")} ?: return null else ${f.default}"
                    )
                }
            }
        }
        out.appendLine(
            "    return ${p.ref}(" +
                p.params.joinToString(", ") { "${it.name} = ${it.name}_" } +
                ")"
        )
        out.appendLine("}")
    }
}
