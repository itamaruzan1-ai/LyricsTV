package com.ozan.lyricstv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Remote control back to the iPhone: play, pause, next, previous. */
class Dacp(ctx: Context) {
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var id = ""
    @Volatile private var token = ""
    @Volatile private var host = ""
    @Volatile private var port = 0

    fun update(dacpId: String, activeRemote: String) {
        token = activeRemote
        if (dacpId == id && host.isNotEmpty()) return
        id = dacpId
        resolve(3)
    }

    private fun resolve(tries: Int) {
        if (id.isEmpty()) return
        val wanted = id
        val info = NsdServiceInfo().apply {
            serviceType = "_dacp._tcp"
            serviceName = "iTunes_Ctrl_$wanted"
        }
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, code: Int) {
                    Log.w(TAG, "resolve failed $code")
                    if (tries > 0) exec.execute { Thread.sleep(700); if (wanted == id) resolve(tries - 1) }
                }
                override fun onServiceResolved(si: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val a = si.host?.hostAddress ?: return
                    host = if (a.contains(':')) "[" + a.substringBefore('%') + "]" else a
                    port = si.port
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "resolve", e)
        }
    }

    fun send(cmd: String) {
        if (host.isEmpty() || token.isEmpty()) return
        runCatching {
            exec.execute {
                try {
                    val c = URL("http://$host:$port/ctrl-int/1/$cmd").openConnection() as HttpURLConnection
                    c.setRequestProperty("Active-Remote", token)
                    c.connectTimeout = 2000
                    c.readTimeout = 2000
                    Log.i(TAG, "$cmd -> ${c.responseCode}")
                    c.disconnect()
                } catch (e: Exception) {
                    Log.w(TAG, cmd, e)
                }
            }
        }
    }

    fun reset() { id = ""; token = ""; host = ""; port = 0 }
    fun release() { reset(); exec.shutdownNow() }

    private companion object { const val TAG = "Dacp" }
}
