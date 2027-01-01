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
        setContentView(stage)
        if (intent.getBooleanExtra("demo", false)) {
            Ticks.slow = intent.getIntExtra("slow", 1).toLong().coerceAtLeast(1)
            demo = Demo(stage)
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
        // without this permission Android does not let the app open by itself; ask once
        if (demo == null && !asked && !prefs.getBoolean("overlay_asked", false) && !android.provider.Settings.canDrawOverlays(this)) {
            asked = true
            AlertDialog.Builder(this).setTitle(R.string.overlay_title).setMessage(R.string.overlay_why)
                .setPositiveButton(R.string.allow) { _, _ -> prefs.edit().putBoolean("overlay_asked", true).apply(); overlay() }
                .setNegativeButton(R.string.later, null).show()
        }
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

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                e.startTracking()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> service?.togglePlay()
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> if (e.repeatCount == 0) service?.skip(true)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (e.repeatCount == 0) service?.skip(false)
            KeyEvent.KEYCODE_DPAD_UP -> nudge(50)
            KeyEvent.KEYCODE_DPAD_DOWN -> nudge(-50)
            KeyEvent.KEYCODE_MENU -> settings()
            else -> return super.onKeyDown(code, e)
        }
        return true
    }

    override fun onKeyLongPress(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            settings()
            return true
        }
        return super.onKeyLongPress(code, e)
    }

    override fun onKeyUp(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            if (e.isTracking && !e.isCanceled) {
                if (service?.track == null) settings() else service?.togglePlay()
            }
            return true
        }
        return super.onKeyUp(code, e)
    }

    /** Music keeps playing when leaving the screen. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { moveTaskToBack(true) }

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

    private fun settings() {
        val auto = prefs.getBoolean(Settings.AUTO_OPEN, true)
        val boot = prefs.getBoolean(Settings.BOOT_OPEN, false)
        val rows = arrayOf(
            getString(R.string.set_name, Settings.name(prefs)),
            getString(if (Devices(prefs).locked) R.string.set_lock_on else R.string.set_lock_off),
            getString(if (auto) R.string.set_auto_on else R.string.set_auto_off),
            getString(if (boot) R.string.set_boot_on else R.string.set_boot_off),
            getString(if (android.provider.Settings.canDrawOverlays(this)) R.string.set_overlay_on else R.string.set_overlay),
            getString(R.string.set_sync_all),
            getString(R.string.set_sync_reset),
            getString(if (service?.party?.on == true) R.string.set_party_on else R.string.set_party_off),
            getString(R.string.set_source, service?.track?.lyrics?.let { it.source + getString(if (it.wordSync) R.string.by_word else R.string.by_line) + if (it.shiftMs != 0L) " (${it.shiftMs}ms)" else "" } ?: "—"),
        )
        AlertDialog.Builder(this).setTitle(R.string.settings).setItems(rows) { _, i ->
            when (i) {
                0 -> rename()
                1 -> who()
                2 -> { prefs.edit().putBoolean(Settings.AUTO_OPEN, !auto).apply(); settings() }
                3 -> { prefs.edit().putBoolean(Settings.BOOT_OPEN, !boot).apply(); settings() }
                4 -> overlay()
                5 -> forAll()
                6 -> resetAll()
                7 -> party()
            }
        }.show()
    }

    /** Everyone, or only the devices marked here. Every device that ever tried is listed. */
    private fun who() {
        val devices = service?.devices ?: return
        val list = devices.all()
        if (list.isEmpty()) {
            AlertDialog.Builder(this).setTitle(R.string.lock_title).setMessage(R.string.lock_empty)
                .setPositiveButton(R.string.close, null).show()
            return
        }
        val mine = list.filter { it.mine }.map { it.id }.toMutableSet()
        AlertDialog.Builder(this).setTitle(R.string.lock_title)
            .setMultiChoiceItems(list.map { "\u2068${it.name.ifBlank { it.model }}\u2069" }.toTypedArray(), BooleanArray(list.size) { list[it].mine }) { _, i, on ->
                if (on) mine += list[i].id else mine -= list[i].id
            }
            .setPositiveButton(R.string.lock_only) { _, _ ->
                devices.choose(mine)
                devices.setLocked(mine.isNotEmpty())
                stage.toast(getString(if (mine.isEmpty()) R.string.lock_none else R.string.lock_done))
            }
            .setNeutralButton(R.string.lock_all) { _, _ ->
                devices.choose(mine)
                devices.setLocked(false)
                stage.toast(getString(R.string.lock_open))
            }.show()
    }

    /** Lights in the room follow the covers. Chosen on every TV apart, and off until someone turns it on. */
    private fun party() {
        val p = service?.party ?: return
        if (p.on) {
            p.turn(false)
            stage.toast(getString(R.string.party_off))
            return
        }
        val wait = AlertDialog.Builder(this).setTitle(R.string.party).setMessage(R.string.party_search).setNegativeButton(R.string.cancel, null).show()
        Thread {
            val found = runCatching { Seeker.all() }.getOrDefault(emptyList())
            runOnUiThread {
                // closed meanwhile: changed their mind
                if (!wait.isShowing || isDestroyed) return@runOnUiThread
                wait.dismiss()
                val many = p.adopt(found)
                if (many.isEmpty()) ready(p, found.any { it.ceiling }, found.any { !it.ceiling })
                else AlertDialog.Builder(this).setTitle(R.string.party_which)
                    .setItems(many.map { "CozyLife ${it.id.takeLast(4)} (${it.host})" }.toTypedArray()) { _, i ->
                        p.choose(many[i])
                        ready(p, found.any { it.ceiling }, true)
                    }.show()
            }
        }.start()
    }

    private fun ready(p: Party, ceiling: Boolean, strip: Boolean) {
        if (!ceiling && !strip) {
            AlertDialog.Builder(this).setTitle(R.string.party).setMessage(R.string.party_none).setPositiveButton(R.string.close, null).show()
            return
        }
        p.turn(true)
        stage.toast(getString(if (ceiling && strip) R.string.party_both else if (ceiling) R.string.party_ceiling else R.string.party_strip))
    }

    private fun rename() {
        val box = EditText(this).apply { setText(Settings.name(prefs)); setSingleLine() }
        AlertDialog.Builder(this).setTitle(R.string.rename).setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.edit().putString(Settings.NAME, box.text.toString().trim()).apply()
                stage.deviceName = Settings.name(prefs)
                service?.restart()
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
}
