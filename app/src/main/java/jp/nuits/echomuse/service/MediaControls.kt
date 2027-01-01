package jp.nuits.echomuse.service

import android.app.NotificationManager
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.service.notification.NotificationListenerService
import android.util.Log
import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject

// Android grants session access to enabled notification listeners. No notification callbacks are needed.
class MediaAccessService : NotificationListenerService()

internal data class NowPlayingInfo(
    val title: String = "",
    val artist: String = "",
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
        val info = synchronized(lock) {
            extractNowPlaying(controllers)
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
)

internal object MediaControls {
    const val PLAY_SEARCH = "media.play_search"
    private const val AMAZON_MUSIC_PKG = "com.amazon.mp3"

    val descriptions = mapOf(
        "media.play" to "Play or resume the active Android media player.",
        "media.pause" to "Pause the active Android media player.",
        "media.next" to "Skip to the next track in the active player.",
        "media.previous" to "Skip to the previous track in the active player.",
        "media.now_playing" to "Get playback state, track title and artist from the active player when available.",
    )

    fun hasAccess(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(ComponentName(context, MediaAccessService::class.java)) == true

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
        )
    }

    fun execute(context: Context, name: String, params: JSONObject = JSONObject()): JSONObject {
        if (name == PLAY_SEARCH) {
            return executePlaySearch(context, buildSearchRequest(params))
        }
        val manager = context.getSystemService(MediaSessionManager::class.java)
            ?: throw CommandFailure("unavailable", "media service unavailable")
        val controller = try {
            val sessions = manager.getActiveSessions(ComponentName(context, MediaAccessService::class.java))
            selectSession(sessions) { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        } catch (_: SecurityException) {
            throw CommandFailure(CommandPermissions.REQUIRED, "Allow notification access for Echo Muse in Android Settings")
        } ?: throw CommandFailure("no_active_media_session", "no active media session")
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

    private fun executePlaySearch(context: Context, req: MediaSearchRequest): JSONObject {
        val extras = Bundle().apply {
            if (req.query.isNotEmpty()) putString(SearchManager.QUERY, req.query)
            req.focusMimeType?.let { putString(MediaStore.EXTRA_MEDIA_FOCUS, it) }
            req.artist?.let { putString(MediaStore.EXTRA_MEDIA_ARTIST, it) }
            req.title?.let { putString(MediaStore.EXTRA_MEDIA_TITLE, it) }
            req.album?.let { putString(MediaStore.EXTRA_MEDIA_ALBUM, it) }
        }

        val manager = context.getSystemService(MediaSessionManager::class.java)
            ?: throw CommandFailure("unavailable", "media service unavailable")
        val sessions = try {
            manager.getActiveSessions(ComponentName(context, MediaAccessService::class.java))
        } catch (_: SecurityException) {
            throw CommandFailure(CommandPermissions.REQUIRED, "Allow notification access for Echo Muse in Android Settings")
        }

        val searchController = sessions.firstOrNull { ctrl ->
            val actions = ctrl.playbackState?.actions ?: 0L
            actions and PlaybackState.ACTION_PLAY_FROM_SEARCH != 0L
        }
        if (searchController != null) {
            Log.i("EchoMuse", "MediaControls.playSearch via MediaSession: pkg=${searchController.packageName} query='${req.query}'")
            searchController.transportControls.playFromSearch(req.query, extras)
            return JSONObject()
                .put("package", searchController.packageName)
                .put("method", "media_session")
                .put("query", req.query)
                .put("result", "sent")
        }

        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtras(extras)
            putExtra(SearchManager.QUERY, req.query)
        }
        val pm = context.packageManager
        val amazonCandidate = Intent(intent).setPackage(AMAZON_MUSIC_PKG)
        val resolvedIntent = when {
            amazonCandidate.resolveActivity(pm) != null -> amazonCandidate
            intent.resolveActivity(pm) != null -> intent
            else -> throw CommandFailure("no_active_media_session", "no media player available for search playback")
        }
        val targetPkg = resolvedIntent.resolveActivity(pm)?.packageName ?: AMAZON_MUSIC_PKG
        Log.i("EchoMuse", "MediaControls.playSearch via Intent: pkg=$targetPkg query='${req.query}'")
        context.startActivity(resolvedIntent)
        return JSONObject()
            .put("package", targetPkg)
            .put("method", "intent")
            .put("query", req.query)
            .put("result", "sent")
    }
}
