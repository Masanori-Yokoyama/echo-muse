package jp.nuits.echomuse.service

import android.app.NotificationManager
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.service.notification.NotificationListenerService
import android.util.Log
import jp.nuits.echomuse.ui.MainActivity
import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

// Android grants session access to enabled notification listeners. No notification callbacks are needed.
class MediaAccessService : NotificationListenerService()

internal data class NowPlayingInfo(
    val title: String = "",
    val artist: String = "",
)

internal data class MediaPlayerEntry(
    val packageName: String,
    val name: String,
    val active: Boolean = false,
)

internal class NowPlayingMonitor(
    private val context: Context,
    private val onChanged: (NowPlayingInfo) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val component = ComponentName(context, MediaAccessService::class.java)
    private val lock = Any()
    private var started = false
    private var controllers: List<MediaController> = emptyList()
    private var lastEmitted: NowPlayingInfo? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = emitCurrent()
        override fun onMetadataChanged(metadata: MediaMetadata?) = emitCurrent()
        override fun onSessionDestroyed() = refresh()
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { updated ->
        rebindControllers(updated.orEmpty())
    }

    fun start() {
        val manager = context.getSystemService(MediaSessionManager::class.java) ?: return
        synchronized(lock) {
            if (!started) {
                try {
                    manager.addOnActiveSessionsChangedListener(sessionsListener, component, mainHandler)
                    started = true
                } catch (_: SecurityException) {
                    return
                }
            }
        }
        refresh()
    }

    fun refresh() {
        val manager = context.getSystemService(MediaSessionManager::class.java) ?: return
        if (!started) {
            start()
            return
        }
        val active = try {
            manager.getActiveSessions(component)
        } catch (_: SecurityException) {
            emptyList()
        }
        rebindControllers(active)
    }

    private fun rebindControllers(next: List<MediaController>) {
        synchronized(lock) {
            controllers.forEach { runCatching { it.unregisterCallback(controllerCallback) } }
            controllers = next
            controllers.forEach { runCatching { it.registerCallback(controllerCallback, mainHandler) } }
        }
        emitCurrent()
    }

    private fun emitCurrent() {
        val (info, playingPkg) = synchronized(lock) {
            val playing = controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            }
            extractNowPlaying(controllers) to playing?.packageName
        }
        if (!playingPkg.isNullOrBlank()) {
            MediaControls.rememberLastPlayer(context, playingPkg)
        }
        val changed = synchronized(lock) {
            if (lastEmitted == info) false else {
                lastEmitted = info
                true
            }
        }
        if (changed) onChanged(info)
    }

    companion object {
        internal fun extractNowPlaying(controllers: List<MediaController>): NowPlayingInfo {
            val playing = controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: return NowPlayingInfo()
            val meta = playing.metadata ?: return NowPlayingInfo()
            val title = (meta.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                ?: "").trim()
            if (title.isEmpty()) return NowPlayingInfo()
            val artist = (meta.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                ?: "").trim()
            return NowPlayingInfo(title = title, artist = artist)
        }
    }
}

internal data class MediaSearchRequest(
    val query: String,
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    val focusMimeType: String? = null,
    val player: String? = null,
)

internal object MediaControls {
    const val LIST_PLAYERS = "media.list_players"
    const val PLAY_SEARCH = "media.play_search"

    private const val PREFS_NAME = "media_controls"
    private const val KEY_LAST_PLAYER = "last_player_package"
    private const val BROWSER_SERVICE_ACTION = "android.media.browse.MediaBrowserService"
    private const val BROWSER_CONNECT_TIMEOUT_MS = 5_000L
    private const val LAUNCH_WAIT_TIMEOUT_MS = 10_000L
    private const val LAUNCH_POLL_INTERVAL_MS = 250L
    private const val COLD_LAUNCH_SETTLE_MS = 1_500L
    private const val PLAYBACK_CONFIRM_TIMEOUT_MS = 6_000L
    private const val RETURN_TO_FOREGROUND_DELAY_MS = 400L

    val descriptions = mapOf(
        "media.play" to "Play or resume the active Android media player.",
        "media.pause" to "Pause the active Android media player.",
        "media.next" to "Skip to the next track in the active player.",
        "media.previous" to "Skip to the previous track in the active player.",
        "media.now_playing" to "Get playback state, track title and artist from the active player when available.",
        LIST_PLAYERS to "List installed media players available for voice search playback and the last used player.",
    )

