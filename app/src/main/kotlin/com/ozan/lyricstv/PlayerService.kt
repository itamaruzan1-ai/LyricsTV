package com.ozan.lyricstv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.jqssun.airplay.audio.DmapParser
import io.github.jqssun.airplay.bridge.LogListener
import io.github.jqssun.airplay.bridge.NativeBridge
import io.github.jqssun.airplay.bridge.RaopCallbackHandler
import io.github.jqssun.airplay.discovery.MdnsService
import io.github.jqssun.airplay.discovery.NsdServiceManager
import java.security.SecureRandom
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the screen needs to know about one song. */
class Track(val title: String, val artist: String, val album: String, val metaDurationMs: Long) {
    @Volatile var cover: Cover? = null
    /** the moving cover of the album, if there is one */
    @Volatile var motion: java.io.File? = null
    var motionJob: Job? = null
    @Volatile var lyrics: Lyrics? = null
    /** true once every source has answered */
    @Volatile var searched = false
    /** nothing was found because there is no internet */
    @Volatile var offline = false
    /** the listener's own correction for this song */
    @Volatile var offsetMs = 0
    val key get() = "song:$title|$artist"
    var artJob: Job? = null
    var lyricsJob: Job? = null
    fun same(o: Track?) = o != null && title == o.title && artist == o.artist && album == o.album
}

/** What the screen draws from. */
interface Source {
    val track: Track?
    val clock: PlayClock
    val beat: Float
}

class PlayerService : Service(), RaopCallbackHandler, LogListener, Source {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var handle = 0L
    private var mdns: NsdServiceManager? = null
    private var wake: PowerManager.WakeLock? = null
    private lateinit var dacp: Dacp
    lateinit var devices: Devices
        private set
    lateinit var party: Party
        private set
    private var opened = false
    private lateinit var repo: LyricsRepo
    private lateinit var films: MotionCovers
    private lateinit var session: MediaSessionCompat
    private var focus: AudioFocusRequest? = null

    override val clock = PlayClock()
    /** main thread only */
    override var track: Track? = null
        private set
    var connections = 0
        private set
    var running = false
        private set
    private var next: Track? = null
    private var nextAt = 0L
    private var switchedAt = 0L
    private var artAt = 0L
    private var lastArt: Bitmap? = null
    private var reportedPlaying: Boolean? = null
    @Volatile private var volumeDb = 0f

    /** short beats, for animations */
    override var beat = 0f
        private set

