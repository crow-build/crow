package crow.agent.android

import android.content.Context
import crow.agent.AgentClock
import crow.agent.CapturedNotification
import crow.agent.HiddenItem
import crow.agent.HiddenItemKind
import crow.agent.NotificationListOutcome
import crow.agent.NotificationMessage
import crow.agent.NotificationMetadata
import crow.agent.NotificationTools
import crow.agent.SensitiveContentFilter
import crow.agent.SensitiveFilterMode
import crow.agent.SystemAgentClock
import crow.runtime.ProcessHost
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.signals.Disposable
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Read
import crow.signals.Signal
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.runWithOwner
import crow.system.NotificationListener
import crow.system.PostedNotification
import crow.system.notificationListener
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Durable, pre-redacted notification ring buffer and per-app allow-list for Android
 * (`RAVEN-R8.md` §§3.2–3.3, decisions 4–6).
 *
 * Guarantees enforced by construction:
 * - **Default empty allow-list:** Only packages explicitly listed in [allowListFile] (for example
 *   `files/raven/notification_apps.json`) are captured. Turning on Android Notification Access
 *   alone exposes zero notifications.
 * - **Hard-excluded packages:** The host app itself (`context.packageName`) and core Android
 *   system / lock-screen / biometric / keychain packages ([HARD_EXCLUDED_PACKAGES]) can never be
 *   allow-listed, even if edited manually on disk.
 * - **Pre-write redaction:** [SensitiveContentFilter] runs on every notification's `appLabel`,
 *   `title`, `text`, and `messages` **before** storing in memory or writing [recentFile]
 *   (`noBackupFilesDir/crow-notifications/recent.json`), so matched plaintext never touches disk
 *   unless [filterMode] is [SensitiveFilterMode.Off] (the person turned hiding off).
 * - **Bounded retention:** Keeps at most [MAX_ENTRIES] (100) notifications and drops any entry
 *   older than [RETENTION_MILLIS] (24 hours) on both writes and reads.
 * - **Atomic persistence & off-main-thread I/O:** Every file read and write runs on [io] using a
 *   synced temporary file + atomic move so process kills never leave half-written JSON.
 * - **Owner-scoped subscriptions:** Subscribes to [NotificationListener.onPosted],
 *   [NotificationListener.onRemoved], and [NotificationListener.connected] under [owner] with zero
 *   leaked listeners or signal subscribers on [close] or owner disposal. Revoking notification
 *   access (`connected: true -> false`, or already off when the store starts, since access may
 *   have been revoked while the process was dead), removing an app from the allow-list, or
 *   calling [clearRecent] immediately wipes matching entries from memory and disk.
 *
 * @param context Any context; the application context is used.
 * @param listener [NotificationListener] supplying posted/removed events and active shade state.
 * @param owner Reactive [Owner] governing subscription lifetime.
 * @param allowListFile Path to the per-app allow-list JSON file (chosen by the host app, e.g.
 *   `files/raven/notification_apps.json`).
 * @param recentFile Path to the redacted ring buffer JSON file; defaults to
 *   `noBackupFilesDir/crow-notifications/recent.json`.
 * @param clock Clock used for 24-hour retention pruning.
 * @param io Background dispatcher for all disk reads and writes.
 * @param filterMode Live [SensitiveFilterMode] supplier; defaults to
 *   [SensitiveFilterMode.ExternalOnly].
 */