    fun hasAccess(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(ComponentName(context, MediaAccessService::class.java)) == true

    internal fun rememberLastPlayer(context: Context, packageName: String) {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_PLAYER, trimmed).apply()
    }

    internal fun loadLastPlayer(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_PLAYER, null)?.trim()?.takeIf { it.isNotEmpty() }

    internal fun <T> selectSession(sessions: List<T>, isPlaying: (T) -> Boolean): T? =
        sessions.firstOrNull(isPlaying) ?: sessions.firstOrNull()

    internal fun supportedActionMask(name: String): Long? = when (name) {
        "media.play" -> PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE
        "media.pause" -> PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
        "media.next" -> PlaybackState.ACTION_SKIP_TO_NEXT
        "media.previous" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
        else -> null
    }

    internal fun buildSearchRequest(params: JSONObject): MediaSearchRequest {
        fun optTrimmed(key: String): String? {
            if (!params.has(key) || params.isNull(key)) return null
            val raw = params.opt(key) as? String
                ?: throw CommandFailure("invalid_params", "$key must be a string")
            return raw.trim().takeIf { it.isNotEmpty() }
        }
        val rawQuery = if (!params.has("query") || params.isNull("query")) {
            ""
        } else {
            (params.opt("query") as? String
                ?: throw CommandFailure("invalid_params", "query must be a string")).trim()
        }
        val artist = optTrimmed("artist")
        val title = optTrimmed("title")
        val album = optTrimmed("album")
        val focus = optTrimmed("focus")?.lowercase()
        val player = optTrimmed("player")
        val effectiveQuery = rawQuery.ifEmpty {
            listOfNotNull(artist, title, album).joinToString(" ")
        }
        val focusMimeType = when (focus) {
            "artist" -> MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE
            "track", "song", "audio" -> MediaStore.Audio.Media.ENTRY_CONTENT_TYPE
            "album" -> MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE
            "playlist" -> "vnd.android.cursor.item/playlist"
            "any" -> null
            null -> when {
                title != null -> MediaStore.Audio.Media.ENTRY_CONTENT_TYPE
                album != null -> MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE
                artist != null -> MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE
                else -> null
            }
            else -> throw CommandFailure("invalid_params", "focus must be artist, track, album, playlist, or any")
        }
        return MediaSearchRequest(
            query = effectiveQuery,
            artist = artist,
            title = title,
            album = album,
            focusMimeType = focusMimeType,
            player = player,
        )
    }

    private fun playersPayload(players: List<MediaPlayerEntry>): JSONObject =
        JSONObject().put("players", JSONArray(players.map { it.name }))

    internal fun resolveTargetPlayer(
        players: List<MediaPlayerEntry>,
        requestedPlayer: String?,
        lastUsedPackage: String?,
    ): MediaPlayerEntry {
        if (players.isEmpty()) {
            throw CommandFailure("no_media_player", "No media player supporting search playback is available on this device.")
        }
        val namesSummary = players.joinToString(", ") { it.name }
        if (!requestedPlayer.isNullOrBlank()) {
            val needle = requestedPlayer.trim().lowercase()
            val exact = players.firstOrNull {
                it.name.lowercase() == needle || it.packageName.lowercase() == needle
            }
            if (exact != null) return exact
            val partial = players.firstOrNull {
                it.name.lowercase().contains(needle) ||
                    needle.contains(it.name.lowercase()) ||
                    it.packageName.lowercase().contains(needle)
            }
            if (partial != null) return partial
            throw CommandFailure(
                "unknown_player",
                "Player '$requestedPlayer' was not found. Available players: $namesSummary",
                playersPayload(players),
            )
        }
        players.firstOrNull { it.active }?.let { return it }
        if (!lastUsedPackage.isNullOrBlank()) {
            players.firstOrNull { it.packageName == lastUsedPackage }?.let { return it }
        }
        if (players.size == 1) return players.first()
        throw CommandFailure(
            "player_required",
            "No last-used player is recorded. Available players: $namesSummary. Ask the user which player to use.",
            playersPayload(players),
        )
    }

