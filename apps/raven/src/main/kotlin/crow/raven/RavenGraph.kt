package crow.raven

import crow.agent.AgentDirectory
import crow.agent.Capability
import crow.agent.FileScopeStore
import crow.agent.ScopeStore
import crow.agent.android.AndroidAssistantRelay
import crow.agent.android.AndroidCalendarBackend
import crow.agent.android.AndroidContactsBackend
import crow.agent.android.AndroidIntentExecutor
import crow.agent.android.AndroidLocationBackend
import crow.agent.android.AndroidNotificationBackend
import crow.agent.android.AndroidNotificationStore
import crow.agent.android.AndroidPhonePool
import crow.agent.android.AndroidVaultStore
import crow.inject.App
import crow.inject.AppGraph
import crow.inject.Provides
import crow.inject.createGraph
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.backend.FalImageBackend
import crow.raven.backend.OpenRouterBackend
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.ConversationState
import crow.raven.conversation.TurnRunner
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.MediaRepository
import crow.raven.data.SecretApiKeyStore
import crow.raven.data.openChatStore
import crow.raven.models.ModelCatalog
import crow.raven.models.OpenRouterModelSource
import crow.raven.notify.RavenNotifications
import crow.raven.notify.RavenShortcuts
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.raven.safety.RavenNotificationAccess
import crow.raven.safety.ReactiveScopeStore
import crow.raven.safety.ReactiveVaultStore
import crow.raven.safety.SensitiveClipboard
import crow.raven.safety.loadAppIcon
import crow.raven.safety.appLabel
import crow.raven.safety.queryLauncherApps
import crow.raven.timers.RavenTimers
import crow.runtime.CrowApplication
import crow.runtime.ProcessHost
import crow.signals.effect
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.store.InMemoryBiometricSecretStore
import crow.store.ReactiveStore
import crow.system.SpecialAccess
import crow.system.assistant
import crow.system.permissions
import crow.ui.node.androidContext
import crow.ui.openUrl
import crow.ui.secrets
import java.io.File

/**
 * Raven's dependencies, one per process (APP-STRUCTURE.md §3, §7). Tests and previews build it with
 * fakes: `createGraph<RavenGraph>(TestProcessHost()) { replace<ReactiveStore>(…) }`.
 */
@AppGraph(inputs = [ProcessHost::class])
public interface RavenGraph {
    public val store: ReactiveStore
    public val settings: ChatSettings
    public val keys: ChatKeys
    public val connector: OpenRouterConnector
    public val images: ImageStore
    public val conversation: ConversationState
    public val models: ModelCatalog
    public val scopes: ScopeStore
    public val reactiveScopes: ReactiveScopeStore
    public val phonePool: AndroidPhonePool
    public val notificationAccess: RavenNotificationAccess
    public val assistantRelay: AndroidAssistantRelay
    public val vault: AndroidVaultStore
    public val reactiveVault: ReactiveVaultStore
    public val sensitiveClipboard: SensitiveClipboard
    public val ravens: Ravens
    public val ravenReplies: RavenReplies
    public val notifications: RavenNotifications
    public val shortcuts: RavenShortcuts
    public val timers: RavenTimers
}

/**
 * Builds the graph when the process starts (a window recreated later reuses it), ensures
 * [RavenReplies], its `AgentHost`, and [RavenNotifications] register background/notification
 * handlers and run `recoverOpenRuns()` even on cold background starts, saves pending writes
 * whenever the app goes to the background, and closes everything with the process.
 */
@CrowApplication
public fun createRavenGraph(process: ProcessHost): RavenGraph {
    val graph = createGraph<RavenGraph>(process)
    // Eagerly initialize RavenReplies + AgentHost, RavenTimers and RavenNotifications so Work,
    // alarm and notification action handlers register, and recoverOpenRuns() / rearmAll() run, on
    // cold background starts (RAVEN-R6.md §§1, 4, 5).
    graph.ravenReplies
    graph.timers
    graph.notifications
    graph.shortcuts
    graph.assistantRelay
    runWithOwner(process.owner) {
        effect({ process.isForeground.value }) { foreground, previous ->
            if (!foreground && previous == true) graph.store.flushDisk()
        }
        onCleanup { graph.close() }
    }
    return graph
}

