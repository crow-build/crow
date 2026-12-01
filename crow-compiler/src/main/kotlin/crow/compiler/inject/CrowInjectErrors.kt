package crow.compiler.inject

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.error1
import org.jetbrains.kotlin.diagnostics.error2
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.diagnostics.rendering.CommonRenderers

/** Compile-time diagnostics for `crow-inject` (`CR2001`–`CR2007`, `docs/proposal/INJECT.md`). */
public object CrowInjectErrors : KtDiagnosticsContainer() {
    /** Missing binding for a required dependency (includes full dependency chain). */
    public val CR2001_MISSING_BINDING by error1<PsiElement, String>()

    /** Two bindings or screens register the same `(Type, Qualifier)` key or route type. */
    public val CR2002_DUPLICATE_BINDING by error2<PsiElement, String, String>()

    /** Dependency cycle not broken by `Lazy<T>` or `() -> T`. */
    public val CR2003_DEPENDENCY_CYCLE by error1<PsiElement, String>()

    /** Longer-lived scope depends on a shorter-lived or unavailable scope. */
    public val CR2004_SCOPE_VIOLATION by error1<PsiElement, String>()

    /** Invalid `@ContributesBinding` target, scope, or supertype inference. */
    public val CR2005_INVALID_CONTRIBUTES_BINDING by error2<PsiElement, String, String>()

    /** Subtree `Overrides` replaces a binding scoped at or above the override boundary. */
    public val CR2006_INVALID_OVERRIDE by error1<PsiElement, String>()

    /** Malformed `@Inject`, `@AppGraph`, `@KeyedScope`, or `@ScopeKey` declaration. */
    public val CR2007_INVALID_INJECT by error2<PsiElement, String, String>()

    override fun getRendererFactory(): BaseDiagnosticRendererFactory = CrowInjectErrorMessages
}

public object CrowInjectErrorMessages : BaseDiagnosticRendererFactory() {
    override val MAP by
        KtDiagnosticFactoryToRendererMap("CrowInject") { map ->
            map.put(
                CrowInjectErrors.CR2001_MISSING_BINDING,
                "[CR2001] Missing binding: {0}. Provide it with @Inject, @Provides, @ContributesBinding, or as a createGraph input.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowInjectErrors.CR2002_DUPLICATE_BINDING,
                "[CR2002] Duplicate binding for {0}: {1}. Add a @Qualifier to distinguish them or remove one binding.",
                CommonRenderers.STRING,
                CommonRenderers.STRING,
            )
            map.put(
                CrowInjectErrors.CR2003_DEPENDENCY_CYCLE,
                "[CR2003] Dependency cycle: {0}. Break the cycle with Lazy<T> or () -> T.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowInjectErrors.CR2004_SCOPE_VIOLATION,
                "[CR2004] Scope violation: {0}.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowInjectErrors.CR2005_INVALID_CONTRIBUTES_BINDING,
                "[CR2005] Invalid @ContributesBinding on ''{0}'': {1}.",
                CommonRenderers.STRING,
                CommonRenderers.STRING,
            )
            map.put(
                CrowInjectErrors.CR2006_INVALID_OVERRIDE,
                "[CR2006] Invalid Overrides: {0}. Replace ancestor-scoped bindings in createGraph<G> '{' replace<...>(...) '}' instead.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowInjectErrors.CR2007_INVALID_INJECT,
                "[CR2007] Invalid @Inject declaration ''{0}'': {1}.",
                CommonRenderers.STRING,
                CommonRenderers.STRING,
            )
        }
}