    internal fun discoverPlayers(context: Context): List<MediaPlayerEntry> {
        val pm = context.packageManager
        val activeSearchPkgs = getActiveSessions(context)
            .filter { ((it.playbackState?.actions ?: 0L) and PlaybackState.ACTION_PLAY_FROM_SEARCH) != 0L }
            .map { it.packageName }
            .toSet()

        val found = linkedMapOf<String, MediaPlayerEntry>()
        val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
        val activities = pm.queryIntentActivities(searchIntent, 0)
        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == context.packageName || pkg in found) continue
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().trim()
            }.getOrNull().orEmpty().ifEmpty { pkg }
            found[pkg] = MediaPlayerEntry(packageName = pkg, name = label, active = pkg in activeSearchPkgs)
        }
        for (pkg in activeSearchPkgs) {
            if (pkg == context.packageName || pkg in found) continue
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().trim()
            }.getOrNull().orEmpty().ifEmpty { pkg }
            found[pkg] = MediaPlayerEntry(packageName = pkg, name = label, active = true)
        }
        return found.values.toList()
    }

    private fun getActiveSessions(context: Context): List<MediaController> {
        val manager = context.getSystemService(MediaSessionManager::class.java)
            ?: throw CommandFailure("unavailable", "media service unavailable")
        return try {
            manager.getActiveSessions(ComponentName(context, MediaAccessService::class.java))
        } catch (_: SecurityException) {
            throw CommandFailure(CommandPermissions.REQUIRED, "Allow notification access for Echo Muse in Android Settings")
        }
    }

    fun listPlayers(context: Context): JSONObject {
        val players = discoverPlayers(context)
        val lastPkg = loadLastPlayer(context)
        val lastName = players.firstOrNull { it.packageName == lastPkg }?.name
        val arr = JSONArray()
        for (p in players) {
            arr.put(
                JSONObject()
                    .put("name", p.name)
                    .put("package", p.packageName)
                    .put("active", p.active),
            )
        }
        return JSONObject()
            .put("players", arr)
            .put("last_used", lastName ?: JSONObject.NULL)
    }

    fun execute(context: Context, name: String): JSONObject {
        if (name == LIST_PLAYERS) return listPlayers(context)
        val sessions = getActiveSessions(context)
        val controller = selectSession(sessions) { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: throw CommandFailure("no_active_media_session", "no active media session")
        val state = controller.playbackState
        val payload = JSONObject().put("package", controller.packageName)
        if (name == "media.now_playing") {
            val metadata = controller.metadata
            val status = when (state?.state) {
                PlaybackState.STATE_PLAYING -> "playing"
                PlaybackState.STATE_PAUSED -> "paused"
                PlaybackState.STATE_STOPPED -> "stopped"
                PlaybackState.STATE_BUFFERING -> "buffering"
                PlaybackState.STATE_ERROR -> "error"
                else -> "unknown"
            }
            return payload.put("state", status)
                .put("title", metadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
                .put("artist", metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST))
        }
        if (state == null) throw CommandFailure("unavailable", "playback state unavailable")
        if ((name == "media.play" && state.state == PlaybackState.STATE_PLAYING) ||
            (name == "media.pause" && state.state == PlaybackState.STATE_PAUSED)
        ) return payload.put("result", "already in requested state")
        val actionMask = supportedActionMask(name)
            ?: throw CommandFailure("unsupported", "unknown media command")
        if (state.actions and actionMask == 0L) throw CommandFailure("unsupported", "player does not support $name")
        val controls = controller.transportControls
        when (name) {
            "media.play" -> controls.play()
            "media.pause" -> controls.pause()
            "media.next" -> controls.skipToNext()
            "media.previous" -> controls.skipToPrevious()
        }
        return payload.put("result", "sent")
    }

    suspend fun executePlaySearch(context: Context, params: JSONObject): JSONObject {
        val req = buildSearchRequest(params)
        val players = discoverPlayers(context)
        val target = resolveTargetPlayer(players, req.player, loadLastPlayer(context))

        val extras = Bundle().apply {
            if (req.query.isNotEmpty()) putString(SearchManager.QUERY, req.query)
            req.focusMimeType?.let { putString(MediaStore.EXTRA_MEDIA_FOCUS, it) }
            req.artist?.let { putString(MediaStore.EXTRA_MEDIA_ARTIST, it) }
            req.title?.let { putString(MediaStore.EXTRA_MEDIA_TITLE, it) }
            req.album?.let { putString(MediaStore.EXTRA_MEDIA_ALBUM, it) }
        }

        fun findSearchController(pkg: String): MediaController? =
            getActiveSessions(context).firstOrNull { ctrl ->
                ctrl.packageName == pkg &&
                    ((ctrl.playbackState?.actions ?: 0L) and PlaybackState.ACTION_PLAY_FROM_SEARCH) != 0L
            }

        findSearchController(target.packageName)?.let { controller ->
            Log.i("EchoMuse", "MediaControls.playSearch via MediaSession: pkg=${target.packageName} query='${req.query}'")
            controller.transportControls.playFromSearch(req.query, extras)
            rememberLastPlayer(context, target.packageName)
            return JSONObject()
                .put("player", target.name)
                .put("package", target.packageName)
                .put("method", "media_session")
                .put("query", req.query)
                .put("result", "sent")
        }

        // Prefer headless MediaBrowserService connection to avoid launching heavy UI Activities on low-RAM devices.
        val browserComponent = findBrowserServiceComponent(context, target.packageName)
        if (browserComponent != null) {
            Log.i("EchoMuse", "MediaControls.playSearch connecting headless MediaBrowserService: $browserComponent")
            val headlessResult = tryPlayViaMediaBrowser(
                context = context,
                serviceComponent = browserComponent,
                target = target,
                query = req.query,
                extras = extras,
                findActiveController = { findSearchController(target.packageName) },
            )
            if (headlessResult != null) {
                return headlessResult
            }
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(target.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage(target.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtras(extras)
            putExtra(SearchManager.QUERY, req.query)
        }

        Log.i("EchoMuse", "MediaControls.playSearch launching player: pkg=${target.packageName} query='${req.query}'")
        try {
            context.startActivity(launchIntent)
        } catch (e: Exception) {
            val namesSummary = players.joinToString(", ") { it.name }
            throw CommandFailure(
                "player_launch_failed",
                "Could not launch ${target.name} (${e.message ?: "error"}). Available players: $namesSummary",
                playersPayload(players),
            )
        }

        val deadline = SystemClock.elapsedRealtime() + LAUNCH_WAIT_TIMEOUT_MS
        var launchedController: MediaController? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(LAUNCH_POLL_INTERVAL_MS)
            launchedController = findSearchController(target.packageName)
            if (launchedController != null) break
        }

        if (launchedController == null) {
            bringEchoMuseToFront(context)
            val namesSummary = players.joinToString(", ") { it.name }
            throw CommandFailure(
                "player_launch_failed",
                "Launched ${target.name}, but its media session did not become ready in time. Available players: $namesSummary",
                playersPayload(players),
            )
        }

        Log.i("EchoMuse", "MediaControls.playSearch session ready after launch: pkg=${target.packageName} query='${req.query}'")
        delay(COLD_LAUNCH_SETTLE_MS)
        val readyController = findSearchController(target.packageName) ?: launchedController
        readyController.transportControls.playFromSearch(req.query, extras)
        rememberLastPlayer(context, target.packageName)

        // Wait for playback to actually start; some players load the track into PAUSED state on cold start.
        val playDeadline = SystemClock.elapsedRealtime() + PLAYBACK_CONFIRM_TIMEOUT_MS
        var kickedPlay = false
        var retriedSearch = false
        var startedPlaying = false
        val searchSentAt = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() < playDeadline) {
            delay(LAUNCH_POLL_INTERVAL_MS)
            val ctrl = findSearchController(target.packageName) ?: continue
            val st = ctrl.playbackState?.state
            if (st == PlaybackState.STATE_PLAYING) {
                startedPlaying = true
                break
            }
            val elapsedSinceSearch = SystemClock.elapsedRealtime() - searchSentAt
            val hasMetadata = !ctrl.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
            if (st == PlaybackState.STATE_PAUSED && hasMetadata && !kickedPlay && elapsedSinceSearch >= 1_500L) {
                Log.i("EchoMuse", "MediaControls.playSearch track loaded in PAUSED state; kicking play()")
                ctrl.transportControls.play()
                kickedPlay = true
            } else if (!hasMetadata && !retriedSearch && elapsedSinceSearch >= 3_000L) {
                Log.i("EchoMuse", "MediaControls.playSearch retrying playFromSearch after cold launch settle")
                ctrl.transportControls.playFromSearch(req.query, extras)
                retriedSearch = true
            }
        }

        delay(RETURN_TO_FOREGROUND_DELAY_MS)
        bringEchoMuseToFront(context)

        return JSONObject()
            .put("player", target.name)
            .put("package", target.packageName)
            .put("method", "launched_media_session")
            .put("query", req.query)
            .put("playing", startedPlaying)
            .put("result", "sent")
    }

    private fun findBrowserServiceComponent(context: Context, packageName: String): ComponentName? {
        val intent = Intent(BROWSER_SERVICE_ACTION).setPackage(packageName)
        val services = context.packageManager.queryIntentServices(intent, 0)
        val info = services.firstOrNull { it.serviceInfo?.exported == true }?.serviceInfo ?: return null
        return ComponentName(info.packageName, info.name)
    }

    private suspend fun tryPlayViaMediaBrowser(
        context: Context,
        serviceComponent: ComponentName,
        target: MediaPlayerEntry,
        query: String,
        extras: Bundle,
        findActiveController: () -> MediaController?,
    ): JSONObject? {
        val tokenDeferred = CompletableDeferred<MediaSession.Token?>()
        var browser: MediaBrowser? = null
        try {
            withContext(Dispatchers.Main) {
                val callback = object : MediaBrowser.ConnectionCallback() {
                    override fun onConnected() {
                        val tok = runCatching { browser?.sessionToken }.getOrNull()
                        if (!tokenDeferred.isCompleted) tokenDeferred.complete(tok)
                    }

                    override fun onConnectionFailed() {
                        if (!tokenDeferred.isCompleted) tokenDeferred.complete(null)
                    }

                    override fun onConnectionSuspended() {
                        if (!tokenDeferred.isCompleted) tokenDeferred.complete(null)
                    }
                }
                val b = MediaBrowser(context.applicationContext, serviceComponent, callback, null)
                browser = b
                b.connect()
            }

            val token = withTimeoutOrNull(BROWSER_CONNECT_TIMEOUT_MS) { tokenDeferred.await() }
            val controller = if (token != null) {
                MediaController(context.applicationContext, token)
            } else {
                // Even if onGetRoot rejected our package, binding the service may have initialized its MediaSession.
                delay(600L)
                findActiveController()
            } ?: return null

            Log.i("EchoMuse", "MediaControls.playSearch via headless MediaBrowser: pkg=${target.packageName} query='$query'")
            controller.transportControls.playFromSearch(query, extras)
            rememberLastPlayer(context, target.packageName)

            val playDeadline = SystemClock.elapsedRealtime() + PLAYBACK_CONFIRM_TIMEOUT_MS
            var kickedPlay = false
            var startedPlaying = false
            val searchSentAt = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() < playDeadline) {
                delay(LAUNCH_POLL_INTERVAL_MS)
                val ctrl = findActiveController() ?: controller
                val st = ctrl.playbackState?.state
                if (st == PlaybackState.STATE_PLAYING) {
                    startedPlaying = true
                    break
                }
                val elapsed = SystemClock.elapsedRealtime() - searchSentAt
                val hasMetadata = !ctrl.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
                if (st == PlaybackState.STATE_PAUSED && hasMetadata && !kickedPlay && elapsed >= 1_500L) {
                    Log.i("EchoMuse", "MediaControls.playSearch (headless) kicking play() from PAUSED")
                    ctrl.transportControls.play()
                    kickedPlay = true
                }
            }

            return JSONObject()
                .put("player", target.name)
                .put("package", target.packageName)
                .put("method", "media_browser")
                .put("query", query)
                .put("playing", startedPlaying)
                .put("result", "sent")
        } catch (e: Exception) {
            Log.w("EchoMuse", "Headless MediaBrowser launch failed for ${target.packageName}: ${e.message}")
            return null
        } finally {
            browser?.let { b ->
                runCatching {
                    withContext(Dispatchers.Main) {
                        if (b.isConnected) b.disconnect()
                    }
                }
            }
        }
    }

    private fun bringEchoMuseToFront(context: Context) {
        try {
            val returnIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                )
            }
            context.startActivity(returnIntent)
        } catch (e: Exception) {
            Log.w("EchoMuse", "Could not return Echo Muse to foreground: ${e.message}")
        }
    }
}