@OptIn(DelicateCoroutinesApi::class)
public class AndroidNotificationStore(
    context: Context,
    internal val listener: NotificationListener,
    owner: Owner,
    public val allowListFile: File,
    public val recentFile: File = defaultRecentFile(context),
    private val clock: AgentClock = SystemAgentClock,
    private val io: CoroutineContext = Dispatchers.IO,
    private val filterMode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
) : AutoCloseable {
    /** Creates an [AndroidNotificationStore] bound to [process]'s listener and lifecycle owner. */
    public constructor(
        context: Context,
        process: ProcessHost,
        allowListFile: File,
        recentFile: File = defaultRecentFile(context),
        clock: AgentClock = SystemAgentClock,
        io: CoroutineContext = Dispatchers.IO,
        filterMode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
    ) : this(
        context = context,
        listener = process.notificationListener,
        owner = process.owner,
        allowListFile = allowListFile,
        recentFile = recentFile,
        clock = clock,
        io = io,
        filterMode = filterMode,
    )

    internal data class StoredRecord(
        val id: String,
        val seq: Long,
        val key: String,
        val packageName: String,
        val appLabel: String,
        val postedAtMillis: Long,
        val category: String?,
        val canReply: Boolean,
        val title: String,
        val text: String,
        val messages: List<NotificationMessage>,
        val hiddenItems: List<HiddenItem>,
    )

    internal sealed interface ReplyTarget {
        data class Ready(val key: String) : ReplyTarget
        data object NotActive : ReplyTarget
        data object NoReplyAction : ReplyTarget
        data object NotAllowed : ReplyTarget
    }

    private val app: Context = context.applicationContext ?: context
    private val selfPackage: String = app.packageName.orEmpty().trim()
    private val uiScope: CoroutineScope = owner.coroutineScope
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob() + io)

    private val mutex = Mutex()
    private val queueLock = Any()
    private var tail: Job? = null

    @Volatile private var closed: Boolean = owner.isDisposed
    @Volatile private var loaded: Boolean = false
    @Volatile private var cachedAllowed: Set<String> = emptySet()

    // Protected by [mutex] on [io].
    private val allowedSet = LinkedHashSet<String>()
    private val records = ArrayList<StoredRecord>()
    private val activeKeyToId = HashMap<String, String>()
    private var nextSeq: Long = 1L

    private val allowedSignal: Signal<Set<String>> =
        externalSignal(
            initial = emptySet(),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private val recentCountSignal: Signal<Int> =
        externalSignal(
            initial = 0,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private var unsubPosted: (() -> Unit)? = null
    private var unsubRemoved: (() -> Unit)? = null
    private var connectedDisposable: Disposable? = null

    /**
     * Reactive set of currently allow-listed package names (never includes hard-excluded packages).
     * Starts empty until the initial off-thread load completes.
     */
    public val allowedPackages: Read<Set<String>>
        get() = allowedSignal

    /** Reactive count of notifications currently retained in the 24-hour ring buffer. */
    public val recentCount: Read<Int>
        get() = recentCountSignal

    init {
        if (!owner.isDisposed) {
            runWithOwner(owner) {
                unsubPosted = listener.onPosted(::handlePosted)
                unsubRemoved = listener.onRemoved(::handleRemoved)
                connectedDisposable =
                    renderEffect(track = { listener.connected.value }) { connected, prev ->
                        if (closed) return@renderEffect
                        if (prev == true && !connected) {
                            enqueueWork {
                                mutex.withLock {
                                    ensureLoadedLocked()
                                    clearRecentLocked()
                                }
                            }
                        } else if (connected && prev == false) {
                            val activeNow = listener.active()
                            enqueueWork {
                                mutex.withLock {
                                    ensureLoadedLocked()
                                    ingestBatchLocked(activeNow)
                                }
                            }
                        }
                    }
                onCleanup { close() }
            }
            // Kick off initial off-thread load (+ initial active snapshot if already connected).
            // Access revoked while the process was dead leaves no true -> false edge to observe,
            // so a store that starts without access wipes what an earlier process kept.
            val connectedAtStart = listener.connected.peek()
            val initialActive = if (connectedAtStart) listener.active() else emptyList()
            enqueueWork {
                mutex.withLock {
                    ensureLoadedLocked()
                    if (!connectedAtStart && records.isNotEmpty()) {
                        clearRecentLocked()
                    }
                    if (initialActive.isNotEmpty()) {
                        ingestBatchLocked(initialActive)
                    }
                }
            }
        }
    }

    /**
     * Returns `true` if [packageName] is unconditionally excluded and may never be allow-listed
     * (this app itself plus core Android system, lock-screen, biometric, and keychain packages).
     */
    public fun isHardExcluded(packageName: String): Boolean {
        val clean = packageName.trim()
        return clean.isEmpty() || clean == selfPackage || clean in HARD_EXCLUDED_PACKAGES
    }

    /**
     * Adds or removes [packageName] on the per-app allow-list and persists [allowListFile]
     * atomically on [io].
     *
     * Adding a hard-excluded package is a safe no-op returning `false`. When a package becomes
     * newly allowed while [NotificationListener.connected] is `true`, any currently active
     * notifications for that package are ingested immediately through the same filtering,
     * pre-write redaction, and retention rules as connect-time ingest. Removing a package
     * immediately wipes all of its retained entries from memory and [recentFile] (`RAVEN-R8.md`
     * §3.3).
     *
     * @return `true` if [packageName] is allowed after this call, `false` otherwise.
     */
    public suspend fun setAllowed(packageName: String, allowed: Boolean): Boolean {
        val clean = packageName.trim()
        if (allowed && isHardExcluded(clean)) return false
        awaitPendingWork()
        val activeSnapshot =
            if (allowed && listener.connected.peek()) listener.active() else emptyList()
        return withContext(io) {
            mutex.withLock {
                ensureLoadedLocked()
                if (allowed) {
                    val newlyAllowed = clean !in allowedSet
                    commitAllowListLocked(allowedSet + clean)
                    if (newlyAllowed && activeSnapshot.isNotEmpty()) {
                        ingestBatchLocked(activeSnapshot.filter { it.packageName.trim() == clean })
                    }
                    true
                } else {
                    commitAllowListLocked(allowedSet - clean)
                    val hadEntries = records.removeAll { it.packageName == clean }
                    if (hadEntries) {
                        rebuildActiveKeyIndexLocked()
                        persistRecentLocked()
                    }
                    false
                }
            }
        }
    }

    /**
     * Replaces the entire per-app allow-list with [packages] (stripping any hard-excluded packages),
     * persists [allowListFile] atomically on [io], immediately wipes retained notifications from
     * any package no longer allowed, and—when [NotificationListener.connected] is `true`—ingests
     * currently active notifications for any newly allowed packages through the same filtering,
     * pre-write redaction, and retention rules as connect-time ingest.
     */
    public suspend fun setAllowedPackages(packages: Set<String>): Set<String> {
        val sanitized = packages.mapNotNullTo(LinkedHashSet()) { raw ->
            val clean = raw.trim()
            if (isHardExcluded(clean)) null else clean
        }
        awaitPendingWork()
        val activeSnapshot =
            if (sanitized.isNotEmpty() && listener.connected.peek()) listener.active() else emptyList()
        return withContext(io) {
            mutex.withLock {
                ensureLoadedLocked()
                val added = sanitized - allowedSet
                commitAllowListLocked(sanitized)
                val removedEntries = records.removeAll { it.packageName !in allowedSet }
                if (removedEntries) {
                    rebuildActiveKeyIndexLocked()
                }
                val ingested =
                    if (added.isNotEmpty() && activeSnapshot.isNotEmpty()) {
                        ingestBatchLocked(activeSnapshot.filter { it.packageName.trim() in added })
                    } else {
                        false
                    }
                if (removedEntries && !ingested) {
                    persistRecentLocked()
                }
                allowedSet.toSet()
            }
        }
    }

    /** Returns an immutable snapshot of currently allow-listed package names after off-thread load. */
    public suspend fun allowedPackagesSnapshot(): Set<String> {
        awaitPendingWork()
        return withContext(io) {
            mutex.withLock {
                ensureLoadedLocked()
                allowedSet.toSet()
            }
        }
    }

    /**
     * Lists retained notifications matching optional [appFilter] and [sinceMillis], newest first,
     * capped at [limit]. Prunes entries older than 24 hours on [io].
     */
    public suspend fun list(
        appFilter: String? = null,
        sinceMillis: Long? = null,
        limit: Int = NotificationTools.DEFAULT_LIST_LIMIT,
    ): List<NotificationMetadata> =
        when (val outcome = listOutcome(appFilter, sinceMillis, limit)) {
            is NotificationListOutcome.Found -> outcome.notifications
            else -> emptyList()
        }

    internal suspend fun listOutcome(
        appFilter: String? = null,
        sinceMillis: Long? = null,
        limit: Int = NotificationTools.DEFAULT_LIST_LIMIT,
    ): NotificationListOutcome {
        awaitPendingWork()
        val liveReplyKeys = activeReplyKeysSnapshot()
        val cap = limit.coerceIn(1, NotificationTools.MAX_LIST_LIMIT)
        val needle = appFilter?.trim()?.takeIf { it.isNotEmpty() }
        return withContext(io) {
            mutex.withLock {
                ensureLoadedLocked()
                if (pruneLocked()) {
                    persistRecentLocked()
                }
                if (allowedSet.isEmpty()) {
                    return@withLock NotificationListOutcome.NoAppsAllowed
                }
                val items =
                    records
                        .asSequence()
                        .filter { rec -> rec.packageName in allowedSet && !isHardExcluded(rec.packageName) }
                        .filter { rec ->
                            needle == null ||
                                rec.packageName.contains(needle, ignoreCase = true) ||
                                rec.appLabel.contains(needle, ignoreCase = true)
                        }
                        .filter { rec -> sinceMillis == null || rec.postedAtMillis >= sinceMillis }
                        .take(cap)
                        .map { rec -> rec.toMetadata(liveReplyKeys) }
                        .toList()
                NotificationListOutcome.Found(items)
            }
        }
    }

    /**
     * Reads full captured notifications for [ids] in request order, omitting unknown, expired, or
     * disallowed IDs. Prunes entries older than 24 hours on [io].
     */
    public suspend fun read(ids: List<String>): List<CapturedNotification> {
        if (ids.isEmpty()) return emptyList()
        awaitPendingWork()
        val liveReplyKeys = activeReplyKeysSnapshot()
        return withContext(io) {
            mutex.withLock {
                ensureLoadedLocked()
                if (pruneLocked()) {
                    persistRecentLocked()
                }
                val byId = records.associateBy { it.id }
                ids.distinct().mapNotNull { id ->
                    val rec = byId[id] ?: return@mapNotNull null
                    if (rec.packageName !in allowedSet || isHardExcluded(rec.packageName)) {
                        return@mapNotNull null
                    }
                    rec.toCaptured(liveReplyKeys)
                }
            }
        }
    }

    /**
     * Immediately clears every retained notification from memory and [recentFile] on [io]
     * (`RAVEN-R8.md` §3.3). Preserves the allow-list and monotonic ID counter.
     */
    public suspend fun clearRecent() {
        awaitPendingWork()
        withContext(io) {
            mutex.withLock {
                ensureLoadedLocked()
                clearRecentLocked()
            }
        }
    }

    /**
     * Suspends until all background `onPosted`, `onRemoved`, and initial-load disk operations
     * queued before this call have finished on [io].
     */
    public suspend fun awaitPendingWrites() {
        awaitPendingWork()
    }

    internal suspend fun resolveReplyTarget(id: String): ReplyTarget {
        awaitPendingWork()
        val activeMap = listener.active().associateBy { it.key }
        return withContext(io) {
            mutex.withLock {
                ensureLoadedLocked()
                if (pruneLocked()) {
                    persistRecentLocked()
                }
                val rec = records.firstOrNull { it.id == id } ?: return@withLock ReplyTarget.NotActive
                if (isHardExcluded(rec.packageName) || rec.packageName !in allowedSet) {
                    return@withLock ReplyTarget.NotAllowed
                }
                val live = activeMap[rec.key] ?: return@withLock ReplyTarget.NotActive
                if (live.packageName != rec.packageName || live.isOngoing) {
                    return@withLock ReplyTarget.NotActive
                }
                if (!live.canReply) {
                    return@withLock ReplyTarget.NoReplyAction
                }
                ReplyTarget.Ready(rec.key)
            }
        }
    }

    /** Unsubscribes from [NotificationListener] and releases signal observers; idempotent. */
    override fun close() {
        if (closed) return
        closed = true
        unsubPosted?.invoke()
        unsubPosted = null
        unsubRemoved?.invoke()
        unsubRemoved = null
        connectedDisposable?.dispose()
        connectedDisposable = null
        workScope.cancel()
    }

    // --- listener callbacks (main thread, O(1), zero disk I/O) --------------------------------

    private fun handlePosted(posted: PostedNotification) {
        if (closed) return
        if (posted.isOngoing || isHardExcluded(posted.packageName)) return
        if (loaded && posted.packageName !in cachedAllowed) return
        enqueueWork {
            mutex.withLock {
                ensureLoadedLocked()
                if (ingestOneLocked(posted)) {
                    pruneLocked()
                    persistRecentLocked()
                }
            }
        }
    }

    private fun handleRemoved(key: String) {
        if (closed) return
        enqueueWork {
            mutex.withLock {
                ensureLoadedLocked()
                val existingId = activeKeyToId.remove(key)
                val idx =
                    if (existingId != null) records.indexOfFirst { it.id == existingId }
                    else records.indexOfFirst { it.key == key && it.canReply }
                if (idx >= 0 && records[idx].canReply) {
                    records[idx] = records[idx].copy(canReply = false)
                    persistRecentLocked()
                }
            }
        }
    }

    private fun enqueueWork(block: suspend () -> Unit) {
        if (closed) return
        synchronized(queueLock) {
            if (closed) return
            val prev = tail
            val job =
                workScope.launch(start = CoroutineStart.ATOMIC) {
                    try {
                        withContext(NonCancellable) { prev?.join() }
                        if (closed) return@launch
                        block()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // Best-effort background persistence; never crashes the main binder thread.
                    }
                }
            tail = job
        }
    }

    private suspend fun awaitPendingWork() {
        val currentTail = synchronized(queueLock) { tail }
        currentTail?.join()
    }

    // --- locked state & disk persistence (always invoked under [mutex] on [io]) ---------------

    private fun ensureLoadedLocked() {
        if (loaded) return
        loadAllowListLocked()
        loadRecentLocked()
        loaded = true
        val pruned = pruneLocked()
        if (pruned) {
            persistRecentLocked()
        } else {
            publishSignalsLocked()
        }
    }

    private fun ingestBatchLocked(notifications: List<PostedNotification>): Boolean {
        var changed = false
        for (posted in notifications) {
            if (ingestOneLocked(posted)) {
                changed = true
            }
        }
        if (changed) {
            pruneLocked()
            persistRecentLocked()
        }
        return changed
    }

    private fun ingestOneLocked(posted: PostedNotification): Boolean {
        if (posted.isOngoing) return false
        val pkg = posted.packageName.trim()
        if (isHardExcluded(pkg) || pkg !in allowedSet) return false

        val now = clock.nowMillis()
        if (now - posted.postedAtMillis > RETENTION_MILLIS) return false

        val cappedLabel = NotificationTools.capAppLabel(posted.appLabel.ifBlank { pkg })
        val filterSource = "${crow.agent.TaintSources.PREFIX_NOTIFICATION}$pkg $cappedLabel"
        val mode = filterMode()
        val hidden = ArrayList<HiddenItem>()

        val labelRes = SensitiveContentFilter.filter(cappedLabel, source = filterSource, mode = mode)
        hidden += labelRes.hiddenItems

        val titleRes =
            SensitiveContentFilter.filter(
                posted.title.take(NotificationTools.MAX_TITLE_LENGTH),
                source = filterSource,
                mode = mode,
            )
        hidden += titleRes.hiddenItems

        val textRes =
            SensitiveContentFilter.filter(
                posted.text.take(NotificationTools.MAX_TEXT_LENGTH),
                source = filterSource,
                mode = mode,
            )
        hidden += textRes.hiddenItems

        val messages =
            posted.messages.takeLast(NotificationTools.MAX_MESSAGE_LINES).map { line ->
                val safeSender =
                    line.sender?.take(NotificationTools.MAX_SENDER_LENGTH)?.let { s ->
                        SensitiveContentFilter.filter(s, source = filterSource, mode = mode).also {
                            hidden += it.hiddenItems
                        }.text
                    }
                val bodyRes =
                    SensitiveContentFilter.filter(
                        line.text.take(NotificationTools.MAX_TEXT_LENGTH),
                        source = filterSource,
                        mode = mode,
                    )
                hidden += bodyRes.hiddenItems
                NotificationMessage(
                    sender = safeSender,
                    text = bodyRes.text,
                    timestampMillis = line.timestampMillis,
                )
            }

        val mergedHidden = SensitiveContentFilter.mergeHiddenItems(hidden)
        val existingId = activeKeyToId[posted.key]
        val existingIdx = if (existingId != null) records.indexOfFirst { it.id == existingId } else -1

        val record =
            if (existingIdx >= 0) {
                val prev = records.removeAt(existingIdx)
                StoredRecord(
                    id = prev.id,
                    seq = nextSeq++,
                    key = posted.key,
                    packageName = pkg,
                    appLabel = labelRes.text,
                    postedAtMillis = posted.postedAtMillis,
                    category = posted.category?.trim()?.takeIf { it.isNotEmpty() },
                    canReply = posted.canReply,
                    title = titleRes.text,
                    text = textRes.text,
                    messages = messages,
                    hiddenItems = mergedHidden,
                )
            } else {
                val seq = nextSeq++
                val id = "n_$seq"
                StoredRecord(
                    id = id,
                    seq = seq,
                    key = posted.key,
                    packageName = pkg,
                    appLabel = labelRes.text,
                    postedAtMillis = posted.postedAtMillis,
                    category = posted.category?.trim()?.takeIf { it.isNotEmpty() },
                    canReply = posted.canReply,
                    title = titleRes.text,
                    text = textRes.text,
                    messages = messages,
                    hiddenItems = mergedHidden,
                )
            }

        records += record
        activeKeyToId[record.key] = record.id
        sortRecordsLocked()
        return true
    }

    private fun clearRecentLocked() {
        records.clear()
        activeKeyToId.clear()
        persistRecentLocked()
    }

    /**
     * Drops entries that are expired (> 24 h), disallowed, hard-excluded, or past [MAX_ENTRIES].
     * Returns `true` if any entry was removed.
     */
    private fun pruneLocked(): Boolean {
        val now = clock.nowMillis()
        val beforeSize = records.size
        records.removeAll { rec ->
            isHardExcluded(rec.packageName) ||
                rec.packageName !in allowedSet ||
                (now - rec.postedAtMillis > RETENTION_MILLIS)
        }
        sortRecordsLocked()
        if (records.size > MAX_ENTRIES) {
            records.subList(MAX_ENTRIES, records.size).clear()
        }
        val changed = records.size != beforeSize
        if (changed) {
            rebuildActiveKeyIndexLocked()
        }
        return changed
    }

    private fun sortRecordsLocked() {
        records.sortWith(
            compareByDescending<StoredRecord> { it.postedAtMillis }
                .thenByDescending { it.seq }
        )
    }

    private fun rebuildActiveKeyIndexLocked() {
        val validIds = records.mapTo(HashSet()) { it.id }
        activeKeyToId.entries.removeAll { (_, id) -> id !in validIds }
    }

    private fun loadAllowListLocked() {
        allowedSet.clear()
        val text = readTextOrEmpty(allowListFile)
        if (text.isBlank()) {
            cachedAllowed = emptySet()
            return
        }
        val root = (JsonParser.parse(text) as? ParseResult.Success)?.value as? JsonValue.Obj
        val pkgs = root?.fields?.get("packages") as? JsonValue.Arr
        if (pkgs == null) {
            cachedAllowed = emptySet()
            return
        }
        for (el in pkgs.elements) {
            val pkg = (el as? JsonValue.Str)?.value?.trim() ?: continue
            if (!isHardExcluded(pkg)) {
                allowedSet += pkg
            }
        }
        cachedAllowed = allowedSet.toSet()
    }

    /**
     * Makes [next] the allow-list. The file is written first and memory changes only after the
     * write succeeds, so a failed write (disk full) leaves memory, disk, and the published signal
     * all on the old list instead of capturing from an app the screen shows as off.
     */
    private fun commitAllowListLocked(next: Set<String>) {
        if (next == allowedSet) return
        val root =
            JsonValue.Obj(
                linkedMapOf(
                    "version" to JsonValue.Number(FORMAT_VERSION.toString()),
                    "packages" to JsonValue.Arr(next.sorted().map { JsonValue.Str(it) }),
                )
            )
        writeAtomically(allowListFile, root.toJsonString())
        allowedSet.clear()
        allowedSet.addAll(next)
        publishSignalsLocked()
    }

    private fun loadRecentLocked() {
        records.clear()
        activeKeyToId.clear()
        val text = readTextOrEmpty(recentFile)
        if (text.isBlank()) return
        val root = (JsonParser.parse(text) as? ParseResult.Success)?.value as? JsonValue.Obj ?: return
        val persistedNext = (root.fields["nextSeq"] as? JsonValue.Number)?.asLongOrNull()
        if (persistedNext != null && persistedNext > nextSeq) {
            nextSeq = persistedNext
        }
        val entries = root.fields["entries"] as? JsonValue.Arr ?: return
        for (el in entries.elements) {
            val obj = el as? JsonValue.Obj ?: continue
            val rec = decodeRecord(obj) ?: continue
            records += rec
            if (rec.seq >= nextSeq) {
                nextSeq = rec.seq + 1L
            }
            if (rec.canReply) {
                activeKeyToId[rec.key] = rec.id
            }
        }
        sortRecordsLocked()
    }

    private fun persistRecentLocked() {
        val encoded = records.map(::encodeRecord)
        val root =
            JsonValue.Obj(
                linkedMapOf(
                    "version" to JsonValue.Number(FORMAT_VERSION.toString()),
                    "nextSeq" to JsonValue.Number(nextSeq.toString()),
                    "entries" to JsonValue.Arr(encoded),
                )
            )
        writeAtomically(recentFile, root.toJsonString())
        publishSignalsLocked()
    }

    private fun publishSignalsLocked() {
        val allowedSnapshot = allowedSet.toSet()
        val countSnapshot = records.size
        cachedAllowed = allowedSnapshot
        if (!closed) {
            uiScope.launch {
                if (allowedSignal.peek() != allowedSnapshot) {
                    allowedSignal.value = allowedSnapshot
                }
                if (recentCountSignal.peek() != countSnapshot) {
                    recentCountSignal.value = countSnapshot
                }
            }
        }
    }

    private fun activeReplyKeysSnapshot(): Set<String> =
        listener.active().mapNotNullTo(HashSet()) { if (it.canReply && !it.isOngoing) it.key else null }

    private fun StoredRecord.toMetadata(liveReplyKeys: Set<String>): NotificationMetadata =
        NotificationMetadata(
            id = id,
            packageName = packageName,
            appLabel = appLabel,
            postedAtMillis = postedAtMillis,
            category = category,
            canReply = canReply && key in liveReplyKeys,
        )

    private fun StoredRecord.toCaptured(liveReplyKeys: Set<String>): CapturedNotification =
        CapturedNotification(
            metadata = toMetadata(liveReplyKeys),
            title = title,
            text = text,
            messages = messages,
            hiddenItems = hiddenItems,
        )

    private fun encodeRecord(rec: StoredRecord): JsonValue.Obj {
        val fields = linkedMapOf<String, JsonValue>(
            "id" to JsonValue.Str(rec.id),
            "seq" to JsonValue.Number(rec.seq.toString()),
            "key" to JsonValue.Str(rec.key),
            "packageName" to JsonValue.Str(rec.packageName),
            "appLabel" to JsonValue.Str(rec.appLabel),
            "postedAtMillis" to JsonValue.Number(rec.postedAtMillis.toString()),
            "canReply" to JsonValue.Bool(rec.canReply),
            "title" to JsonValue.Str(rec.title),
            "text" to JsonValue.Str(rec.text),
            "messages" to
                JsonValue.Arr(
                    rec.messages.map { m ->
                        val mf = linkedMapOf<String, JsonValue>(
                            "text" to JsonValue.Str(m.text),
                            "timestampMillis" to JsonValue.Number(m.timestampMillis.toString()),
                        )
                        m.sender?.let { mf["sender"] = JsonValue.Str(it) }
                        JsonValue.Obj(mf)
                    }
                ),
            "hiddenItems" to
                JsonValue.Arr(
                    rec.hiddenItems.map { h ->
                        JsonValue.Obj(
                            linkedMapOf(
                                "kind" to JsonValue.Str(h.kind.name),
                                "count" to JsonValue.Number(h.count.toString()),
                            )
                        )
                    }
                ),
        )
        rec.category?.let { fields["category"] = JsonValue.Str(it) }
        return JsonValue.Obj(fields)
    }

    private fun decodeRecord(obj: JsonValue.Obj): StoredRecord? {
        val id = (obj.fields["id"] as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() } ?: return null
        val seq = (obj.fields["seq"] as? JsonValue.Number)?.asLongOrNull() ?: return null
        val key = (obj.fields["key"] as? JsonValue.Str)?.value ?: return null
        val pkg = (obj.fields["packageName"] as? JsonValue.Str)?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val label = (obj.fields["appLabel"] as? JsonValue.Str)?.value ?: pkg
        val postedAt = (obj.fields["postedAtMillis"] as? JsonValue.Number)?.asLongOrNull() ?: return null
        val category = (obj.fields["category"] as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() }
        val canReply = (obj.fields["canReply"] as? JsonValue.Bool)?.value ?: false
        val title = (obj.fields["title"] as? JsonValue.Str)?.value.orEmpty()
        val text = (obj.fields["text"] as? JsonValue.Str)?.value.orEmpty()
        val messages =
            (obj.fields["messages"] as? JsonValue.Arr)?.elements?.mapNotNull { el ->
                val mo = el as? JsonValue.Obj ?: return@mapNotNull null
                val body = (mo.fields["text"] as? JsonValue.Str)?.value ?: return@mapNotNull null
                val ts = (mo.fields["timestampMillis"] as? JsonValue.Number)?.asLongOrNull() ?: 0L
                val sender = (mo.fields["sender"] as? JsonValue.Str)?.value
                NotificationMessage(sender = sender, text = body, timestampMillis = ts)
            }.orEmpty()
        val hidden =
            (obj.fields["hiddenItems"] as? JsonValue.Arr)?.elements?.mapNotNull { el ->
                val ho = el as? JsonValue.Obj ?: return@mapNotNull null
                val kindName = (ho.fields["kind"] as? JsonValue.Str)?.value ?: return@mapNotNull null
                val kind = HiddenItemKind.entries.firstOrNull { it.name == kindName } ?: return@mapNotNull null
                val count = (ho.fields["count"] as? JsonValue.Number)?.asIntOrNull() ?: return@mapNotNull null
                if (count > 0) HiddenItem(kind, count) else null
            }.orEmpty()
        return StoredRecord(
            id = id,
            seq = seq,
            key = key,
            packageName = pkg,
            appLabel = NotificationTools.capAppLabel(label),
            postedAtMillis = postedAt,
            category = category,
            canReply = canReply,
            title = title,
            text = text,
            messages = messages,
            hiddenItems = hidden,
        )
    }

    public companion object {
        /** Maximum number of notifications retained in [recentFile] (`RAVEN-R8.md` §3.3). */
        public const val MAX_ENTRIES: Int = 100

        /** Maximum retention age in milliseconds (24 hours, `RAVEN-R8.md` §3.3). */
        public const val RETENTION_MILLIS: Long = 24L * 60L * 60L * 1_000L

        /**
         * System, lock-screen, biometric, and keychain packages that can never be allow-listed
         * (`RAVEN-R8.md` §3.2). The host app's own package is also excluded dynamically.
         */
        public val HARD_EXCLUDED_PACKAGES: Set<String> =
            setOf(
                "android",
                "com.android.systemui",
                "com.android.settings",
                "com.android.phone",
                "com.android.server.telecom",
                "com.android.keychain",
                "com.android.keyguard",
                "com.android.biometric",
                "com.android.server.biometrics",
                "com.android.credentialmanager",
            )

        private const val FORMAT_VERSION: Int = 1

        /** Default ring-buffer path under `noBackupFilesDir/crow-notifications/recent.json`. */
        public fun defaultRecentFile(context: Context): File {
            val app = context.applicationContext ?: context
            return File(File(app.noBackupFilesDir, "crow-notifications"), "recent.json")
        }

        private fun readTextOrEmpty(file: File): String =
            try {
                if (file.isFile) file.readText() else ""
            } catch (_: java.io.FileNotFoundException) {
                ""
            }

        private fun writeAtomically(file: File, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val dir = checkNotNull(file.absoluteFile.parentFile) { "No folder for $file" }
            dir.mkdirs()
            val tmp = File.createTempFile(".${file.name}.", ".tmp", dir)
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                try {
                    Files.move(
                        tmp.toPath(),
                        file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                tmp.delete()
            }
        }
    }
}
