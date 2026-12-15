package crow.build.android

import crow.build.headless.WorkerJson
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.util.Base64

/** Parsed Google Cloud service account key for Play Developer API v3 OAuth2 JWT exchange. */
public data class PlayServiceAccount(
    public val clientEmail: String,
    public val privateKeyPem: String,
    public val tokenUri: String = DEFAULT_TOKEN_URI,
) {
    public companion object {
        public const val DEFAULT_TOKEN_URI: String = "https://oauth2.googleapis.com/token"
        public const val ANDROID_PUBLISHER_SCOPE: String =
            "https://www.googleapis.com/auth/androidpublisher"

        /**
         * Loads service account credentials strictly from `CROW_PLAY_SERVICE_ACCOUNT` (raw JSON or
         * base64-encoded JSON) or `CROW_PLAY_SERVICE_ACCOUNT_FILE` (never from `crow.jsonc`).
         */
        public fun resolveFromEnv(env: Map<String, String>? = null): PlayServiceAccount {
            fun lookup(key: String): String? =
                env?.get(key)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: System.getenv(key)?.trim()?.takeIf { it.isNotEmpty() }

            val rawJson =
                lookup("CROW_PLAY_SERVICE_ACCOUNT")?.let { raw ->
                    if (raw.startsWith("{")) raw
                    else Base64.getDecoder().decode(raw.filterNot(Char::isWhitespace)).decodeToString()
                }
                    ?: lookup("CROW_PLAY_SERVICE_ACCOUNT_FILE")?.let { path ->
                        val f = File(path)
                        require(f.isFile) {
                            "CROW_PLAY_SERVICE_ACCOUNT_FILE does not exist: ${f.absolutePath}"
                        }
                        f.readText()
                    }
                    ?: throw IllegalStateException(
                        "Missing Google Play credentials. Set CROW_PLAY_SERVICE_ACCOUNT (JSON or base64) or CROW_PLAY_SERVICE_ACCOUNT_FILE (never put Play credentials in crow.jsonc)."
                    )
            return parseJson(rawJson)
        }

        /** Parses a Google Cloud service account JSON string. */
        public fun parseJson(jsonText: String): PlayServiceAccount {
            val map = WorkerJson.parseObject(jsonText)
            val email =
                (map["client_email"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("Service account JSON missing 'client_email'")
            val key =
                (map["private_key"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("Service account JSON missing 'private_key'")
            val tokenUri =
                (map["token_uri"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: DEFAULT_TOKEN_URI
            return PlayServiceAccount(email, key, tokenUri)
        }
    }
}

/** Localized Play release note entry (`language` = BCP-47 tag, `text` <= 500 chars). */
public data class PlayReleaseNote(
    public val language: String,
    public val text: String,
)

/** Options controlling [PlayPublisher.publish]. */
public data class PlayPublishOptions(
    public val applicationId: String,
    public val track: String = "internal",
    public val draft: Boolean = false,
    public val rollout: Double? = null,
    public val notes: List<PlayReleaseNote> = emptyList(),
    public val changesNotSentForReview: Boolean = false,
    public val confirmProduction: Boolean = false,
    public val dryRun: Boolean = false,
    public val autoVersionCode: Boolean = false,
    public val noMinify: Boolean = false,
    public val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    public val uploadBaseUrl: String = DEFAULT_UPLOAD_BASE_URL,
    public val tokenUriOverride: String? = null,
) {
    public companion object {
        public const val DEFAULT_API_BASE_URL: String =
            "https://androidpublisher.googleapis.com/androidpublisher/v3"
        public const val DEFAULT_UPLOAD_BASE_URL: String =
            "https://androidpublisher.googleapis.com/upload/androidpublisher/v3"
    }
}

/** Artifacts produced by a release bundle build callback for [PlayPublisher.publish]. */
public data class PlayBuildArtifact(
    public val aabFile: File,
    public val mappingFile: File? = null,
    public val versionCode: Int? = null,
)

/** Structured result returned by [PlayPublisher.publish]. */
public data class PlayPublishResult(
    public val ok: Boolean,
    public val applicationId: String,
    public val track: String,
    public val status: String,
    public val versionCode: Int,
    public val editId: String,
    public val mappingUploaded: Boolean,
    public val dryRun: Boolean,
    public val committed: Boolean,
    public val message: String,
)

/**
 * Pure-JDK Google Play Android Publisher API v3 client (`AGENTIC-CLOUD.md §5.6`).
 *
 * Implements RS256 JWT token exchange (with one retry + clock-skew guidance on `invalid_grant`),
 * `--version-code auto` probe edits, resumable AAB uploads, optional ProGuard mapping upload,
 * track aliases (`closed` -> `alpha`, `open` -> `beta`), production confirmation guard, `--dry-run`
 * via `edits.validate`, and guaranteed `edits.delete` cleanup in `finally` on any uncommitted edit.
 */
public class PlayPublisher(
    private val httpClient: HttpClient =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build(),
    private val clockEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    /**
     * Normalizes track aliases (`closed` -> `alpha`, `open` -> `beta`) and validates local release
     * options (`--confirm-production`, `--rollout`, `--draft`, BCP-47 `--notes` <= 500 chars)
     * BEFORE opening any network connection.
     */
    public fun validateOptions(options: PlayPublishOptions): String {
        validateAdbApplicationId(options.applicationId)
        val rawTrack = options.track.trim()
        require(rawTrack.isNotEmpty()) { "Missing --track value" }
        val normalizedTrack =
            when (rawTrack.lowercase()) {
                "closed" -> "alpha"
                "open" -> "beta"
                else -> rawTrack
            }
        if (normalizedTrack.equals("production", ignoreCase = true) && !options.confirmProduction) {
            throw IllegalArgumentException(
                "Publishing to the 'production' track requires --confirm-production."
            )
        }
        if (options.rollout != null) {
            require(!options.draft) { "Cannot combine --rollout with --draft." }
            require(options.rollout > 0.0 && options.rollout < 1.0) {
                "Invalid --rollout '${options.rollout}': must be strictly between 0.0 and 1.0 (e.g. 0.1 for 10%)."
            }
        }
        for (note in options.notes) {
            require(BCP47_REGEX.matches(note.language.trim())) {
                "Invalid BCP-47 language tag '${note.language}' in --notes (expected e.g. en-US, de-DE, fr-FR)."
            }
            require(note.text.length <= MAX_RELEASE_NOTE_CHARS) {
                "Release notes for '${note.language}' are ${note.text.length} chars (Google Play limit is $MAX_RELEASE_NOTE_CHARS chars)."
            }
        }
        return normalizedTrack
    }

    /**
     * Publishes a bundle produced by [buildArtifactForVersionCode] (which receives the resolved
     * `versionCode` override when `options.autoVersionCode` is `true`, or `null` otherwise).
     */
    public fun publish(
        serviceAccount: PlayServiceAccount,
        options: PlayPublishOptions,
        buildArtifactForVersionCode: (versionCodeOverride: Int?) -> PlayBuildArtifact,
    ): PlayPublishResult {
        val track = validateOptions(options)
        val accessToken = exchangeAccessToken(serviceAccount, options.tokenUriOverride)

        var resolvedAutoCode: Int? = null
        if (options.autoVersionCode) {
            val highest = probeHighestVersionCode(accessToken, options)
            resolvedAutoCode = highest + 1
        }

        var attempt = 0
        while (true) {
            attempt++
            val artifact = buildArtifactForVersionCode(resolvedAutoCode)
            require(artifact.aabFile.isFile) {
                "AAB file not found: ${artifact.aabFile.absolutePath}"
            }
            try {
                return executeEditFlow(
                    accessToken = accessToken,
                    options = options,
                    track = track,
                    artifact = artifact,
                )
            } catch (e: VersionCodeAlreadyUsedException) {
                if (options.autoVersionCode && attempt == 1 && resolvedAutoCode != null) {
                    resolvedAutoCode += 1
                    continue
                }
                throw e
            }
        }
    }

    private fun probeHighestVersionCode(
        accessToken: String,
        options: PlayPublishOptions,
    ): Int {
        val pkg = urlEncode(options.applicationId)
        val editId = insertEdit(accessToken, options, pkg)
        try {
            val url = "${options.apiBaseUrl}/applications/$pkg/edits/$editId/tracks"
            val resp = sendJson(HttpMethod.GET, url, accessToken, null)
            if (resp.statusCode() !in 200..299) {
                throw mapPlayError("edits.tracks.list", resp.statusCode(), resp.body())
            }
            val parsed = WorkerJson.parseObject(resp.body())
            val tracks = (parsed["tracks"] as? List<*>) ?: emptyList<Any?>()
            var maxCode = 0
            for (rawTrack in tracks) {
                @Suppress("UNCHECKED_CAST")
                val tm = rawTrack as? Map<String, Any?> ?: continue
                val releases = (tm["releases"] as? List<*>) ?: continue
                for (rawRel in releases) {
                    @Suppress("UNCHECKED_CAST")
                    val rm = rawRel as? Map<String, Any?> ?: continue
                    val codes = (rm["versionCodes"] as? List<*>) ?: continue
                    for (c in codes) {
                        val v =
                            when (c) {
                                is Number -> c.toInt()
                                is String -> c.toIntOrNull() ?: 0
                                else -> 0
                            }
                        if (v > maxCode) maxCode = v
                    }
                }
            }
            return maxCode
        } finally {
            runCatching { deleteEdit(accessToken, options, pkg, editId) }
        }
    }

    private fun executeEditFlow(
        accessToken: String,
        options: PlayPublishOptions,
        track: String,
        artifact: PlayBuildArtifact,
    ): PlayPublishResult {
        val pkg = urlEncode(options.applicationId)
        val editId = insertEdit(accessToken, options, pkg)
        var committed = false
        try {
            val uploadedVersionCode = uploadBundleResumable(accessToken, options, pkg, editId, artifact.aabFile)

            var mappingUploaded = false
            val mapping = artifact.mappingFile
            if (!options.noMinify && mapping != null && mapping.isFile && mapping.length() > 0L) {
                uploadProguardMapping(accessToken, options, pkg, editId, uploadedVersionCode, mapping)
                mappingUploaded = true
            }

            val releaseStatus =
                when {
                    options.draft -> "draft"
                    options.rollout != null -> "inProgress"
                    else -> "completed"
                }
            updateTrack(
                accessToken = accessToken,
                options = options,
                pkg = pkg,
                editId = editId,
                track = track,
                versionCode = uploadedVersionCode,
                releaseStatus = releaseStatus,
            )

            if (options.dryRun) {
                val validateUrl = "${options.apiBaseUrl}/applications/$pkg/edits/$editId:validate"
                val vResp = sendJson(HttpMethod.POST, validateUrl, accessToken, "{}")
                if (vResp.statusCode() !in 200..299) {
                    throw mapPlayError("edits.validate", vResp.statusCode(), vResp.body())
                }
                return PlayPublishResult(
                    ok = true,
                    applicationId = options.applicationId,
                    track = track,
                    status = releaseStatus,
                    versionCode = uploadedVersionCode,
                    editId = editId,
                    mappingUploaded = mappingUploaded,
                    dryRun = true,
                    committed = false,
                    message =
                        "Dry run validated ${options.applicationId} v$uploadedVersionCode on track '$track' ($releaseStatus); edit deleted without committing.",
                )
            }

            val commitQuery =
                if (options.changesNotSentForReview) "?changesNotSentForReview=true" else ""
            val commitUrl = "${options.apiBaseUrl}/applications/$pkg/edits/$editId:commit$commitQuery"
            val cResp = sendJson(HttpMethod.POST, commitUrl, accessToken, "{}")
            if (cResp.statusCode() !in 200..299) {
                throw mapPlayError("edits.commit", cResp.statusCode(), cResp.body())
            }
            committed = true
            return PlayPublishResult(
                ok = true,
                applicationId = options.applicationId,
                track = track,
                status = releaseStatus,
                versionCode = uploadedVersionCode,
                editId = editId,
                mappingUploaded = mappingUploaded,
                dryRun = false,
                committed = true,
                message =
                    "Published ${options.applicationId} v$uploadedVersionCode to Google Play track '$track' ($releaseStatus).",
            )
        } finally {
            if (!committed) {
                runCatching { deleteEdit(accessToken, options, pkg, editId) }
            }
        }
    }

    private fun insertEdit(accessToken: String, options: PlayPublishOptions, pkg: String): String {
        val url = "${options.apiBaseUrl}/applications/$pkg/edits"
        val resp = sendJson(HttpMethod.POST, url, accessToken, "{}")
        if (resp.statusCode() !in 200..299) {
            throw mapPlayError("edits.insert", resp.statusCode(), resp.body())
        }
        val map = WorkerJson.parseObject(resp.body())
        return (map["id"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Play edits.insert response missing 'id': ${resp.body()}")
    }

    private fun deleteEdit(
        accessToken: String,
        options: PlayPublishOptions,
        pkg: String,
        editId: String,
    ) {
        val url = "${options.apiBaseUrl}/applications/$pkg/edits/$editId"
        sendJson(HttpMethod.DELETE, url, accessToken, null)
    }

    private fun uploadBundleResumable(
        accessToken: String,
        options: PlayPublishOptions,
        pkg: String,
        editId: String,
        aabFile: File,
    ): Int {
        val aabBytes = aabFile.readBytes()
        val initUrl =
            "${options.uploadBaseUrl}/applications/$pkg/edits/$editId/bundles?uploadType=resumable"
        val initReq =
            HttpRequest.newBuilder(URI.create(initUrl))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("X-Upload-Content-Type", "application/octet-stream")
                .header("X-Upload-Content-Length", aabBytes.size.toString())
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build()
        val initResp = httpClient.send(initReq, HttpResponse.BodyHandlers.ofString())
        if (initResp.statusCode() !in 200..299) {
            throw mapPlayError("bundles.upload(init)", initResp.statusCode(), initResp.body())
        }
        val location =
            initResp.headers().firstValue("Location").orElse(null)
                ?: initResp.headers().firstValue("location").orElse(null)
                ?: throw IllegalStateException(
                    "Play resumable upload init response missing Location header (status=${initResp.statusCode()})"
                )

        val putReq =
            HttpRequest.newBuilder(URI.create(location))
                .timeout(Duration.ofMinutes(5))
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(aabBytes))
                .build()
        val putResp = httpClient.send(putReq, HttpResponse.BodyHandlers.ofString())
        if (putResp.statusCode() !in 200..299) {
            throw mapPlayError("bundles.upload", putResp.statusCode(), putResp.body())
        }
        val parsed = WorkerJson.parseObject(putResp.body())
        val vc =
            when (val raw = parsed["versionCode"]) {
                is Number -> raw.toInt()
                is String -> raw.toIntOrNull()
                else -> null
            }
        return vc
            ?: throw IllegalStateException(
                "Play bundles.upload response missing 'versionCode': ${putResp.body()}"
            )
    }

    private fun uploadProguardMapping(
        accessToken: String,
        options: PlayPublishOptions,
        pkg: String,
        editId: String,
        versionCode: Int,
        mappingFile: File,
    ) {
        val url =
            "${options.uploadBaseUrl}/applications/$pkg/edits/$editId/apks/$versionCode/deobfuscationFiles/proguard?uploadType=media"
        val req =
            HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofFile(mappingFile.toPath()))
                .build()
        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in 200..299) {
            throw mapPlayError("deobfuscationFiles.upload", resp.statusCode(), resp.body())
        }
    }

    private fun updateTrack(
        accessToken: String,
        options: PlayPublishOptions,
        pkg: String,
        editId: String,
        track: String,
        versionCode: Int,
        releaseStatus: String,
    ) {
        val release =
            linkedMapOf<String, Any?>(
                "status" to releaseStatus,
                "versionCodes" to listOf(versionCode.toString()),
            )
        if (options.rollout != null) {
            release["userFraction"] = options.rollout
        }
        if (options.notes.isNotEmpty()) {
            release["releaseNotes"] =
                options.notes.map { n ->
                    linkedMapOf("language" to n.language.trim(), "text" to n.text)
                }
        }
        val body =
            WorkerJson.encode(
                linkedMapOf(
                    "track" to track,
                    "releases" to listOf(release),
                )
            )
        val url = "${options.apiBaseUrl}/applications/$pkg/edits/$editId/tracks/${urlEncode(track)}"
        val resp = sendJson(HttpMethod.PUT, url, accessToken, body)
        if (resp.statusCode() !in 200..299) {
            throw mapPlayError("edits.tracks.update", resp.statusCode(), resp.body())
        }
    }

    /** Exchanges a signed RS256 JWT for an OAuth2 access token, retrying once on `invalid_grant`. */
    internal fun exchangeAccessToken(
        serviceAccount: PlayServiceAccount,
        tokenUriOverride: String? = null,
    ): String {
        val tokenUri = tokenUriOverride ?: serviceAccount.tokenUri
        val privateKey = parsePkcs8PrivateKey(serviceAccount.privateKeyPem)
        var lastError = ""
        repeat(2) { attempt ->
            val nowSec = clockEpochSeconds()
            val jwt = buildSignedJwt(serviceAccount.clientEmail, tokenUri, privateKey, nowSec)
            val formBody =
                "grant_type=${urlEncode("urn:ietf:params:oauth:grant-type:jwt-bearer")}" +
                    "&assertion=${urlEncode(jwt)}"
            val req =
                HttpRequest.newBuilder(URI.create(tokenUri))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody))
                    .build()
            val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() in 200..299) {
                val parsed = WorkerJson.parseObject(resp.body())
                val tok = (parsed["access_token"] as? String)?.takeIf { it.isNotBlank() }
                if (tok != null) return tok
            }
            lastError = "HTTP ${resp.statusCode()}: ${resp.body()}"
            if (resp.body().contains("invalid_grant", ignoreCase = true)) {
                if (attempt == 0) {
                    Thread.sleep(250L)
                    return@repeat
                }
                throw IllegalStateException(
                    "Google OAuth2 token exchange failed with invalid_grant after retry (check host clock skew / NTP sync and service account key validity): $lastError"
                )
            }
            throw IllegalStateException("Google OAuth2 token exchange failed: $lastError")
        }
        throw IllegalStateException("Google OAuth2 token exchange failed: $lastError")
    }

    internal fun buildSignedJwt(
        clientEmail: String,
        audience: String,
        privateKey: PrivateKey,
        nowEpochSec: Long,
    ): String {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val header = b64.encodeToString("""{"alg":"RS256","typ":"JWT"}""".encodeToByteArray())
        val claims =
            WorkerJson.encode(
                linkedMapOf(
                    "iss" to clientEmail,
                    "scope" to PlayServiceAccount.ANDROID_PUBLISHER_SCOPE,
                    "aud" to audience,
                    "iat" to nowEpochSec,
                    "exp" to (nowEpochSec + 3600L),
                )
            )
        val payload = b64.encodeToString(claims.encodeToByteArray())
        val signingInput = "$header.$payload"
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(privateKey)
        sig.update(signingInput.encodeToByteArray())
        val sigB64 = b64.encodeToString(sig.sign())
        return "$signingInput.$sigB64"
    }

    private fun parsePkcs8PrivateKey(pem: String): PrivateKey {
        val stripped =
            pem.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace("\\n", "")
                .filterNot(Char::isWhitespace)
        val der = Base64.getDecoder().decode(stripped)
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    private enum class HttpMethod {
        GET,
        POST,
        PUT,
        DELETE,
    }

    private fun sendJson(
        method: HttpMethod,
        url: String,
        accessToken: String,
        jsonBody: String?,
    ): HttpResponse<String> {
        val b =
            HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer $accessToken")
        when (method) {
            HttpMethod.GET -> b.GET()
            HttpMethod.DELETE -> b.DELETE()
            HttpMethod.POST -> {
                b.header("Content-Type", "application/json; charset=UTF-8")
                b.POST(HttpRequest.BodyPublishers.ofString(jsonBody ?: "{}"))
            }
            HttpMethod.PUT -> {
                b.header("Content-Type", "application/json; charset=UTF-8")
                b.PUT(HttpRequest.BodyPublishers.ofString(jsonBody ?: "{}"))
            }
        }
        return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun mapPlayError(step: String, statusCode: Int, body: String): RuntimeException {
        if (body.contains("has already been used", ignoreCase = true)) {
            return VersionCodeAlreadyUsedException(
                "Google Play rejected the bundle in $step: versionCode has already been used ($body). Re-run with --version-code auto or increment android.versionCode."
            )
        }
        if (body.contains("draft", ignoreCase = true) && body.contains("Only releases with status draft", ignoreCase = true)) {
            return IllegalStateException(
                "Google Play rejected $step because this app is still a draft app in Play Console. Re-run with --draft (or complete the initial Play Console store listing and publish once manually)."
            )
        }
        if (statusCode == 403) {
            return IllegalStateException(
                "Google Play denied permission during $step (HTTP 403). Grant the service account 'Release manager' access for this app in Play Console -> Users and permissions.\nResponse: $body"
            )
        }
        return IllegalStateException("Google Play API $step failed (HTTP $statusCode): $body")
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

    public class VersionCodeAlreadyUsedException(message: String) : RuntimeException(message)

    public companion object {
        public const val MAX_RELEASE_NOTE_CHARS: Int = 500
        private val BCP47_REGEX: Regex = Regex("""^[a-zA-Z]{2,3}(?:-[a-zA-Z0-9]{2,8})*$""")
    }
}
