package com.ozan.lyricstv

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * The iPhones and iPads that have tried to connect, and which of them are allowed.
 * A device is known by its own identity and not by its network address, so restarting the
 * router, the streamer or the phone changes nothing here.
 */
class Devices(private val prefs: SharedPreferences) {
    data class Device(val id: String, val model: String, val name: String, val mine: Boolean)

    @Synchronized
    fun all(): List<Device> = runCatching {
        val a = JSONArray(prefs.getString(KEY, "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }
            .map { Device(it.getString("id"), it.getString("model"), it.getString("name"), it.getBoolean("mine")) }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun save(list: List<Device>) {
        val a = JSONArray()
        for (d in list) a.put(JSONObject().put("id", d.id).put("model", d.model).put("name", d.name).put("mine", d.mine))
        prefs.edit().putString(KEY, a.toString()).apply()
    }

    /** The lock works only once at least one device is marked, so nobody can lock himself out. */
    val locked: Boolean get() = prefs.getBoolean(LOCK, false) && all().any { it.mine }

    fun setLocked(on: Boolean) = prefs.edit().putBoolean(LOCK, on).apply()

    @Synchronized
    fun choose(ids: Set<String>) = save(all().map { it.copy(mine = it.id in ids) })

    /** Remembers the device and answers whether it may play. */
    @Synchronized
    fun ask(id: String, model: String, name: String): Boolean {
        val list = all().toMutableList()
        val i = list.indexOfFirst { it.id == id }.takeIf { it >= 0 }
            // the same phone after its identity was replaced: recognised by its personal name
            ?: list.indexOfFirst { it.name == name && it.model == model && name.isNotBlank() && name !in PLAIN }
        val known = list.getOrNull(i)
        val now = Device(id, model, name, known?.mine ?: false)
        if (known != null) list.removeAt(i)
        list.add(0, now)
        if (list != all()) save(list.filter { it.mine } + list.filterNot { it.mine }.take(12))
        return !locked || now.mine
    }

    private companion object {
        const val KEY = "devices"
        const val LOCK = "only_mine"
        val PLAIN = setOf("iPhone", "iPad", "Mac", "iPod touch")
    }
}
