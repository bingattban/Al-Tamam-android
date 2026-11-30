package org.json
// In-memory test double; text parsing deliberately requires real Android.
class JSONObject {
    private val values = linkedMapOf<String, Any?>()
    constructor()
    constructor(raw: String) { throw UnsupportedOperationException("JSON text parsing requires Android") }
    fun put(key: String, value: Any?): JSONObject = apply { if (value == null) values.remove(key) else values[key] = value }
    fun get(key: String): Any = values[key] ?: error("Missing key: $key")
    fun getString(key: String): String = get(key).toString()
    fun getJSONObject(key: String): JSONObject = get(key) as JSONObject
    fun getJSONArray(key: String): JSONArray = get(key) as JSONArray
    fun optInt(key: String, fallback: Int): Int = values[key]?.toString()?.toIntOrNull() ?: fallback
    fun optString(key: String, fallback: String = ""): String = values[key]?.toString() ?: fallback
    fun has(key: String): Boolean = values.containsKey(key)
    fun getInt(key: String): Int = get(key).toString().toInt()
    fun getLong(key: String): Long = get(key).toString().toLong()
    fun optBoolean(key: String): Boolean = values[key]?.toString() == "true"
    fun optJSONObject(key: String): JSONObject? = values[key] as? JSONObject
    fun optJSONArray(key: String): JSONArray? = values[key] as? JSONArray
    fun keys(): MutableIterator<String> = values.keys.iterator()
    fun isNull(key: String): Boolean = values[key] == null || values[key] === NULL
    companion object { val NULL: Any = Any() }
}
class JSONArray {
    private val values = mutableListOf<Any?>()
    fun put(value: Any?): JSONArray = apply { values.add(value) }
    fun length(): Int = values.size
    fun getJSONObject(index: Int): JSONObject = values[index] as JSONObject
}
