package crow.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/** Entry point of the Crow compiler plugin (RFC §6). */
class CrowPluginRegistrar : CompilerPluginRegistrar() {
    override val pluginId: String
        get() = "build.crow"

    override val supportsK2: Boolean
        get() = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val injectCache = crow.compiler.inject.InjectAnalysisCache()
        val hotReload = configuration.getBoolean(CrowConfigKeys.HOT_RELOAD)
        FirExtensionRegistrarAdapter.registerExtension(
            crow.compiler.fir.CrowFirExtensionRegistrar(injectCache)
        )
        IrGenerationExtension.registerExtension(CrowIrGenerationExtension(injectCache, hotReload))
    }
}

class CrowIrGenerationExtension() : IrGenerationExtension {
    private var injectCache: crow.compiler.inject.InjectAnalysisCache =
        crow.compiler.inject.InjectAnalysisCache()
    private var hotReload: Boolean = false

    internal constructor(
        injectCache: crow.compiler.inject.InjectAnalysisCache,
        hotReload: Boolean = false,
    ) : this() {
        this.injectCache = injectCache
        this.hotReload = hotReload
    }

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        // Modules that don't see crow-runtime have nothing to lower.
        val scopeClass = pluginContext.finderForBuiltins().findClass(CrowNames.UiScope) ?: return
        val hotLowering = if (hotReload) HotReloadLowering(pluginContext) else null
        hotLowering?.lowerPreUi(moduleFragment)
        SavedKeyLowering(pluginContext).lower(moduleFragment)
        crow.compiler.inject.InjectLowering(pluginContext, injectCache).lower(moduleFragment)
        UiScopeLowering(pluginContext, scopeClass).lower(moduleFragment)
        hotLowering?.lowerPostUi(moduleFragment)
    }
}

object CrowNames {
    val RUNTIME: FqName = FqName("crow.runtime")
    val Ui: ClassId = ClassId(RUNTIME, Name.identifier("Ui"))
    val UiFqName: FqName = Ui.asSingleFqName()
    val UiScope: ClassId = ClassId(RUNTIME, Name.identifier("UiScope"))
    val PropsFqName: FqName = FqName("crow.runtime.Props")
    val IntrinsicModifierFq: FqName = FqName("crow.runtime.IntrinsicModifier")
    val FusedModifiersFq: FqName = FqName("crow.runtime.FusedModifiers")
    val FusedTargetFq: FqName = FqName("crow.runtime.FusedTarget")
    val BoundToFq: FqName = FqName("crow.runtime.BoundTo")
    val LeafVariantFq: FqName = FqName("crow.runtime.LeafVariant")
    val OnceContentFq: FqName = FqName("crow.runtime.OnceContent")
    val currentUiScope: CallableId = CallableId(RUNTIME, Name.identifier("currentUiScope"))
    val invokeUi: CallableId = CallableId(RUNTIME, Name.identifier("invokeUi"))
    val isLiveProp: CallableId = CallableId(RUNTIME, Name.identifier("isLiveProp"))
    val liveProp: CallableId = CallableId(RUNTIME, Name.identifier("liveProp"))
    val liveIntProp: CallableId = CallableId(RUNTIME, Name.identifier("liveIntProp"))

    /** Name of the hidden scope parameter added to `@Ui` functions and `@Ui` lambdas. */
    const val SCOPE_PARAM: String = "\$ui"
}
