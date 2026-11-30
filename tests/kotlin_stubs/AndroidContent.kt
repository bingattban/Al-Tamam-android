package android.content

open class Context {
    open val noBackupFilesDir: java.io.File get() = java.io.File(System.getProperty("java.io.tmpdir"))
    open val applicationInfo = android.content.pm.ApplicationInfo()
    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences = MockPreferences()
    open fun deleteDatabase(name: String): Boolean = true
    open fun deleteSharedPreferences(name: String): Boolean = true
    companion object { const val MODE_PRIVATE = 0 }
}

interface SharedPreferences {
    fun getString(key: String, defValue: String?): String?
    fun getLong(key: String, defValue: Long): Long
    fun getInt(key: String, defValue: Int): Int
    fun getBoolean(key: String, defValue: Boolean): Boolean
    fun getStringSet(key: String, defValues: Set<String>?): Set<String>?
    fun edit(): Editor
    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun putLong(key: String, value: Long): Editor
        fun putInt(key: String, value: Int): Editor
        fun putBoolean(key: String, value: Boolean): Editor
        fun putStringSet(key: String, value: Set<String>): Editor
        fun remove(key: String): Editor
        fun apply()
        fun commit(): Boolean
    }
}

class MockPreferences : SharedPreferences {
    private val data = mutableMapOf<String, Any>()
    override fun getString(key: String, defValue: String?) = data[key] as? String ?: defValue
    override fun getLong(key: String, defValue: Long) = data[key] as? Long ?: defValue
    override fun getInt(key: String, defValue: Int) = data[key] as? Int ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = data[key] as? Boolean ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: Set<String>?) = data[key] as? Set<String> ?: defValues
    override fun edit() = E()
    inner class E : SharedPreferences.Editor {
        override fun putString(key: String, value: String?) = apply { if (value == null) data.remove(key) else data[key] = value }
        override fun putLong(key: String, value: Long) = apply { data[key] = value }
        override fun putInt(key: String, value: Int) = apply { data[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { data[key] = value }
        override fun putStringSet(key: String, value: Set<String>) = apply { data[key] = value.toSet() }
        override fun remove(key: String) = apply { data.remove(key) }
        override fun apply() = Unit
        override fun commit() = true
    }
}
