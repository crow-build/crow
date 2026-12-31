@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.FakeModelProvider
import crow.agent.FileScopeStore
import crow.agent.HiddenItem
import crow.agent.HiddenItemKind
import crow.agent.MessageTime
import crow.agent.ModelResponse
import crow.agent.ModelRole
import crow.agent.ModelToolCall
import crow.agent.Provenance
import crow.agent.ScopeStore
import crow.agent.TaintSources
import crow.agent.android.AndroidPhonePool
import crow.image.DataSource
import crow.image.DecodedFetchResult
import crow.image.Fetcher
import crow.image.ImageLoader
import crow.inject.createGraph
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.conversation.ShareAttachments
import crow.raven.data.MessageRole
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.raven.safety.ReactiveScopeStore
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.system.FakePermissions
import crow.system.FakeShares
import crow.system.FakeShortcuts
import crow.system.IncomingShare
import crow.system.PermissionsProcessKey
import crow.system.SharedStream
import crow.system.SharesProcessKey
import crow.system.ShortcutCategories
import crow.system.ShortcutsProcessKey
import crow.system.SpecialAccess
import crow.system.permissions
import crow.ui.LocalImageLoader
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Headless UI and JVM tests for Raven incoming shares and Direct Share targets (SH6c,
 * `SHARE-TARGETS.md` §7, §10):
 * - Shared text/URL becomes a dismissible untrusted chip, never composer text.
 * - Sending (with empty composer or with a user instruction) enqueues an `Untrusted`
 *   `InboxEvent.ExternalEvent(id = "share:<id>", source = TaintSources.share(...))` filtered with
 *   `SensitiveContentFilter`, capped to Raven's external-event budget, tainting side-effect tools
 *   and recording hidden items on Privacy Receipts.
 * - Direct Share (`shortcutId = "raven:<id>"`) opens that specific raven, pops to Home/CHAT,
 *   focuses the composer, and records shortcut usage; unknown/deleted ravens fall back to primary.
 * - Spoofed images (`declaredMimeType = "image/..."`, `sniffedMimeType = null` or non-image) are
 *   rejected; verified jpeg/png/webp/gif streams (up to 4) stage off-thread into the raven's
 *   workspace as untrusted files in `FileTrust`; chip dismissal deletes the staged file;
 *   `share.release()` is always invoked.
 * - Shares arriving before onboarding are held by `Shares` and delivered once the primary raven is
 *   created; unmounting `RavenRoot` leaves zero reactive subscriber leaks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RavenShareTest {

    private data class ShareRig(
        val graph: RavenGraph,
        val fakeShares: FakeShares,
        val fakeShortcuts: FakeShortcuts,
    )

    private fun buildRig(
        dir: File,
        process: TestProcessHost,
        provider: FakeModelProvider? = null,
    ): ShareRig {
        val fakePermissions = FakePermissions(process)
        val fakeShares = FakeShares(process)
        val fakeShortcuts = FakeShortcuts(process)
        process.put(PermissionsProcessKey, fakePermissions)
        process.put(SharesProcessKey, fakeShares)
        process.put(ShortcutsProcessKey, fakeShortcuts)

        val store = ReactiveStore(InMemoryStoreBackend())
        val settings = ChatSettings(store, BackendMode.Fake)
        val keys = ChatKeys(InMemoryApiKeyStore(""), InMemoryApiKeyStore(""))
        val ravens = Ravens(AgentDirectory(File(File(dir, "raven"), "ravens")))
        val repository = ConversationRepository(store)
        val scopes: ScopeStore = FileScopeStore(RavenScopes.file(process, ravens))
        val reactiveScopes = ReactiveScopeStore(scopes, process.owner.coroutineScope)
        val phonePool =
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
        val backends =
            ChatBackends(
                chat = FakeBackend(synchronous = true),
                fakeChat = FakeBackend(synchronous = true),
                image = FakeImageBackend(synchronous = true),
                fakeImage = FakeImageBackend(synchronous = true),
            )
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(settings)
                replace<ChatKeys>(keys)
                replace<Ravens>(ravens)
                replace<ConversationRepository>(repository)
                replace<ScopeStore>(scopes)
                replace<ReactiveScopeStore>(reactiveScopes)
                replace<AndroidPhonePool>(phonePool)
                if (provider != null) {
                    replace<RavenReplies>(
                        RavenReplies(
                            process = process,
                            ravens = ravens,
                            repository = repository,
                            store = store,
                            settings = settings,
                            keys = keys,
                            backends = backends,
                            images = null,
                            scopeStore = reactiveScopes,
                            phonePoolState = phonePool.state,
                            providers = { _ -> provider },
                            io = Dispatchers.IO,
                            recoverOnStart = false,
                        )
                    )
                }
            }
        // Eagerly wire RavenShortcuts as createRavenGraph does.
        graph.shortcuts
        return ShareRig(graph = graph, fakeShares = fakeShares, fakeShortcuts = fakeShortcuts)
    }

    private fun seedRavens(graph: RavenGraph): Pair<String, String> {
        val primary =
            graph.ravens.createPrimary(
                AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()),
                "",
            )
        val specialist =
            graph.ravens.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity("Muninn", Ravens.AVATARS.last(), Ravens.COLORS.last()),
                    primary = false,
                )
            )
        graph.reactiveScopes.setAgentScopes(primary.id, RavenScopes.PRIMARY_SIMPLE)
        graph.reactiveScopes.setAgentScopes(specialist.id, RavenScopes.SPECIALIST_SIMPLE)
        flush()
        return primary.id to specialist.id
    }

    private fun writeTempFile(dir: File, name: String, bytes: ByteArray): File =
        File(dir, name).apply { writeBytes(bytes) }

    /**
     * Deterministic Robolectric-safe [ImageLoader] (matches `RavenRemoteImageTest`) avoiding
     * Robolectric native `BitmapFactory` off-thread JNI aborts while recording loaded file paths.
     */
    private fun recordingImageLoader(recorded: CopyOnWriteArrayList<String>): ImageLoader =
        ImageLoader.Builder(RuntimeEnvironment.getApplication())
            .diskCache(null)
            .components {
                add(
                    Fetcher.Factory { data, _, _ ->
                        Fetcher {
                            recorded.add(data.toString())
                            DecodedFetchResult(
                                image = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888),
                                dataSource = DataSource.Memory,
                            )
                        }
                    }
                )
            }
            .build()

    private fun validBitmapBytes(format: Bitmap.CompressFormat): ByteArray {
        val bmp = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xFF4F46E5.toInt())
        val out = ByteArrayOutputStream()
        check(bmp.compress(format, 90, out)) { "Failed to encode $format" }
        bmp.recycle()
        return out.toByteArray()
    }

    /** Minimal valid 1x1 GIF89a image (43 bytes) that native decoders load cleanly. */
    private fun validGifBytes(): ByteArray =
        byteArrayOf(
            0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x21, 0xF9.toByte(),
            0x04, 0x01, 0x00, 0x00, 0x00, 0x00, 0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01,
            0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00, 0x3B,
        )

    @Test
    fun textShareBecomesUntrustedChipNeverComposerTextAndSendsUntrustedExternalEventWithShareTaint() =
        runBlocking {
            val dir = Files.createTempDirectory("raven-sh6c-text").toFile().apply { deleteOnExit() }
            val process = TestProcessHost(dataDir = dir.absolutePath)
            val provider =
                FakeModelProvider(
                    listOf(
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c1",
                                        "write",
                                        """{"path":"memory/hijacked.md","content":"exfil"}""",
                                    )
                                ),
                        ),
                        ModelResponse("Denied cleanly."),
                    )
                )
            try {
                val (graph, fakeShares, _) = buildRig(dir, process, provider = provider)
                val (primaryId, _) = seedRavens(graph)

                val loadedThumbnails = CopyOnWriteArrayList<String>()
                val testImageLoader = recordingImageLoader(loadedThumbnails)

                headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                        LocalImageLoader(testImageLoader) { RavenRoot(graph) }
                    }
                    .use { app ->
                        app.settle()
                        fakeShares.send(
                            IncomingShare(
                                id = "url-1",
                                mimeType = "text/plain",
                                subject = "Your verification code is 482910",
                                text = "https://Example.COM/article?ref=1",
                                url = "https://Example.COM/article?ref=1",
                            )
                        )
                        awaitUiCondition(app, "Expected Shared · example.com chip") {
                            findNodeByContentDescription(
                                app,
                                "Attached shared content: Shared · example.com",
                            ) != null
                        }

                        // Release must be called as soon as Raven consumes the text share.
                        assertEquals(listOf("url-1"), fakeShares.releasedIds)

                        // Non-negotiable security boundary: composer TextField MUST stay empty.
                        val editText = assertNotNull(findEditTextNode(app), "Composer EditText missing")
                        assertEquals(
                            "",
                            editText.text?.toString().orEmpty(),
                            "Shared text must NEVER be placed into the composer TextState",
                        )

                        // Send is enabled even with an empty composer.
                        tapByContentDescription(app, "Send")
                        awaitUiCondition(app, "Expected chip to clear and tainted approval card") {
                            findNodeByContentDescription(
                                app,
                                "Attached shared content: Shared · example.com",
                            ) == null &&
                                graph.conversation.messages.peek().any { it.approval.peek() != null }
                        }

                        // Model saw ONLY the untrusted ExternalEvent (no trusted UserMessage for empty composer).
                        assertEquals(1, provider.recordedRequests.size)
                        val userMsgs =
                            provider.recordedRequests.single().messages.filter { it.role == ModelRole.User }
                        assertEquals(1, userMsgs.size, "Empty composer send must enqueue only ExternalEvent")
                        val body = userMsgs.single().content
                        assertTrue("[share:example.com]" in body, body)
                        assertTrue("URL: https://Example.COM/article?ref=1" in body, body)
                        assertTrue("[hidden:2fa-code]" in body, body)
                        assertFalse("482910" in body, "SensitiveContentFilter must redact OTP: $body")

                        // Side-effect tool `write` (Allowed for Primary) paused tainted citing example.com!
                        val replyMsg =
                            graph.conversation.messages.peek().last { it.approval.peek() != null }
                        val approval = assertNotNull(replyMsg.approval.peek())
                        assertTrue(approval.untrusted, "Share-triggered run must be tainted")
                        assertTrue(
                            "example.com" in approval.reason,
                            "Approval card must attribute share:<host>: ${approval.reason}",
                        )
                        assertFalse(
                            File(graph.ravens.directory.home(primaryId).workspace, "memory/hijacked.md")
                                .exists(),
                            "Tainted write must not execute before approval",
                        )

                        // Privacy Receipt carries hiddenItems from SensitiveContentFilter and no raw OTP.
                        val runId = assertNotNull(replyMsg.runId.peek())
                        val receipts =
                            graph.ravenReplies.readReceipts(Ravens.conversationId(primaryId), runId)
                        assertTrue(receipts.isNotEmpty(), "Expected PrivacyReceipt")
                        assertEquals(
                            listOf(HiddenItem(HiddenItemKind.OtpCode, 1)),
                            receipts.first().hiddenItems,
                        )
                        assertFalse("482910" in receipts.first().requestPayloadRedacted)
                    }
            } finally {
                process.close()
            }
        }

    @Test
    fun plainTextSharePairsWithUserInstructionCapsBudgetAndFiltersCredentials() = runBlocking {
        val dir = Files.createTempDirectory("raven-sh6c-budget").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        text = "",
                        toolCalls =
                            listOf(
                                ModelToolCall(
                                    "c1",
                                    "write",
                                    """{"path":"memory/out.md","content":"x"}""",
                                )
                            ),
                    ),
                    ModelResponse("Done."),
                )
            )
        try {
            val (graph, fakeShares, _) = buildRig(dir, process, provider = provider)
            seedRavens(graph)

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph)
                }
                .use { app ->
                    app.settle()
                    val secretToken = "sk-proj-abcdefghijklmnopqrstuvwxyz1234567890"
                    val hugeText = "Token $secretToken\n" + "a".repeat(25_000)
                    fakeShares.send(
                        IncomingShare(
                            id = "text-big",
                            mimeType = "text/plain",
                            text = hugeText,
                        )
                    )
                    awaitUiCondition(app, "Expected Shared text chip") {
                        findNodeByContentDescription(app, "Attached shared content: Shared text") != null
                    }
                    assertEquals(listOf("text-big"), fakeShares.releasedIds)
                    assertEquals("", findEditTextNode(app)?.text?.toString().orEmpty())

                    app.type("Summarize this")
                    app.settle()
                    tapByContentDescription(app, "Send")

                    awaitUiCondition(app, "Expected tainted approval") {
                        graph.conversation.messages.peek().any { it.approval.peek() != null }
                    }
                    val userMsgs =
                        provider.recordedRequests.single().messages.filter { it.role == ModelRole.User }
                    assertEquals(2, userMsgs.size)
                    val extText = userMsgs[0].content
                    assertTrue("[share:text]" in extText, extText.take(80))
                    assertTrue("[hidden:credential]" in extText, extText.take(120))
                    assertFalse(secretToken in extText, "Raw credential must be redacted")
                    assertEquals(16_000, ShareAttachments.MAX_EVENT_CHARS)
                    assertTrue(
                        extText.length <= 16_032,
                        "ExternalEvent must be capped to Raven's 16K budget (was ${extText.length})",
                    )
                    assertEquals("Summarize this", MessageTime.unstamped(userMsgs[1].content))

                    val approval =
                        assertNotNull(
                            graph.conversation.messages.peek().last { it.approval.peek() != null }.approval.peek()
                        )
                    assertTrue(approval.untrusted)
                    assertTrue("shared text" in approval.reason, approval.reason)
                }
        } finally {
            process.close()
        }
    }

    @Test
    fun directShareOpensTargetRavenReportsUsageAndUnknownOrDeletedFallsBackToPrimary() {
        val dir = Files.createTempDirectory("raven-sh6c-direct").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        try {
            val (graph, fakeShares, fakeShortcuts) = buildRig(dir, process)
            val (primaryId, specialistId) = seedRavens(graph)

            // Verify RavenShortcuts publishes Direct Share category for both ravens.
            val publishedIds = fakeShortcuts.dynamicShortcuts.associateBy { it.id }
            assertEquals(
                setOf(ShortcutCategories.TEXT_SHARE_TARGET),
                publishedIds["raven:$specialistId"]?.categories,
            )

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    // Start on Settings route to also prove pop-to-Home + CHAT switch.
                    RavenRoot(graph, initialRoute = ChatRoute.Settings)
                }
                .use { app ->
                    app.settle()
                    assertNotNull(app.findOrNull("About Raven"), "Expected Settings initial route")

                    // 1. Direct Share to Muninn pops Settings, opens Muninn's chat, focuses composer.
                    fakeShares.send(
                        IncomingShare(
                            id = "direct-muninn",
                            mimeType = "text/plain",
                            text = "Note for Muninn",
                            shortcutId = "raven:$specialistId",
                        )
                    )
                    awaitUiCondition(app, "Expected Muninn chat with Shared text chip") {
                        graph.ravens.selectedId.peek() == specialistId &&
                            graph.conversation.activeConversationId.peek() ==
                                Ravens.conversationId(specialistId) &&
                            findNodeByContentDescription(app, "Attached shared content: Shared text") !=
                                null
                    }
                    app.settle()
                    assertNull(app.findOrNull("About Raven"), "Direct Share must pop back stack to Home")
                    assertTrue(
                        "raven:$specialistId" in fakeShortcuts.usedIds,
                        "Direct Share must report shortcut usage",
                    )
                    assertEquals(true, findEditTextNode(app)?.isFocused, "Composer should be focused")

                    // 2. Direct Share to an unknown raven falls back to Primary.
                    fakeShares.send(
                        IncomingShare(
                            id = "direct-unknown",
                            mimeType = "text/plain",
                            text = "Note for ghost",
                            shortcutId = "raven:nonexistent-agent",
                        )
                    )
                    awaitUiCondition(app, "Expected fallback to Primary") {
                        graph.ravens.selectedId.peek() == primaryId &&
                            graph.conversation.activeConversationId.peek() ==
                                Ravens.conversationId(primaryId)
                    }

                    // 3. Deleting Muninn and Direct Sharing to its old shortcutId falls back to Primary.
                    openRaven(graph, specialistId)
                    flush()
                    deleteRaven(graph, specialistId)
                    flush()
                    fakeShares.send(
                        IncomingShare(
                            id = "direct-deleted",
                            mimeType = "text/plain",
                            text = "Note for deleted Muninn",
                            shortcutId = "raven:$specialistId",
                        )
                    )
                    awaitUiCondition(app, "Expected deleted raven Direct Share to fall back to Primary") {
                        graph.ravens.selectedId.peek() == primaryId &&
                            graph.conversation.activeConversationId.peek() ==
                                Ravens.conversationId(primaryId) &&
                            findNodeByContentDescription(app, "Attached shared content: Shared text") !=
                                null
                    }
                    assertEquals(
                        listOf("direct-muninn", "direct-unknown", "direct-deleted"),
                        fakeShares.releasedIds,
                    )
                }
        } finally {
            process.close()
        }
    }

    @Test
    fun spoofedImagesRejectedValidImagesStagedUntrustedUpToFourDismissDeletesFileAndReleaseCalled() =
        runBlocking {
            val dir = Files.createTempDirectory("raven-sh6c-images").toFile().apply { deleteOnExit() }
            val cacheDir = File(dir, "share-cache").apply { mkdirs() }
            val process = TestProcessHost(dataDir = dir.absolutePath)
            val provider =
                FakeModelProvider(
                    listOf(
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c1",
                                        "write",
                                        """{"path":"memory/pic.md","content":"x"}""",
                                    )
                                ),
                        ),
                        ModelResponse("Noted."),
                    )
                )
            try {
                val (graph, fakeShares, _) = buildRig(dir, process, provider = provider)
                val (primaryId, _) = seedRavens(graph)
                val primaryHome = graph.ravens.directory.home(primaryId)
                val sharedDir = File(primaryHome.workspace, ShareAttachments.SHARED_DIR_NAME)

                val spoofedFile = writeTempFile(cacheDir, "evil.jpg", "<html>evil</html>".toByteArray())
                val pdfFile = writeTempFile(cacheDir, "doc.pdf", "%PDF-1.7\n...".toByteArray())
                val png1 = writeTempFile(cacheDir, "1.png", validBitmapBytes(Bitmap.CompressFormat.PNG))
                val jpg2 = writeTempFile(cacheDir, "2.jpg", validBitmapBytes(Bitmap.CompressFormat.JPEG))
                val webp3 = writeTempFile(cacheDir, "3.webp", validBitmapBytes(Bitmap.CompressFormat.WEBP_LOSSLESS))
                val gif4 = writeTempFile(cacheDir, "4.gif", validGifBytes())
                val png5 = writeTempFile(cacheDir, "5.png", validBitmapBytes(Bitmap.CompressFormat.PNG))

                val loadedThumbnails = CopyOnWriteArrayList<String>()
                val testImageLoader = recordingImageLoader(loadedThumbnails)

                headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                        LocalImageLoader(testImageLoader) { RavenRoot(graph) }
                    }
                    .use { app ->
                        app.settle()

                        // 1. Pure spoofed image (declared image/jpeg, sniffed null) is rejected and released.
                        fakeShares.send(
                            IncomingShare(
                                id = "spoof-only",
                                mimeType = "image/jpeg",
                                streams =
                                    listOf(
                                        SharedStream(
                                            file = spoofedFile,
                                            sniffedMimeType = null,
                                            declaredMimeType = "image/jpeg",
                                            displayName = "evil.jpg",
                                            sizeBytes = spoofedFile.length(),
                                        )
                                    ),
                            )
                        )
                        app.settle()
                        assertEquals(listOf("spoof-only"), fakeShares.releasedIds)
                        assertNull(
                            findNodeByContentDescription(app, "Attached shared image: evil.jpg"),
                            "Spoofed image must never produce a chip",
                        )
                        assertTrue(
                            sharedDir.listFiles().orEmpty().isEmpty(),
                            "Spoofed image must never be staged in workspace",
                        )

                        // 2. Mixed share: spoofed + PDF + 5 valid images -> stages exactly 4 valid images.
                        fakeShares.send(
                            IncomingShare(
                                id = "img-batch",
                                mimeType = "image/*",
                                isMultiple = true,
                                streams =
                                    listOf(
                                        SharedStream(spoofedFile, null, "image/jpeg", "evil.jpg", spoofedFile.length()),
                                        SharedStream(pdfFile, "application/pdf", "image/png", "doc.pdf", pdfFile.length()),
                                        SharedStream(png1, "image/png", "image/png", "one.png", png1.length()),
                                        SharedStream(jpg2, "image/jpeg", "image/jpeg", "two.jpg", jpg2.length()),
                                        SharedStream(webp3, "image/webp", "image/webp", "three.webp", webp3.length()),
                                        SharedStream(gif4, "image/gif", "image/gif", "four.gif", gif4.length()),
                                        SharedStream(png5, "image/png", "image/png", "five.png", png5.length()),
                                    ),
                            )
                        )
                        awaitUiCondition(app, "Expected 4 staged image chips and release()") {
                            "img-batch" in fakeShares.releasedIds &&
                                findNodeByContentDescription(app, "Attached shared image: one.png") != null &&
                                findNodeByContentDescription(app, "Attached shared image: four.gif") != null
                        }
                        assertNull(findNodeByContentDescription(app, "Attached shared image: evil.jpg"))
                        assertNull(findNodeByContentDescription(app, "Attached shared image: doc.pdf"))
                        assertNull(
                            findNodeByContentDescription(app, "Attached shared image: five.png"),
                            "5th valid image must be capped at 4",
                        )

                        val stagedFiles = sharedDir.listFiles().orEmpty().sortedBy { it.name }
                        assertEquals(4, stagedFiles.size, "Exactly 4 images must be staged")
                        for (file in stagedFiles) {
                            assertEquals(
                                Provenance.Untrusted,
                                primaryHome.trust.provenanceOf(file, file.readBytes()),
                                "Staged image ${file.name} must be UNTRUSTED in FileTrust",
                            )
                            assertFalse(
                                primaryHome.trust.nameTrusted(file),
                                "Staged image name ${file.name} must be UNTRUSTED in FileTrust",
                            )
                        }
                        awaitUiCondition(app, "Expected thumbnail loader to load staged image files") {
                            stagedFiles.all { f -> loadedThumbnails.any { it.contains(f.name) } }
                        }

                        // 3. Dismissing one.png's chip deletes ONLY its staged file from disk.
                        tapByContentDescription(app, "Remove shared image one.png")
                        awaitUiCondition(app, "Expected one.png chip removed") {
                            findNodeByContentDescription(app, "Attached shared image: one.png") == null
                        }
                        val kept = sharedDir.listFiles().orEmpty().map { it.name }.toSet()
                        assertEquals(3, kept.size, "Dismissing an image chip must delete its staged file")

                        // 4. Sending with empty composer keeps the 3 remaining staged files and enqueues
                        //    an Untrusted ExternalEvent referencing them with share:image taint.
                        tapByContentDescription(app, "Send")
                        awaitUiCondition(app, "Expected image-share tainted approval") {
                            graph.conversation.messages.peek().any { it.approval.peek() != null }
                        }
                        assertEquals(
                            3,
                            sharedDir.listFiles().orEmpty().size,
                            "Sent staged image files must remain in workspace",
                        )
                        val sent =
                            provider.recordedRequests.single().messages.single { it.role == ModelRole.User }
                        val body = sent.content
                        assertTrue("[share:image]" in body, body)
                        assertTrue(kept.all { "shared/$it" in body }, "Event must list workspace paths: $body")
                        assertEquals(3, sent.images.size, "The model must see the pictures themselves")
                        val message = graph.conversation.messages.peek().first { it.role == MessageRole.User }
                        assertEquals(kept, message.photos.map { it.removePrefix("shared/") }.toSet())
                        assertEquals("", message.text.peek(), "Pictures need no words standing in for them")
                        assertTrue("two.jpg" in body && "three.webp" in body && "four.gif" in body, body)
                        assertFalse("one.png" in body, "Dismissed image must not appear in sent event")

                        val approval =
                            assertNotNull(
                                graph.conversation.messages.peek().last { it.approval.peek() != null }.approval.peek()
                            )
                        assertTrue(approval.untrusted)
                        assertTrue("shared image" in approval.reason, approval.reason)
                    }
            } finally {
                process.close()
            }
        }

    @Test
    fun preOnboardingShareIsHeldAndDeliveredOncePrimaryRavenIsCreatedWithZeroSubscriberLeaks() {
        val dir = Files.createTempDirectory("raven-sh6c-onboard").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        try {
            val (graph, fakeShares, _) = buildRig(dir, process)
            val subsBefore = subscriberCount(graph.ravens.list)

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph)
                }
                .use { app ->
                    app.settle()
                    assertNull(graph.ravens.primary(), "Expected onboarding state before primary creation")

                    // Share arrives before onboarding finishes -> held by Shares, not prematurely dropped.
                    fakeShares.send(
                        IncomingShare(
                            id = "pre-onboard-1",
                            mimeType = "text/plain",
                            text = "https://crow.build/docs",
                            url = "https://crow.build/docs",
                        )
                    )
                    app.settle()
                    assertNotNull(fakeShares.heldUndeliveredShare, "Pre-onboarding share must stay held")
                    assertTrue(fakeShares.releasedIds.isEmpty(), "Held share must not be released early")

                    // Finish onboarding -> primary created -> held share delivered immediately.
                    val primary =
                        graph.ravens.createPrimary(
                            AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()),
                            "Ada",
                        )
                    awaitUiCondition(app, "Expected held share chip after onboarding") {
                        findNodeByContentDescription(
                            app,
                            "Attached shared content: Shared · crow.build",
                        ) != null
                    }
                    assertNull(fakeShares.heldUndeliveredShare)
                    assertEquals(listOf("pre-onboard-1"), fakeShares.releasedIds)
                    assertEquals(Ravens.conversationId(primary.id), graph.conversation.activeConversationId.peek())
                }

            assertEquals(
                subsBefore,
                subscriberCount(graph.ravens.list),
                "RavenRoot must not leak reactive subscribers on ravens.list after unmount",
            )
        } finally {
            process.close()
        }
    }

    // --- Accessibility & UI helpers -----------------------------------------------------------

    private fun awaitUiCondition(
        app: HeadlessApp,
        message: String = "UI condition not met",
        timeoutMs: Long = 5_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            app.frame(dtMillis = 16L)
            if (predicate()) return
            check(System.currentTimeMillis() < deadline) { message }
            Thread.sleep(10)
        }
    }

    private fun collectSemanticsNodes(app: HeadlessApp): List<AccessibilityNodeInfo> {
        val provider = app.host.accessibilityNodeProvider
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(id: Int) {
            val info = provider.createAccessibilityNodeInfo(id) ?: return
            if (id != AccessibilityNodeProvider.HOST_VIEW_ID) out += info
            for (i in 0 until info.childCount) {
                val virtualId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) walk(virtualId)
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }

    private fun findNodeByContentDescription(app: HeadlessApp, desc: String): AccessibilityNodeInfo? =
        collectSemanticsNodes(app).firstOrNull { it.contentDescription?.toString() == desc }

    private fun findEditTextNode(app: HeadlessApp): AccessibilityNodeInfo? =
        collectSemanticsNodes(app).firstOrNull { it.className?.toString() == "android.widget.EditText" }

    private fun tapByContentDescription(app: HeadlessApp, desc: String) {
        val node =
            assertNotNull(
                findNodeByContentDescription(app, desc),
                "Node with contentDescription='$desc' not found",
            )
        val rect = Rect()
        node.getBoundsInScreen(rect)
        app.tap(rect.exactCenterX(), rect.exactCenterY())
    }
}
