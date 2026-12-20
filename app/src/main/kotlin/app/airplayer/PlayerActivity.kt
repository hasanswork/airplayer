package app.airplayer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The player. Built for a slow box and very large files:
 *  - video is decoded by the box's hardware decoder straight onto a SurfaceView;
 *  - while a seek key is held, only the newest target is sent to the decoder and it lands on
 *    key frames, so the picture keeps up instead of queueing hundreds of seeks;
 *  - the memory buffer is capped so a high-bitrate file cannot exhaust the 2 GB of RAM.
 */
class PlayerActivity : Activity(), Player.Listener, AnalyticsListener {
    private lateinit var player: ExoPlayer
    private lateinit var pv: PlayerView
    private lateinit var top: View
    private lateinit var bottom: View
    private lateinit var titleView: TextView
    private lateinit var clock: TextView
    private lateinit var timeView: TextView
    private lateinit var durView: TextView
    private lateinit var stateView: TextView
    private lateinit var bubble: TextView
    private lateinit var errorView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var bar: SeekBarView

    private val ui = Handler(Looper.getMainLooper())
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.US)
    private var uris = ArrayList<String>()
    private var titles = HashMap<String, String>()
    private var started = false

    // Settings
    private var exactSeek = false
    private var turboScrub = true

    // Seek state. `target` is where the user wants to be; the player catches up with it.
    private var target = -1L
    private var targetForward = true
    private var pending = false
    private var inFlight = false
    private var sentAt = 0L
    private var holding = false
    private var holdKey = 0
    private var holdStart = 0L
    private var lastRepeat = 0L
    private var scrubFrom = 0L
    private var scrubModeOn = false
    private var wasPlaying = true

    // Diagnostics for the info dialog
    private var videoDecoder = ""
    private var audioDecoder = ""
    private var dropped = 0
    private var lastSave = 0L

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.player)
        pv = findViewById(R.id.pv)
        top = findViewById(R.id.top)
        bottom = findViewById(R.id.bottom)
        titleView = findViewById(R.id.title)
        clock = findViewById(R.id.clock)
        timeView = findViewById(R.id.time)
        durView = findViewById(R.id.dur)
        stateView = findViewById(R.id.state)
        bubble = findViewById(R.id.bubble)
        errorView = findViewById(R.id.error)
        spinner = findViewById(R.id.spinner)
        bar = findViewById(R.id.bar)
        bar.onSeek = { pos, done -> touchSeek(pos, done) }
        findViewById<View>(R.id.root).setOnClickListener { if (bottom.visibility == View.VISIBLE) togglePlay() else showControls() }

        val p = Store.prefs(this)
        exactSeek = p.getBoolean("exactSeek", false)
        turboScrub = p.getBoolean("turboScrub", true)

        val renderers = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
        val load = DefaultLoadControl.Builder()
            // Start showing picture after 0.3 s of data: a seek feels instant.
            .setBufferDurationsMs(15_000, 30_000, 300, 800)
            .setTargetBufferBytes(40 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(0, false)
            .build()
        val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        player = ExoPlayer.Builder(this, renderers)
            .setLoadControl(load)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, extractors))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.addListener(this)
        player.addAnalyticsListener(this)
        pv.player = player
        pv.resizeMode = p.getInt("aspect", AspectRatioFrameLayout.RESIZE_MODE_FIT)
        open(intent)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        savePosition()
        intent = i
        open(i)
    }

    private fun open(i: Intent) {
        val data = i.data
        if (data == null) { finish(); return }
        val first = normalize(data).toString()
        val list = i.getStringArrayListExtra("playlist")
        uris = if (list != null && list.contains(first)) list else arrayListOf(first)
        titles.clear()
        val items = ArrayList<MediaItem>(uris.size)
        val subsCache = HashMap<String, Array<String>?>()
        for (u in uris) items.add(mediaItem(Uri.parse(u), subsCache))
        errorView.visibility = View.GONE
        target = -1; pending = false; inFlight = false
        player.setMediaItems(items, uris.indexOf(first), Store.resumePos(this, first).takeIf { it > 0 } ?: C.TIME_UNSET)
        player.prepare()
        player.playWhenReady = true
        started = true
        showControls()
    }

    /** file:///… for plain paths, so a file keeps one resume position however it was opened. */
    private fun normalize(u: Uri): Uri = if (u.scheme == null && u.path != null) Uri.fromFile(File(u.path!!)) else u

    private fun mediaItem(u: Uri, subsCache: HashMap<String, Array<String>?>): MediaItem {
        val b = MediaItem.Builder().setUri(u).setMediaId(u.toString())
        if (u.scheme == "file") {
            val f = File(u.path ?: "")
            titles[u.toString()] = f.name
            // Subtitle files that sit next to the video and share its name.
            val dir = f.parentFile
            if (dir != null) {
                val names = subsCache.getOrPut(dir.path) { dir.list { _, n -> SUB_EXT.any { n.endsWith(it, true) } } }
                val base = f.nameWithoutExtension
                val subs = names?.filter { it.startsWith(base, true) }?.take(8)?.map { n ->
                    val mime = when {
                        n.endsWith(".srt", true) -> MimeTypes.APPLICATION_SUBRIP
                        n.endsWith(".vtt", true) -> MimeTypes.TEXT_VTT
                        else -> MimeTypes.TEXT_SSA
                    }
                    val tag = n.substring(base.length).substringBeforeLast('.').trim('.', ' ', '_', '-')
                    MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(File(dir, n)))
                        .setMimeType(mime).setLabel(if (tag.isEmpty()) "External" else tag)
                        .setLanguage(tag.takeIf { it.length in 2..3 }).build()
                }
                if (!subs.isNullOrEmpty()) b.setSubtitleConfigurations(subs)
            }
        }
        return b.build()
    }

    private fun currentUri(): String? = player.currentMediaItem?.mediaId

    private fun currentTitle(): String {
        val u = currentUri() ?: return ""
        titles[u]?.let { return it }
        val uri = Uri.parse(u)
        var name: String? = null
        if (uri.scheme == "content") {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) name = c.getString(0)
                }
            } catch (_: Exception) {
            }
        }
        val t = name ?: uri.lastPathSegment ?: u
        titles[u] = t
        return t
    }

    // ---------------------------------------------------------------- seeking

    private fun duration(): Long = player.duration.let { if (it == C.TIME_UNSET) -1 else it }

    /** Where the user is: the pending target while a seek is under way, else the real position. */
    private fun shownPos(): Long = if (target >= 0) target else player.currentPosition

    private fun clampPos(p: Long): Long {
        val d = duration()
        return if (d > 0) p.coerceIn(0, maxOf(0, d - 1500)) else maxOf(0, p)
    }

    /** Asks for a new position. Only the newest request reaches the decoder. */
    private fun seekTo(pos: Long, forward: Boolean, final: Boolean) {
        target = clampPos(pos)
        targetForward = forward
        pending = true
        pump(final)
        refresh()
    }

    private fun pump(final: Boolean) {
        if (!pending) return
        val now = SystemClock.uptimeMillis()
        // Wait for the previous seek to show its frame; give up waiting after 600 ms.
        if (inFlight && !final && now - sentAt < 600) return
        pending = false
        inFlight = true
        sentAt = now
        // Land on a key frame when one is close enough (instant); otherwise decode to the exact
        // spot, so a file with few key frames never jumps a minute for a 10 second step.
        val near = if (holding && !final) 3_000_000L else 2_000_000L
        val far = if (holding && !final) 20_000_000L else 8_000_000L
        player.setSeekParameters(
            when {
                exactSeek && final -> SeekParameters.EXACT
                targetForward -> SeekParameters(near, far)
                else -> SeekParameters(far, near)
            }
        )
        player.seekTo(target)
        ui.removeCallbacks(pumpLater)
        ui.postDelayed(pumpLater, 620)
    }

    private val pumpLater = Runnable { seekLanded(false) }

    /** The decoder showed the frame for the last seek (or took too long): send the next one. */
    private fun seekLanded(rendered: Boolean) {
        if (!inFlight && !pending) return
        if (rendered) inFlight = false
        if (pending) pump(!rendered)
        else if (rendered || SystemClock.uptimeMillis() - sentAt > 3000) {
            inFlight = false
            if (!holding) { target = -1; bubble.visibility = View.GONE }
        }
        refresh()
    }

    private fun setScrubMode(on: Boolean) {
        if (scrubModeOn == on) return
        scrubModeOn = on
        if (turboScrub) try { player.setScrubbingModeEnabled(on) } catch (_: Throwable) {}
    }

    private fun step(code: Int, e: KeyEvent): Boolean {
        val forward = code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        val dir = if (forward) 1 else -1
        val now = SystemClock.uptimeMillis()
        if (e.repeatCount == 0) {
            holdKey = code; holdStart = now; lastRepeat = now
            scrubFrom = player.currentPosition
            val tap = if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) 10_000L else 30_000L
            seekTo(shownPos() + dir * tap, forward, false)
        } else {
            if (!holding) { holding = true; setScrubMode(true) }
            // Speed grows the longer the key is held, and scales with the length of the video.
            val held = now - holdStart
            val rate = when {
                held < 1200 -> 60.0
                held < 3000 -> 240.0
                held < 6000 -> 720.0
                else -> 1800.0
            }
            val d = duration()
            val scale = if (d > 0) (d / 7_200_000.0).coerceIn(0.08, 3.0) else 1.0
            val dt = (now - lastRepeat).coerceIn(10, 250)
            lastRepeat = now
            seekTo(shownPos() + (dir * rate * scale * dt).toLong(), forward, false)
        }
        showBubble()
        showControls()
        return true
    }

    private fun stepEnd() {
        if (!holding) return
        holding = false
        setScrubMode(false)
        // Land on the final spot (exactly, when exact seeking is switched on).
        pending = true
        pump(true)
        showControls()
    }

    private fun showBubble() {
        if (target < 0) return
        val diff = target - scrubFrom
        val sign = if (diff >= 0) "+" else "−"
        bubble.text = "${fmtTime(target)}   $sign${fmtTime(kotlin.math.abs(diff))}"
        bubble.visibility = View.VISIBLE
    }

    private fun jump(delta: Long) {
        scrubFrom = player.currentPosition
        seekTo(shownPos() + delta, delta > 0, true)
        showBubble(); showControls()
    }

    private fun jumpToFraction(f: Double) {
        val d = duration()
        if (d <= 0) return
        scrubFrom = player.currentPosition
        val t = (d * f).toLong()
        seekTo(t, t > scrubFrom, true)
        showBubble(); showControls()
    }

    private fun touchSeek(pos: Long, done: Boolean) {
        if (!holding) { holding = true; scrubFrom = player.currentPosition; setScrubMode(true) }
        seekTo(pos, pos > player.currentPosition, false)
        showBubble(); showControls()
        if (done) stepEnd()
    }

    // ------------------------------------------------------------------- keys

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> return step(code, e)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { if (e.repeatCount == 0) togglePlay(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); showControls(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); showControls(); return true }
            KeyEvent.KEYCODE_MEDIA_STOP -> { finish(); return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> { if (e.repeatCount == 0) menu(); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_INFO -> {
                if (e.repeatCount == 0) { if (bottom.visibility == View.VISIBLE) hideControls() else showControls() }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (player.hasNextMediaItem()) { savePosition(); player.seekToNextMediaItem() }; return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (player.hasPreviousMediaItem()) { savePosition(); player.seekToPreviousMediaItem() }; return true }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { jump(600_000); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { jump(-600_000); return true }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> { jumpToFraction((code - KeyEvent.KEYCODE_0) / 10.0); return true }
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> { jumpToFraction((code - KeyEvent.KEYCODE_NUMPAD_0) / 10.0); return true }
        }
        return super.onKeyDown(code, e)
    }

    override fun onKeyUp(code: Int, e: KeyEvent): Boolean {
        if (code == holdKey && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT ||
                code == KeyEvent.KEYCODE_MEDIA_REWIND || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        ) { stepEnd(); return true }
        return super.onKeyUp(code, e)
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_HOVER_MOVE) showControls()
        return super.onGenericMotionEvent(e)
    }

    private fun togglePlay() {
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (player.playWhenReady) player.pause() else player.play()
        showControls()
    }

    // --------------------------------------------------------------- controls

    private val hide = Runnable { if (player.isPlaying && !holding) hideControls() else scheduleHide() }
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            val now = SystemClock.uptimeMillis()
            if (now - lastSave > 5000) { lastSave = now; savePosition() }
            ui.postDelayed(this, if (bottom.visibility == View.VISIBLE) 500 else 1000)
        }
    }

    private fun scheduleHide() {
        ui.removeCallbacks(hide)
        ui.postDelayed(hide, 4000)
    }

    private fun showControls() {
        top.visibility = View.VISIBLE
        bottom.visibility = View.VISIBLE
        refresh()
        scheduleHide()
    }

    private fun hideControls() {
        top.visibility = View.GONE
        bottom.visibility = View.GONE
        if (target < 0) bubble.visibility = View.GONE
    }

    private fun refresh() {
        if (bottom.visibility != View.VISIBLE) return
        val d = duration()
        val pos = shownPos()
        timeView.text = fmtTime(pos)
        durView.text = if (d > 0) fmtTime(d) else "--:--"
        bar.set(pos, player.bufferedPosition, d, target >= 0)
        stateView.text = if (player.playWhenReady) "▶" else "❚❚"
        titleView.text = currentTitle()
        clock.text = clockFmt.format(Date())
    }

    // ------------------------------------------------------------------- menu

    private fun dialog() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun menu() {
        val speed = player.playbackParameters.speed
        val names = arrayOf(
            "Audio track", "Subtitles", "Speed: ${speed}x", "Picture: ${ASPECT_NAMES[aspectIndex()]}",
            "Seeking: ${if (exactSeek) "exact (slower)" else "fast (key frames)"}",
            "Turbo scrubbing: ${if (turboScrub) "on" else "off"}",
            "Start from the beginning", "File info",
        )
        dialog().setItems(names) { _, w ->
            when (w) {
                0 -> trackMenu(C.TRACK_TYPE_AUDIO)
                1 -> trackMenu(C.TRACK_TYPE_TEXT)
                2 -> speedMenu()
                3 -> {
                    val next = (aspectIndex() + 1) % ASPECTS.size
                    pv.resizeMode = ASPECTS[next]
                    Store.prefs(this).edit().putInt("aspect", ASPECTS[next]).apply()
                }
                4 -> { exactSeek = !exactSeek; Store.prefs(this).edit().putBoolean("exactSeek", exactSeek).apply() }
                5 -> { turboScrub = !turboScrub; Store.prefs(this).edit().putBoolean("turboScrub", turboScrub).apply() }
                6 -> { scrubFrom = player.currentPosition; seekTo(0, false, true) }
                7 -> info()
            }
        }.show()
    }

    private fun aspectIndex(): Int = ASPECTS.indexOf(pv.resizeMode).coerceAtLeast(0)

    private fun speedMenu() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val cur = speeds.indexOfFirst { it == player.playbackParameters.speed }
        dialog().setTitle("Speed").setSingleChoiceItems(speeds.map { "${it}x" }.toTypedArray(), cur) { d, w ->
            player.setPlaybackSpeed(speeds[w]); d.dismiss()
        }.show()
    }

    private fun trackMenu(type: Int) {
        val groups = player.currentTracks.groups.filter { it.type == type && it.length > 0 }
        val text = type == C.TRACK_TYPE_TEXT
        val names = ArrayList<String>()
        if (text) names.add("Off")
        for ((n, g) in groups.withIndex()) names.add(describe(g.getTrackFormat(0), n + 1, g.isTrackSupported(0)))
        if (names.isEmpty()) { dialog().setMessage("No tracks of this kind in the file.").show(); return }
        var cur = groups.indexOfFirst { it.isSelected }
        if (text) cur += 1
        dialog().setTitle(if (text) "Subtitles" else "Audio track")
            .setSingleChoiceItems(names.toTypedArray(), cur) { d, w ->
                val b = player.trackSelectionParameters.buildUpon()
                if (text && w == 0) b.clearOverridesOfType(type).setTrackTypeDisabled(type, true)
                else {
                    val g = groups[if (text) w - 1 else w]
                    b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
                }
                player.trackSelectionParameters = b.build()
                d.dismiss()
            }.show()
    }

    private fun describe(f: Format, n: Int, supported: Boolean): String {
        val parts = ArrayList<String>()
        f.label?.let { parts.add(it) }
        f.language?.takeIf { it != "und" }?.let { parts.add(Locale(it).displayLanguage.ifEmpty { it }) }
        (f.codecs ?: f.sampleMimeType?.substringAfter('/'))?.let { parts.add(it) }
        if (f.channelCount > 0) parts.add(
            when (f.channelCount) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "${f.channelCount} ch" }
        )
        val s = if (parts.isEmpty()) "Track $n" else "$n. " + parts.joinToString(" · ")
        return if (supported) s else "$s (not supported)"
    }

    private fun info() {
        val sb = StringBuilder()
        val v = player.videoFormat
        val a = player.audioFormat
        sb.append(currentTitle()).append("\n\n")
        if (v != null) {
            sb.append("Video: ${v.sampleMimeType?.substringAfter('/')} ${v.width}x${v.height}")
            if (v.frameRate > 0) sb.append(String.format(" %.2f fps", v.frameRate))
            if (v.bitrate > 0) sb.append(String.format(" %.1f Mbps", v.bitrate / 1e6))
            sb.append("\nDecoder: $videoDecoder\nDropped frames: $dropped\n\n")
        }
        if (a != null) {
            sb.append("Audio: ${a.sampleMimeType?.substringAfter('/')} ${a.channelCount} ch ${a.sampleRate} Hz")
            sb.append("\nDecoder: $audioDecoder\n\n")
        }
        sb.append("Length: ${fmtTime(duration())}")
        dialog().setTitle("File info").setMessage(sb.toString()).setPositiveButton("OK", null).show()
    }

    // ---------------------------------------------------------------- player

    override fun onPlaybackStateChanged(state: Int) {
        spinner.visibility = if (state == Player.STATE_BUFFERING && !holding) View.VISIBLE else View.GONE
        if (state == Player.STATE_READY) seekLanded(true)
        if (state == Player.STATE_ENDED) {
            currentUri()?.let { Store.remember(this, it, currentTitle(), 0, duration()) }
            finish()
        }
        refresh()
    }

    override fun onRenderedFirstFrame() = seekLanded(true)

    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)
            android.util.Log.d("AirPlayer", "seek reason=$reason from=${old.positionMs} to=${new.positionMs} target=$target")
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        refresh()
        if (isPlaying) scheduleHide() else showControls()
    }

    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
        target = -1; pending = false; inFlight = false
        dropped = 0
        bubble.visibility = View.GONE
        showControls()
    }

    override fun onTracksChanged(tracks: Tracks) {
        // Say so when the box cannot decode the picture at all, instead of showing black.
        val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (video.isNotEmpty() && video.none { it.isSelected }) {
            val f = video[0].getTrackFormat(0)
            showError("This box cannot decode the video (${f.sampleMimeType?.substringAfter('/')} ${f.width}x${f.height}). Playing sound only.")
        }
    }

    override fun onPlayerError(e: PlaybackException) {
        showError("Cannot play this file.\n${e.errorCodeName}\n${e.cause?.message ?: e.message ?: ""}".trim())
        showControls()
    }

    private fun showError(msg: String) {
        errorView.text = msg
        errorView.visibility = View.VISIBLE
        ui.postDelayed({ errorView.visibility = View.GONE }, 9000)
    }

    override fun onVideoDecoderInitialized(
        t: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
    ) { videoDecoder = decoderName }

    override fun onAudioDecoderInitialized(
        t: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
    ) { audioDecoder = decoderName }

    override fun onVideoInputFormatChanged(t: AnalyticsListener.EventTime, format: Format, r: DecoderReuseEvaluation?) {}

    override fun onDroppedVideoFrames(t: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        dropped += droppedFrames
    }

    private fun savePosition() {
        if (!started) return
        val u = currentUri() ?: return
        val d = duration()
        val pos = player.currentPosition
        if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) return
        if (d in 1..59_999) return // short clips are not worth resuming
        if (d <= 0 && pos <= 0) return // nothing loaded yet, or the file could not be opened
        Store.remember(this, u, currentTitle(), pos, d)
    }

    override fun onStart() {
        super.onStart()
        ui.post(tick)
    }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacksAndMessages(null)
        savePosition()
        wasPlaying = player.playWhenReady
        player.pause()
        // Another app may need the hardware decoder; a TV box has only a few.
        if (isFinishing.not()) player.stop()
    }

    override fun onRestart() {
        super.onRestart()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (wasPlaying) player.play()
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        pv.player = null
        player.release()
    }

    companion object {
        private val SUB_EXT = arrayOf(".srt", ".ass", ".ssa", ".vtt")
        private val ASPECTS = intArrayOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT, AspectRatioFrameLayout.RESIZE_MODE_FILL, AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        )
        private val ASPECT_NAMES = arrayOf("fit", "stretch", "zoom")
    }
}
