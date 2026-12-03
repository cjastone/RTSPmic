package org.rtspmic.app

import android.content.Context
import org.json.JSONObject

/**
 * Web-interface preferences (theme, which sections are collapsed, spectrum analyser controls), kept on the phone so every
 * browser that opens the interface sees the same thing. Stored as one small JSON document in private app storage.
 *
 * Clients send partial documents: `{"analyser":{"gain":-20}}` changes only that value. Only the keys listed in
 * [UiPrefs.validate] are accepted, so the store cannot be used as general-purpose storage.
 */
class UiPrefsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("ui", Context.MODE_PRIVATE)

    @Synchronized
    fun load(): JSONObject = runCatching { JSONObject(prefs.getString("json", null) ?: "{}") }.getOrDefault(JSONObject())

    /** Validates [patch] and merges it into the stored document. Returns the problems found; nothing is saved if there are any. */
    @Synchronized
    fun merge(patch: JSONObject): List<String> {
        val errors = UiPrefs.validate(patch)
        if (errors.isNotEmpty()) return errors
        val merged = UiPrefs.merge(load(), patch)
        val after = UiPrefs.validate(merged)
        if (after.isNotEmpty()) return after
        prefs.edit().putString("json", merged.toString()).apply()
        return emptyList()
    }

    @Synchronized
    fun clear() { prefs.edit().clear().apply() }
}

object UiPrefs {
    const val MAX_BODY_BYTES = 4096
    const val MAX_SECTIONS = 32
    val COLOR_MAPS = setOf("Inferno", "Magma", "Viridis", "Grayscale")
    private val SECTION_KEY = Regex("[a-z0-9-]{1,24}")
    private val ANALYSER_INTS = mapOf("lo" to (0..96000), "hi" to (0..96000), "gain" to (-20..40))
    private val ANALYSER_BOOLS = setOf("scale", "grid")

    private fun isInt(v: Any?) = v is Int || v is Long

    fun validate(doc: JSONObject): List<String> {
        val errors = ArrayList<String>()
        for (key in doc.keys().asSequence().toList()) {
            val v = doc.get(key)
            when (key) {
                "theme" -> if (v != "d" && v != "l") errors += "theme must be \"d\" or \"l\""
                "sections" -> if (v !is JSONObject) errors += "sections must be an object" else {
                    val names = v.keys().asSequence().toList()
                    if (names.size > MAX_SECTIONS) errors += "sections: at most $MAX_SECTIONS entries"
                    for (n in names) {
                        if (!SECTION_KEY.matches(n)) errors += "sections: bad name \"${n.take(30)}\""
                        else if (v.get(n) !is Boolean) errors += "sections.$n must be true or false"
                    }
                }
                "analyser" -> if (v !is JSONObject) errors += "analyser must be an object" else {
                    for (n in v.keys().asSequence().toList()) {
                        val x = v.get(n)
                        when {
                            n in ANALYSER_INTS -> {
                                val r = ANALYSER_INTS.getValue(n)
                                if (!isInt(x) || (x as Number).toLong() !in r.first.toLong()..r.last.toLong()) errors += "analyser.$n must be an integer from ${r.first} to ${r.last}"
                            }
                            n in ANALYSER_BOOLS -> if (x !is Boolean) errors += "analyser.$n must be true or false"
                            n == "cm" -> if (x !is String || x !in COLOR_MAPS) errors += "analyser.cm must be one of ${COLOR_MAPS.joinToString()}"
                            else -> errors += "analyser: unknown key \"${n.take(30)}\""
                        }
                    }
                    if (isInt(v.opt("lo")) && isInt(v.opt("hi")) && v.getLong("lo") >= v.getLong("hi")) errors += "analyser.lo must be below analyser.hi"
                }
                else -> errors += "Unknown key \"${key.take(30)}\""
            }
        }
        return errors
    }

    /** Overlays [patch] on [base]; the `sections` and `analyser` objects are merged key by key, everything else is replaced. */
    fun merge(base: JSONObject, patch: JSONObject): JSONObject {
        val out = JSONObject(base.toString())
        for (key in patch.keys().asSequence().toList()) {
            val v = patch.get(key)
            val existing = out.opt(key)
            if (v is JSONObject && existing is JSONObject) {
                for (n in v.keys().asSequence().toList()) existing.put(n, v.get(n))
            } else out.put(key, if (v is JSONObject) JSONObject(v.toString()) else v)
        }
        return out
    }
}