    inner class LocalBinder : Binder() { val service get() = this@PlayerService }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        dacp = Dacp(this)
        getSystemService(android.net.ConnectivityManager::class.java).registerDefaultNetworkCallback(networks)
        registerReceiver(dreams, IntentFilter(Intent.ACTION_DREAMING_STARTED).apply { addAction(Intent.ACTION_DREAMING_STOPPED) })
        repo = LyricsRepo(cacheDir)
        films = MotionCovers(this)
        devices = Devices(Settings.of(this))
        party = Party(Settings.of(this))
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        session = MediaSessionCompat(this, "LyricsTV").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = dacp.send("play")
                override fun onPause() = dacp.send("pause")
                override fun onSkipToNext() = dacp.send("nextitem")
                override fun onSkipToPrevious() = dacp.send("previtem")
            }, main)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification())
        if (servedOn == null) servedOn = address(getSystemService(android.net.ConnectivityManager::class.java).activeNetwork)
        try {
            startServer()
        } catch (e: LinkageError) {
            fail("native code missing: $e")
        }
        return START_STICKY
    }

    fun togglePlay() = dacp.send(if (clock.playing) "pause" else "play")
    fun skip(forward: Boolean) = dacp.send(if (forward) "nextitem" else "previtem")

    fun restart() {
        stopServer()
        startServer()
    }

    private fun startServer() {
        if (running) return
        val prefs = Settings.of(this)
        val audio = getSystemService(AudioManager::class.java)
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lyricstv:server").apply { acquire() }
        val dns = NsdServiceManager(this).apply { acquireMulticastLock() }
        mdns = dns
        NativeBridge.nativeSetDefaultStreamValues(
            audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0,
            audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0)
        val name = Settings.name(prefs)
        handle = NativeBridge.nativeInit(this, mac(), name, filesDir.resolve("airplay.pem").absolutePath, true, false)
        if (handle == 0L) return fail("init")
        // A steady quarter second of buffer: the lyrics clock already accounts for it.
        NativeBridge.nativeServerAudioConfigure(handle, 250, 95, 0, true, true, true, false, false)
        NativeBridge.nativeSetH265Enabled(handle, false)
        NativeBridge.nativeSetCodecs(handle, true, true)
        NativeBridge.nativeSetHlsEnabled(handle, false)
        NativeBridge.nativeSetFeature(handle, NativeBridge.FT_MIRROR, false)
        NativeBridge.nativeSetFeature(handle, NativeBridge.FT_AUDIO, true)
        NativeBridge.nativeSetDisplaySize(handle, 1920, 1080, 60)
        var port = NativeBridge.nativeStart(handle, 7000)
        if (port < 0) port = NativeBridge.nativeStart(handle, 7100)
        if (port < 0) return fail("port")
        dns.register(listOf(
            MdnsService(NativeBridge.nativeGetRaopServiceName(handle) ?: name, "_raop._tcp", port,
                NativeBridge.nativeGetRaopTxtRecords(handle) ?: emptyMap()),
            MdnsService(NativeBridge.nativeGetServerName(handle) ?: name, "_airplay._tcp", port,
                NativeBridge.nativeGetAirplayTxtRecords(handle) ?: emptyMap()),
        ))
        running = true
        main.post(ticker)
    }

    private fun fail(what: String) {
        Log.e(TAG, "server failed: $what")
        stopServer()
    }

    private fun stopServer() {
        main.removeCallbacks(ticker)
        val h = handle
        handle = 0
        if (h != 0L) {
            NativeBridge.nativeStop(h)
            NativeBridge.nativeDestroy(h)
        }
        mdns?.release()
        mdns = null
        wake?.release()
        wake = null
        running = false
        connections = 0
        ended()
    }

    override fun onDestroy() {
        unregisterReceiver(dreams)
        getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(networks)
        stopServer()
        dacp.release()
        party.close()
        session.release()
        scope.cancel()
        super.onDestroy()
    }

    // ---------- the clock ----------

    private val tracker = BeatTracker()
    private var fast = 0f
    private var slow = 0f

    private val ticker = object : Runnable {
        override fun run() {
            val h = handle
            if (h == 0L) return
            party.update(track, connections > 0 && clock.playing)
            if (connections > 0 && party.listening) {
                val now = SystemClock.elapsedRealtime()
                if (!clock.playing) tracker.reset()
                else if (tracker.tick(NativeBridge.nativeServerAudioBass(h), now)) party.beat(tracker.strength, tracker.period, now)
            }
            if (connections > 0) {
                val now = SystemClock.elapsedRealtime()
                val switched = clock.tick(NativeBridge.nativeServerAudioPlayhead(h), now, NativeBridge.nativeServerAudioLevel(h) > 0.00003f)
                if (switched) {
                    switchedAt = now
                    if (next != null) commit()
                } else if (next != null && now - nextAt > 3200) commit()
                val v = NativeBridge.nativeServerAudioLevel(h)
                fast += (v - fast) * 0.45f
                slow += (v - slow) * 0.03f
                beat = maxOf(beat * 0.86f, if (slow > 0.004f) ((fast / slow - 1.12f) * 1.6f).coerceIn(0f, 1f) else 0f)
                if (reportedPlaying != clock.playing) {
                    // the phone was still connected and the screensaver came on during a pause
                    if (clock.playing && dreaming) comeForward()
                    report()
                }
                main.postDelayed(this, 16)
            } else main.postDelayed(this, 250)
        }
    }

    /** set by the screen while it is in front */
    @Volatile var visible = false
    private var dreaming = false
    private val dreams = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { dreaming = i.action == Intent.ACTION_DREAMING_STARTED }
    }

    /** Leaves the screensaver (or a dark screen) and brings the lyrics to the front. */
    private fun comeForward() {
        if (!Settings.of(this).getBoolean(Settings.AUTO_OPEN, true)) return
        runCatching {
            @Suppress("DEPRECATION")
            getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "lyricstv:screen").acquire(10_000)
        }
        val open = Runnable {
            if (!visible && connections > 0) runCatching {
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }.onFailure { Log.w(TAG, "open", it) }
        }
        open.run()
        // a closing screensaver can put the home screen back on top, so look once more
        main.postDelayed(open, 1500)
    }

    private fun commit() {
        val t = next ?: return
        next = null
        val old = track
        track = t
        if (old != null && old !== t) {
            old.artJob?.cancel()
            old.lyricsJob?.cancel()
            old.motionJob?.cancel()
        }
        if (t.motion == null && old != null && old.album.isNotBlank() && old.album == t.album && old.artist == t.artist) t.motion = old.motion
        film(t)
        report()
    }

    private fun ended() {
        track?.lyricsJob?.cancel()
        track?.motionJob?.cancel()
        next?.lyricsJob?.cancel()
        track = null
        next = null
        lastArt = null
        clock.reset()
        dacp.reset()
        session.isActive = false
        opened = false
        reportedPlaying = null
        focus?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        focus = null
    }

    private fun report() {
        reportedPlaying = clock.playing
        val t = track
        session.setMetadata(MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, t?.title.orEmpty())
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, t?.artist.orEmpty())
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, t?.album.orEmpty())
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, clock.durationMs).build())
        val now = SystemClock.elapsedRealtime()
        session.setPlaybackState(PlaybackStateCompat.Builder()
            .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
            .setState(if (clock.playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                clock.positionMs(now), if (clock.playing) 1f else 0f, now).build())
        getSystemService(NotificationManager::class.java).notify(1, notification())
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val t = track
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_lines).setContentIntent(open).setOngoing(true)
            .setContentTitle(t?.title ?: getString(R.string.app_name))
            .setContentText(t?.artist ?: getString(R.string.waiting)).build()
    }

    // ---------- from the iPhone (native threads) ----------

    override fun onConnectionInit() {
        main.post {
            connections++
        }
    }

    override fun onConnectionDestroy() {
        main.post {
            connections = (connections - 1).coerceAtLeast(0)
            if (connections == 0) {
                if (handle != 0L) NativeBridge.nativeServerAudioStop(handle)
                ended()
                getSystemService(NotificationManager::class.java).notify(1, notification())
            }
        }
    }

    override fun onAudioFormat(ct: Int, spf: Int, usingScreen: Boolean) {
        val h = handle
        if (h == 0L) return
        NativeBridge.nativeServerAudioStart(h)
        NativeBridge.nativeServerAudioFormat(h, ct, spf)
        applyVolume()
        main.post {
            session.isActive = true
            // once per visit, and only for a device that was let in
            if (!opened) {
                opened = true
                comeForward()
            }
            if (focus == null) {
                val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setOnAudioFocusChangeListener({ if (it == AudioManager.AUDIOFOCUS_LOSS) { focus = null; dacp.send("pause") } }, main)
                    .build()
                focus = f
                getSystemService(AudioManager::class.java).requestAudioFocus(f)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun onMetadata(data: ByteArray) {
        val map = DmapParser.parse(data)
        val flat = HashMap<String, Any>()
        fun put(m: Map<String, Any>) { for ((k, v) in m) if (v is Map<*, *>) put(v as Map<String, Any>) else flat[k] = v }
        put(map)
        val t = Track((flat["minm"] as? String).orEmpty().trim(), (flat["asar"] as? String).orEmpty().trim(),
            (flat["asal"] as? String).orEmpty().trim(), (flat["astm"] as? Long) ?: 0L)
        if (t.title.isEmpty()) return
        main.post { offer(t) }
    }

    private var servedOn: String? = null

    private fun address(n: android.net.Network?): String? {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val lp = cm.getLinkProperties(n ?: return null) ?: return null
        val v4 = lp.linkAddresses.filter { it.address is java.net.Inet4Address }.map { it.toString() }.sorted()
        return if (v4.isEmpty()) null else "$n $v4"
    }

    /**
     * The router or the streamer was restarted: the address may be new and every old
     * connection is dead, so start clean and announce again. The Wi-Fi also comes up later
     * than the app when the streamer starts.
     */
    private val networks = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: android.net.Network, lp: android.net.LinkProperties) { main.post { look(network) } }
        override fun onLost(network: android.net.Network) { main.post { servedOn = null } }
    }

    private fun look(n: android.net.Network) {
        val at = address(n) ?: return
        if (at == servedOn && running) return
        servedOn = at
        try { restart() } catch (e: LinkageError) { Log.w(TAG, "restart", e) }
    }

    private fun online(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork ?: return false)
            ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun offer(t: Track) {
        if (t.same(next)) return
        if (t.same(track)) {
            next = null
            return
        }
        val now = SystemClock.elapsedRealtime()
        next?.let { it.lyricsJob?.cancel(); it.artJob?.cancel() }
        next = t
        nextAt = now
        t.offsetMs = Settings.of(this).getInt(t.key, 0)
        // cover and song details come together; the cover may be first
        lastArt?.takeIf { now - artAt < 300 }?.let { setArt(t, it) }
        t.lyricsJob = scope.launch {
            repo.load(t.title, t.artist, t.album, t.metaDurationMs) { l -> withContext(Dispatchers.Main) { t.lyrics = l } }
            if (t.lyrics == null) t.offline = !online()
            t.searched = true
        }
        if (track == null || !clock.playing || now - switchedAt < 1500) commit()
    }

    override fun onCoverArt(data: ByteArray) {
        val b = Artwork.decode(data) ?: return
        main.post {
            lastArt = b
            artAt = SystemClock.elapsedRealtime()
            (next ?: track)?.let { setArt(it, b) }
        }
    }

    /** Looks for a moving cover once the song has settled: the words and the still cover come first. */
    fun film(t: Track) {
        if (t.motion != null || !Settings.of(this).getBoolean(Settings.MOTION, true)) return
        t.motionJob?.cancel()
        t.motionJob = scope.launch {
            kotlinx.coroutines.delay(3500)
            val f = withContext(Dispatchers.IO) { films.find(t, t.cover) }
            if (track === t) t.motion = f
        }
    }

    private fun setArt(t: Track, b: Bitmap) {
        t.artJob?.cancel()
        t.artJob = scope.launch {
            t.cover = withContext(Dispatchers.Default) { Artwork.prepare(b, 800) }
            if (b.width < 700) withContext(Dispatchers.IO) {
                Artwork.sharper(t.title, t.artist, t.album)?.let { Artwork.prepare(it, 800) }
            }?.let { t.cover = it }
        }
    }

    override fun onProgress(start: Long, curr: Long, end: Long) = clock.onProgress(start, curr, end, SystemClock.elapsedRealtime())

    override fun onDacpId(dacpId: String, activeRemote: String) { main.post { dacp.update(dacpId, activeRemote) } }

    override fun onClientVolume(db: Float) { volumeDb = db; applyVolume() }
    override fun onClientVolumeQuery(): Float = volumeDb

    private fun applyVolume() {
        val h = handle
        if (h != 0L) NativeBridge.nativeServerAudioSetClientGain(h, if (volumeDb <= -100f) 0f else 10f.pow(volumeDb / 20f))
    }

    override fun onLog(msg: String) { Log.i(TAG, msg) }
    override fun onConnectionReset(reason: Int) { Log.w(TAG, "reset $reason") }
    override fun onAudioTeardown() {}
    override fun onDisplayPin(pin: String) {}

    override fun onClientRequest(who: ByteArray): Boolean {
        val p = who.toString(Charsets.UTF_8).split("\n", limit = 3)
        val ok = devices.ask(p[0], p.getOrElse(1) { "" }, p.getOrElse(2) { "" })
        Log.i(TAG, "connection ${if (ok) "accepted" else "refused"}")
        return ok
    }
    override fun onMirrorRunning(running: Boolean) {}
    override fun onVideoData(data: ByteArray, ntpTimeNs: Long, isH265: Boolean) {}
    override fun onVideoSize(srcW: Float, srcH: Float, w: Float, h: Float) {}
    override fun onVideoPlay(location: String, startPositionSeconds: Float) {}
    override fun onVideoScrub(positionSeconds: Float) {}
    override fun onVideoRate(rate: Float) {}
    override fun onVideoStop() {}
    override fun onVideoSessionPoll() {}

    /** A made-up network identity, kept for good so that the iPhone always sees the same device. */
    private fun mac(): ByteArray {
        val p = Settings.of(this)
        val saved = p.getString("mac", null)
        val hex = saved ?: ByteArray(6).also { SecureRandom().nextBytes(it); it[0] = ((it[0].toInt() and 0xF0) or 0x0A).toByte() }
            .joinToString("") { "%02x".format(it) }.also { p.edit().putString("mac", it).apply() }
        return ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    companion object {
        private const val TAG = "LyricsTV"
        private const val CHANNEL = "player"
        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, PlayerService::class.java))
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // after a restart of the streamer, and after an update of the app
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        runCatching { PlayerService.start(ctx) }
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Settings.of(ctx).getBoolean(Settings.BOOT_OPEN, false)) runCatching {
            ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

object Settings {
    const val AUTO_OPEN = "auto_open"
    const val BOOT_OPEN = "boot_open"
    const val MOTION = "motion"
    const val OFFSET_WORD = "offset_word"
    const val OFFSET_LINE = "offset_line"
    const val NAME = "name"
    fun of(ctx: Context): android.content.SharedPreferences = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun name(p: android.content.SharedPreferences) = p.getString(NAME, null)?.takeIf { it.isNotBlank() && it != "חדר- איתמר" } ?: "החדר של איתמר"
}