/** Chat's files live in `files/raven/`; `crow.jsonc` keeps `media/` out of cloud backup. */
private fun chatDir(process: ProcessHost): File =
    File(checkNotNull(process.dataDir) { "Chat needs a data directory" }, "raven")

@Provides(App::class)
public fun chatStore(process: ProcessHost): ReactiveStore = openChatStore(chatDir(process))

@Provides(App::class)
public fun conversationRepository(store: ReactiveStore): ConversationRepository =
    ConversationRepository(store)

@Provides(App::class)
public fun chatSettings(store: ReactiveStore): ChatSettings = ChatSettings(store)

@Provides(App::class)
public fun imageStore(store: ReactiveStore, process: ProcessHost): ImageStore =
    ImageStore(MediaRepository(store), File(chatDir(process), "media"))

/** The keys live in the encrypted [crow.store.SecretStore], never in the plaintext store. */
@Provides(App::class)
public fun chatKeys(process: ProcessHost): ChatKeys =
    ChatKeys(
        openRouter = SecretApiKeyStore(process.secrets, OPENROUTER_KEY),
        fal = SecretApiKeyStore(process.secrets, FAL_KEY),
    )

/** Signs in to OpenRouter in the browser; it outlives the window the browser covers. */
@Provides(App::class)
public fun openRouterConnector(keys: ChatKeys, process: ProcessHost): OpenRouterConnector =
    OpenRouterConnector(keys.openRouter, process.owner.coroutineScope)

@Provides(App::class)
public fun chatBackends(): ChatBackends =
    ChatBackends(
        chat = OpenRouterBackend(),
        fakeChat = FakeBackend(),
        image = FalImageBackend(),
        fakeImage = FakeImageBackend(),
    )

/** Replies run on the process's scope: a reply keeps streaming while the window is recreated. */
@Provides(App::class)
public fun turnRunner(
    settings: ChatSettings,
    keys: ChatKeys,
    backends: ChatBackends,
    images: ImageStore,
    process: ProcessHost,
): TurnRunner = TurnRunner(settings, keys, backends, images, process.owner.coroutineScope)

/** The ravens are open files in `files/raven/ravens/` (`RAVEN.md` §3), backed up with the chats. */
@Provides(App::class)
public fun ravens(process: ProcessHost): Ravens =
    Ravens(AgentDirectory(File(chatDir(process), "ravens")))

/** Per-raven capability scopes in `files/raven/scopes.json` (`RAVEN-R7.md` §2). */
@Provides(App::class)
public fun scopeStore(process: ProcessHost, ravens: Ravens): ScopeStore =
    FileScopeStore(RavenScopes.file(process, ravens))

/** Reactive UI wrapper over [scopes] keeping all disk I/O off the UI thread (`RAVEN-R7.md` §§1–3). */
@Provides(App::class)
public fun reactiveScopeStore(
    scopes: ScopeStore,
    process: ProcessHost,
): ReactiveScopeStore =
    ReactiveScopeStore(delegate = scopes, scope = process.owner.coroutineScope)

/**
 * Encrypted vault under `noBackupFilesDir/crow-secret-vault/` on Android, or an in-memory-keyed store in
 * `TestProcessHost` (`RAVEN-R7.md` §§6, 8).
 */
@Provides(App::class)
public fun vaultStore(process: ProcessHost, ravens: Ravens): AndroidVaultStore {
    val ctx = runCatching { process.androidContext }.getOrNull()
    return if (ctx != null) {
        AndroidVaultStore(ctx)
    } else {
        AndroidVaultStore(
            dir = File(process.dataDir?.let { File(it, "raven") } ?: ravens.directory.root, "crow-secret-vault"),
            secretStore = InMemoryBiometricSecretStore(),
            fsync = false,
        )
    }
}

