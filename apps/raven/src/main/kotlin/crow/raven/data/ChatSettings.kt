package crow.raven.data

import crow.signals.Signal
import crow.store.ReactiveStore
import crow.store.StoreKeys

/**
 * Chat's non-secret settings, each a persisted signal: write one and it is saved.
 *
 * Key names are kept from earlier builds so saved choices carry over (model and effort use new keys
 * on purpose: the Anthropic-era choices should not).
 */
public class ChatSettings(
    store: ReactiveStore,
    defaultBackend: BackendMode = BackendMode.OpenRouter,
) {
    /**
     * The OpenRouter model id every reply uses, any model from the picker. Starts from the choice
     * earlier builds kept as one of the suggested models.
     */
    public val modelId: Signal<String> =
        store.state(
            StoreKeys.string(
                "settings.chatModelId",
                store
                    .state(
                        StoreKeys.enum(
                            "settings.openRouterModel",
                            ChatModelOption.entries,
                            ChatModelOption.Default,
                        )
                    )
                    .peek()
                    .id,
            )
        )
    public val imageModel: Signal<ImageModelOption> =
        store.state(
            StoreKeys.enum(
                "settings.imageModel",
                ImageModelOption.entries,
                ImageModelOption.Default,
            )
        )
    public val effort: Signal<ChatEffort> =
        store.state(
            StoreKeys.enum("settings.reasoningEffort", ChatEffort.entries, ChatEffort.Default)
        )
    public val accent: Signal<ChatAccent> =
        store.state(StoreKeys.enum("settings.accent", ChatAccent.entries, ChatAccent.Blue))
    public val glass: Signal<GlassLook> =
        store.state(StoreKeys.enum("settings.glass", GlassLook.entries, GlassLook.Liquid))
    public val theme: Signal<ThemeMode> =
        store.state(StoreKeys.enum("settings.theme", ThemeMode.entries, ThemeMode.Dark))
    public val backend: Signal<BackendMode> =
        store.state(StoreKeys.enum("settings.backend", BackendMode.entries, defaultBackend))
}
