package com.ozan.lyricstv

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var stage: StageView
    private var service: PlayerService? = null
    private var demo: Demo? = null
    private val prefs by lazy { Settings.of(this) }

    private val link = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            service = (b as? PlayerService.LocalBinder)?.service
            stage.service = service
            service?.visible = front
            service?.party?.onFree = { runOnUiThread { stage.over.bubble(getString(R.string.party_free), false, 3500) } }
        }
        override fun onServiceDisconnected(n: ComponentName?) {
            service = null
            stage.service = null
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else @Suppress("DEPRECATION") window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        stage = StageView(this)
        @Suppress("DEPRECATION")
        stage.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        stage.offsetWord = prefs.getInt(Settings.OFFSET_WORD, 0).toLong()
        stage.offsetLine = prefs.getInt(Settings.OFFSET_LINE, 0).toLong()
        stage.deviceName = Settings.name(prefs)
        stage.party = Party.on(prefs)
        stage.motion = prefs.getBoolean(Settings.MOTION, true)
        setContentView(stage)
        if (intent.getBooleanExtra("demo", false)) {
            Ticks.slow = intent.getIntExtra("slow", 1).toLong().coerceAtLeast(1)
            demo = Demo(stage)
            intent.getStringExtra("film")?.split("|")?.let { demo?.film(this, it[0], it[1], it[2]) }
            return
        }
        PlayerService.start(this)
        bindService(Intent(this, PlayerService::class.java), link, Context.BIND_AUTO_CREATE)
    }

    private var front = false
    private var asked = false

    override fun onStart() {
        super.onStart()
        stage.opened()
    }

    override fun onResume() {
        super.onResume()
        front = true
        service?.visible = true
        stage.over.refresh()
        // without this permission Android does not let the app open by itself; ask once
        if (demo == null && !asked && !prefs.getBoolean("overlay_asked", false) && !android.provider.Settings.canDrawOverlays(this)) {
            asked = true
            AlertDialog.Builder(this).setTitle(R.string.overlay_title).setMessage(R.string.overlay_why)
                .setPositiveButton(R.string.allow) { _, _ -> prefs.edit().putBoolean("overlay_asked", true).apply(); overlay() }
                .setNegativeButton(R.string.later, null).show()
        }
    }

    override fun onStop() {
        stage.still()
        super.onStop()
    }

    override fun onPause() {
        front = false
        service?.visible = false
        super.onPause()
    }

    override fun onDestroy() {
        if (demo == null) unbindService(link)
        demo?.stop()
        super.onDestroy()
    }

    /** the arrows move the words until OK or Back */
    private var timing = false
        set(v) { field = v; stage.hint = if (v) getString(R.string.timing_hint) else null }

    private val ok = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)
    private val song get() = stage.service?.track != null

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        val over = stage.over
        val first = e.repeatCount == 0
        if (over.open) {
            if (code == KeyEvent.KEYCODE_MENU) { over.close(); return true }
            if (code !in PANEL) return super.onKeyDown(code, e)
            over.key(code, first)
            return true
        }
        if (timing && !song) timing = false
        when (code) {
            in ok -> if (timing) { if (first) timing = false } else e.startTracking()
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> service?.togglePlay()
            KeyEvent.KEYCODE_MEDIA_NEXT -> if (first) service?.skip(true)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (first) service?.skip(false)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (over.controls) over.step(true) else if (first && !timing) service?.skip(true)
            KeyEvent.KEYCODE_DPAD_LEFT -> if (over.controls) over.step(false) else if (first && !timing) service?.skip(false)
            KeyEvent.KEYCODE_DPAD_UP -> if (timing) nudge(50) else if (over.controls) over.hideControls() else if (song) over.showControls()
            KeyEvent.KEYCODE_DPAD_DOWN -> if (timing) nudge(-50) else if (song) over.showControls()
            KeyEvent.KEYCODE_MENU -> settings()
            else -> return super.onKeyDown(code, e)
        }
        return true
    }

    /** A long press turns the party on and off, with music and without it. */
    override fun onKeyLongPress(code: Int, e: KeyEvent): Boolean {
        if (code !in ok || stage.over.open || timing) return super.onKeyLongPress(code, e)
        party()
        return true
    }

    override fun onKeyUp(code: Int, e: KeyEvent): Boolean {
        if (code !in ok) return super.onKeyUp(code, e)
        if (!e.isTracking || e.isCanceled || stage.over.open) return true
        val over = stage.over
        if (!song) settings()
        else if (!over.controls) {
            over.showControls()
            service?.togglePlay()
        } else when (over.chosen()) {
            Overlay.SPARK -> party()
            Overlay.PREV -> service?.skip(false)
            Overlay.PLAY -> service?.togglePlay()
            Overlay.NEXT -> service?.skip(true)
            Overlay.GEAR -> settings()
        }
        return true
    }

    /** Back closes what is open; after that the music keeps playing when leaving the screen. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val over = stage.over
        when {
            over.open -> over.back()
            timing -> timing = false
            over.controls -> over.hideControls()
            else -> moveTaskToBack(true)
        }
    }

    private fun nudge(ms: Int) {
        val t = service?.track ?: return
        if (t.lyrics == null) return
        setSong(t, (t.offsetMs + ms).coerceIn(-5000, 5000))
    }

    /** The arrows correct the current song only, and it is remembered for next time. */
    private fun setSong(t: Track, v: Int) {
        t.offsetMs = v
        prefs.edit().apply { if (v == 0) remove(t.key) else putInt(t.key, v) }.apply()
        tell(v)
    }

    private fun forAll() {
        val t = service?.track ?: return
        val words = t.lyrics?.wordSync ?: return
        val all = ((if (words) stage.offsetWord else stage.offsetLine).toInt() + t.offsetMs).coerceIn(-3000, 3000)
        if (words) stage.offsetWord = all.toLong() else stage.offsetLine = all.toLong()
        prefs.edit().putInt(if (words) Settings.OFFSET_WORD else Settings.OFFSET_LINE, all).apply()
        setSong(t, 0)
        tell(all)
    }

    private fun resetAll() {
        stage.offsetWord = 0
        stage.offsetLine = 0
        prefs.edit().remove(Settings.OFFSET_WORD).remove(Settings.OFFSET_LINE).apply()
        service?.track?.let { setSong(it, 0) }
        tell(0)
    }

    private fun tell(v: Int) {
        val sec = "%.2f".format(java.util.Locale.US, kotlin.math.abs(v) / 1000f)
        stage.toast(when {
            v == 0 -> getString(R.string.sync_zero)
            v > 0 -> getString(R.string.sync_early, sec)
            else -> getString(R.string.sync_late, sec)
        }, true)
    }

    // ---------- settings ----------

    private fun settings() {
        timing = false
        stage.over.openPage(Page(getString(R.string.settings)) { mainRows() })
    }

    private fun flag(key: String, usual: Boolean, title: Int, icon: Int): Row {
        val on = prefs.getBoolean(key, usual)
        return Row(getString(title), icon, on = on) { prefs.edit().putBoolean(key, !on).apply() }
    }

    private fun mainRows() = buildList {
        fun head(t: Int) = add(Row(getString(t), header = true))
        head(R.string.group_light)
        add(Row(getString(R.string.party), R.drawable.i_spark, getString(R.string.party_note), on = Party.on(prefs)) { party() })
        val now = Party.rhythm(prefs)
        fun card(r: Rhythm, title: Int, note: Int, icon: Int) =
            Card(getString(title), getString(note), stage.rhythms[r.ordinal], icon, r == now) {
                Party.setRhythm(prefs, r)
                service?.party?.again()
            }
        val lit = Party.on(prefs)
        add(Row("cards", cards = listOf(
            card(Rhythm.CALM, R.string.rhythm_calm, R.string.rhythm_calm_note, R.drawable.i_slow),
            card(Rhythm.BEAT, R.string.rhythm_beat, R.string.rhythm_beat_note, R.drawable.i_beat),
            card(Rhythm.WILD, R.string.rhythm_wild, R.string.rhythm_wild_note, R.drawable.i_wild)),
            unfold = lit, act = if (lit) ({}) else null))
        val end = Party.end(prefs)
        add(Row(getString(R.string.party_end), R.drawable.i_bulb,
            value = getString(when (end) { End.BEFORE -> R.string.end_before; End.OFF -> R.string.end_off; End.STAY -> R.string.end_stay })) {
            Party.setEnd(prefs, End.entries[(end.ordinal + 1) % End.entries.size])
        })
        head(R.string.group_link)
        add(Row(getString(R.string.set_name), R.drawable.i_tv, value = "\u2068${Settings.name(prefs)}\u2069") { rename() })
        add(Row(getString(R.string.set_lock), R.drawable.i_lock, value = getString(if (Devices(prefs).locked) R.string.lock_mine else R.string.lock_everyone)) {
            stage.over.openPage(Page(getString(R.string.set_lock)) { lockRows() })
        })
        head(R.string.group_auto)
        add(flag(Settings.AUTO_OPEN, true, R.string.set_auto, R.drawable.i_note))
        add(flag(Settings.BOOT_OPEN, false, R.string.set_boot, R.drawable.i_power))
        // only when something is missing
        if (!android.provider.Settings.canDrawOverlays(this@MainActivity))
            add(Row(getString(R.string.set_overlay), R.drawable.i_warn, getString(R.string.set_overlay_note)) { overlay() })
        head(R.string.group_cover)
        val moving = prefs.getBoolean(Settings.MOTION, true)
        add(Row(getString(R.string.set_motion), R.drawable.i_film, getString(R.string.set_motion_note), on = moving) {
            prefs.edit().putBoolean(Settings.MOTION, !moving).apply()
            stage.motion = !moving
            if (!moving) service?.let { s -> s.track?.let(s::film) }
        })
        head(R.string.group_words)
        val t = stage.service?.track
        val l = t?.lyrics
        if (l != null) {
            add(Row(getString(R.string.set_timing), R.drawable.i_clock, value = seconds(t.offsetMs)) { stage.over.close(); timing = true })
            if (t.offsetMs != 0) add(Row(getString(R.string.set_sync_all), R.drawable.i_all) { forAll() })
        }
        add(Row(getString(R.string.set_sync_reset), R.drawable.i_reset) { resetAll() })
        add(Row(getString(R.string.set_source), R.drawable.i_text,
            value = l?.let { "\u200F\u2068" + it.source + "\u2069" + getString(if (it.wordSync) R.string.by_word else R.string.by_line) } ?: "—"))
    }

    private fun seconds(ms: Int) = if (ms == 0) getString(R.string.exact) else "\u2066%+.2f\u2069".format(java.util.Locale.US, ms / 1000f)

    /** Everyone, or only the devices marked here. Every device that ever tried is listed. */
    private fun lockRows() = buildList {
        val devices = service?.devices ?: Devices(prefs)
        val list = devices.all()
        val any = list.any { it.mine }
        add(Row(getString(R.string.lock_only), R.drawable.i_lock, getString(if (any) R.string.lock_note else R.string.lock_first), on = devices.locked) {
            if (any) devices.setLocked(!devices.locked) else stage.toast(getString(R.string.lock_first))
        })
        add(Row(getString(R.string.lock_title), header = true))
        if (list.isEmpty()) add(Row(getString(R.string.lock_empty), note = getString(R.string.lock_empty_note)))
        for (d in list) add(Row("\u2068${d.name.ifBlank { d.model }}\u2069", R.drawable.i_phone, on = d.mine) {
            devices.choose(list.filter { it.mine != (it.id == d.id) }.map { it.id }.toSet())
        })
    }

    // ---------- the lights ----------

    private var seeking = false

    /** Lights in the room follow the covers. Chosen on every TV apart, and off until someone turns it on. */
    private fun party() {
        val on = Party.on(prefs)
        val p = service?.party
        when {
            // the room was given away during this song: a press calls the party back
            on && p?.free == true -> { p.again(); turnParty(true) }
            on -> turnParty(false)
            Party.known(prefs) || demo != null -> turnParty(true)
            else -> seek()
        }
    }

    private fun turnParty(on: Boolean) {
        Party.turn(prefs, on)
        stage.party = on
        stage.over.bubble(getString(if (on) R.string.party_on else R.string.party_off), on)
        stage.over.refresh()
    }

    /** The first time on this TV: which lights are there at all? */
    private fun seek() {
        val p = service?.party ?: return
        if (seeking) return
        seeking = true
        stage.over.bubble(getString(R.string.party_search), false, 60_000)
        Thread {
            val found = runCatching { Seeker.all() }.getOrDefault(emptyList())
            runOnUiThread {
                seeking = false
                if (isDestroyed) return@runOnUiThread
                val many = p.adopt(found)
                if (found.isEmpty()) stage.over.bubble(getString(R.string.party_none), false, 6000)
                else if (many.isEmpty()) ready(found)
                else {
                    stage.over.bubble(getString(R.string.party_which), false)
                    stage.over.openPage(Page(getString(R.string.party_which)) {
                        many.map { f -> Row("\u2068CozyLife ${f.id.takeLast(4)}\u2069", R.drawable.i_bulb, value = f.host) { p.choose(f); stage.over.back(); ready(found) } }
                    })
                }
            }
        }.start()
    }

    private fun ready(found: List<Found>) {
        Party.know(prefs)
        turnParty(true)
        // say it when one of the two is missing
        if (found.none { it.ceiling }) stage.over.bubble(getString(R.string.party_strip), true, 5000)
        else if (found.all { it.ceiling }) stage.over.bubble(getString(R.string.party_ceiling), true, 5000)
    }

    private fun rename() {
        val box = EditText(this).apply { setText(Settings.name(prefs)); setSingleLine() }
        AlertDialog.Builder(this).setTitle(R.string.rename).setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.edit().putString(Settings.NAME, box.text.toString().trim()).apply()
                stage.deviceName = Settings.name(prefs)
                service?.restart()
                stage.over.refresh()
            }.setNegativeButton(R.string.cancel, null).show()
    }

    /** Android asks for this permission before an app may open itself when music starts. */
    private fun overlay() {
        if (android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.overlay_ok, Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            Toast.makeText(this, R.string.overlay_missing, Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        val PANEL = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)
    }
}