/** Reactive UI wrapper over [vault] keeping all crypto/disk I/O off the UI thread (`RAVEN-R7.md` §8). */
@Provides(App::class)
public fun reactiveVaultStore(
    vault: AndroidVaultStore,
    process: ProcessHost,
): ReactiveVaultStore =
    ReactiveVaultStore(delegate = vault, scope = process.owner.coroutineScope)

/** Process-scoped sensitive clipboard helper with API 33+ `EXTRA_IS_SENSITIVE` and 60s auto-clear. */
@Provides(App::class)
public fun sensitiveClipboard(process: ProcessHost): SensitiveClipboard =
    SensitiveClipboard(
        scope = process.owner.coroutineScope,
        isForeground = process.isForeground,
        owner = process.owner,
    )

/** Live OS runtime-permission and special-access pool for this process (`RAVEN-R8.md` §6.2). */
@Provides(App::class)
public fun phonePool(process: ProcessHost): AndroidPhonePool =
    AndroidPhonePool(
        process = process,
        extraGrants =
            mapOf(
                Capability.NotificationListener to
                    process.permissions.special(SpecialAccess.NotificationListener),
                Capability.ScreenContext to
                    process.permissions.special(SpecialAccess.AssistantRole),
            ),
    )

/**
 * Single-use in-memory screen-context relay (`RAVEN-R8.md` §4.2–4.3): configures the
 * `raven://assistant?token=<id>` handoff scheme, keeps [crow.system.Assistant.screenTextEnabled]
 * synced to [ChatSettings.includeScreenText] at startup and on every change, and applies the
 * active sensitive-content filter before buffering any snapshot.
 */
@Provides(App::class)
public fun assistantRelay(
    process: ProcessHost,
    settings: ChatSettings,
): AndroidAssistantRelay {
    val assistant = process.assistant
    assistant.deepLinkScheme = "raven"
    assistant.screenTextEnabled = settings.includeScreenText.peek()
    if (!process.owner.isDisposed) {
        runWithOwner(process.owner) {
            effect({ settings.includeScreenText.value }) { enabled, _ ->
                assistant.screenTextEnabled = enabled
            }
        }
    }
    return AndroidAssistantRelay(
        process = process,
        filterMode = settings::sensitiveFilterMode,
    )
}

/**
 * Process-scoped notification ring buffer (`noBackupFilesDir/crow-notifications/recent.json`) and
 * per-app allow-list (`files/raven/notification_apps.json`) (`RAVEN-R8.md` §3).
 */
@Provides(App::class)
public fun notificationAccess(
    process: ProcessHost,
    ravens: Ravens,
    settings: ChatSettings,
): RavenNotificationAccess {
    val context = runCatching { process.androidContext }.getOrNull()
    val dir = process.dataDir?.let { File(it, "raven") } ?: ravens.directory.root
    val store =
        context?.let { ctx ->
            AndroidNotificationStore(
                context = ctx,
                process = process,
                allowListFile = File(dir, "notification_apps.json"),
                filterMode = settings::sensitiveFilterMode,
            )
        }
    return RavenNotificationAccess(
        store = store,
        backend = store?.let(::AndroidNotificationBackend),
        installedAppsLoader = context?.let { ctx -> { queryLauncherApps(ctx) } } ?: { emptyList() },
        iconLoader = { name -> context?.let { loadAppIcon(it, name) } },
    )
}

