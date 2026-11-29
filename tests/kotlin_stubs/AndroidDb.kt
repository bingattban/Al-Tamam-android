package android.database
interface Cursor : java.io.Closeable {
    val columnNames: Array<String> get()=emptyArray()
    fun getColumnIndexOrThrow(name: String): Int = 0
    fun getColumnIndex(name: String): Int = 0
    fun getString(i: Int): String = ""
    fun getLong(i: Int): Long = 0L
    fun getDouble(i: Int): Double = 0.0
    fun getInt(i: Int): Int = 0
    fun getType(i: Int): Int = 0
    fun isNull(i: Int): Boolean = false
    fun moveToFirst(): Boolean = false
    fun moveToNext(): Boolean = false
    override fun close() {}
    companion object {
        const val FIELD_TYPE_NULL = 0
        const val FIELD_TYPE_INTEGER = 1
        const val FIELD_TYPE_FLOAT = 2
        const val FIELD_TYPE_STRING = 3
        const val FIELD_TYPE_BLOB = 4
    }
}

fun interface DatabaseErrorHandler { fun onCorruption(dbObj: android.database.sqlite.SQLiteDatabase) }
