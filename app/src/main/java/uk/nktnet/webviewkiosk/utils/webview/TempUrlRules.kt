package uk.nktnet.webviewkiosk.utils.webview

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Expiring URL rule overlay driven by the local HTTP control API.
 *
 * Patterns use the same regular expression syntax as the persisted website whitelist
 * and blacklist, and are merged on top of them at match time.
 */
object TempUrlRules {
    private const val PREFS_NAME = "temp_url_rules"
    private const val KEY_RULES = "rules"

    private data class Rule(val pattern: String, val expiresAt: Long)

    @Volatile private var allowRules: List<Rule> = emptyList()
    @Volatile private var denyRules: List<Rule> = emptyList()

    private var prefs: SharedPreferences? = null
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) {
            return
        }
        val store =
            context.applicationContext.getSharedPreferences(
                PREFS_NAME,
                Context.MODE_PRIVATE,
            )
        prefs = store
        initialized = true
        restore(store.getString(KEY_RULES, null))
    }

    @Synchronized
    fun addAllow(patterns: List<String>, ttlMillis: Long) {
        allowRules = allowRules + toRules(patterns, ttlMillis)
        persist()
    }

    @Synchronized
    fun addDeny(patterns: List<String>, ttlMillis: Long) {
        denyRules = denyRules + toRules(patterns, ttlMillis)
        persist()
    }

    @Synchronized
    fun clear() {
        allowRules = emptyList()
        denyRules = emptyList()
        persist()
    }

    fun activeAllow(): List<String> = activePatterns(allowRules)

    fun activeDeny(): List<String> = activePatterns(denyRules)

    fun snapshot(): JSONObject =
        JSONObject().put("allow", toJson(allowRules)).put("deny", toJson(denyRules))

    @Synchronized
    fun purgeExpired() {
        val now = System.currentTimeMillis()
        val keepAllow = allowRules.filter { it.expiresAt > now }
        val keepDeny = denyRules.filter { it.expiresAt > now }
        if (keepAllow.size != allowRules.size || keepDeny.size != denyRules.size) {
            allowRules = keepAllow
            denyRules = keepDeny
            persist()
        }
    }

    private fun toRules(patterns: List<String>, ttlMillis: Long): List<Rule> {
        val expiresAt = System.currentTimeMillis() + ttlMillis.coerceAtLeast(0L)
        return patterns
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { Rule(it, expiresAt) }
    }

    private fun activePatterns(rules: List<Rule>): List<String> {
        val now = System.currentTimeMillis()
        return rules.filter { it.expiresAt > now }.map { it.pattern }
    }

    private fun toJson(rules: List<Rule>): JSONArray {
        val array = JSONArray()
        for (rule in rules) {
            array.put(
                JSONObject()
                    .put("pattern", rule.pattern)
                    .put("expiresAt", rule.expiresAt)
            )
        }
        return array
    }

    private fun persist() {
        val store = prefs ?: return
        store.edit {
            putString(
                KEY_RULES,
                JSONObject()
                    .put("allow", toJson(allowRules))
                    .put("deny", toJson(denyRules))
                    .toString(),
            )
        }
    }

    private fun restore(raw: String?) {
        if (raw.isNullOrBlank()) {
            return
        }
        try {
            val json = JSONObject(raw)
            allowRules = parseRules(json.optJSONArray("allow"))
            denyRules = parseRules(json.optJSONArray("deny"))
        } catch (e: Exception) {
            allowRules = emptyList()
            denyRules = emptyList()
        }
    }

    private fun parseRules(array: JSONArray?): List<Rule> {
        if (array == null) {
            return emptyList()
        }
        val rules = mutableListOf<Rule>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val pattern = item.optString("pattern")
            if (pattern.isBlank()) {
                continue
            }
            rules.add(Rule(pattern, item.optLong("expiresAt", 0L)))
        }
        return rules
    }
}