/** A raven's replies run on `crow-agent-android`'s `AgentHost` at process scope. */
@Provides(App::class)
public fun ravenReplies(
    process: ProcessHost,
    ravens: Ravens,
    reactiveScopes: ReactiveScopeStore,
    phonePool: AndroidPhonePool,
    notificationAccess: RavenNotificationAccess,
    reactiveVault: ReactiveVaultStore,
    repository: ConversationRepository,
    store: ReactiveStore,
    settings: ChatSettings,
    keys: ChatKeys,
    backends: ChatBackends,
    images: ImageStore,
    models: ModelCatalog,
): RavenReplies {
    val androidContext = runCatching { process.androidContext }.getOrNull()
    return RavenReplies(
        process = process,
        ravens = ravens,
        repository = repository,
        store = store,
        settings = settings,
        keys = keys,
        backends = backends,
        images = images,
        scopeStore = reactiveScopes,
        phonePool = { phonePool.state.peek() },
        vaultStore = reactiveVault,
        intents =
            androidContext?.let { context ->
                AndroidIntentExecutor(context, isForegroundNow = { process.isForeground.peek() })
            },
        phonePoolState = phonePool.state,
        appName = { name -> androidContext?.let { appLabel(it, name) } },
        location =
            androidContext?.let { context ->
                AndroidLocationBackend(context, isForegroundNow = { process.isForeground.peek() })
            },
        contacts = androidContext?.let { context -> AndroidContactsBackend(context) },
        calendar = androidContext?.let { context -> AndroidCalendarBackend(context) },
        notificationBackend = notificationAccess.backend,
        seesPictures = models::seesPictures,
    )
}

/** Process-scoped timer scheduler sharing [RavenReplies]'s `AgentHost` and `FileTimerStore`. */
@Provides(App::class)
public fun ravenTimers(
    process: ProcessHost,
    ravenReplies: RavenReplies,
): RavenTimers =
    RavenTimers(
        process = process,
        store = ravenReplies.timerStore,
        host = ravenReplies.host,
        scope = process.owner.coroutineScope,
    )

/** A raven's conversation replies through [RavenReplies]; a chat from before ravens, [TurnRunner]. */
@Provides(App::class)
public fun conversationState(
    process: ProcessHost,
    repository: ConversationRepository,
    runner: TurnRunner,
    ravenReplies: RavenReplies,
): ConversationState {
    val androidContext = runCatching { process.androidContext }.getOrNull()
    return ConversationState(
        repository,
        runner,
        ravenReplies,
        isRavenConversation = { Ravens.ravenIdOf(it) != null },
        // A card's link opens in the browser; a card only ever offers https:// (`RAVEN-R10.md` §5).
        openUrl = { url -> androidContext?.openUrl(url) },
        cardScope = process.owner.coroutineScope,
    )
}

/** Outbox (`files/raven/outbox.json`) and Android notification channels/actions (`RAVEN-R6.md` §5). */
@Provides(App::class)
public fun ravenNotifications(
    process: ProcessHost,
    ravens: Ravens,
    ravenReplies: RavenReplies,
    conversation: ConversationState,
    store: ReactiveStore,
    settings: ChatSettings,
): RavenNotifications =
    RavenNotifications(
        process = process,
        outboxFile = File(process.dataDir?.let { File(it, "raven") } ?: ravens.directory.root, "outbox.json"),
        ravens = ravens,
        ravenReplies = ravenReplies,
        conversation = conversation,
        store = store,
        settings = settings,
    )

/** Process-scoped conversation shortcut sync for active ravens (`SHORTCUTS.md` §6). */
@Provides(App::class)
public fun ravenShortcuts(
    process: ProcessHost,
    ravens: Ravens,
    conversation: ConversationState,
): RavenShortcuts =
    RavenShortcuts(
        process = process,
        ravens = ravens,
        conversation = conversation,
    )

/**
 * The model list refreshes on the process's scope: leaving the picker doesn't drop a fetch halfway.
 */
@Provides(App::class)
public fun modelCatalog(store: ReactiveStore, process: ProcessHost): ModelCatalog =
    ModelCatalog(store, OpenRouterModelSource(), process.owner.coroutineScope)

/** SecretStore names of the bring-your-own keys. */
private const val OPENROUTER_KEY = "openrouter.apiKey"
private const val FAL_KEY = "fal.apiKey"
