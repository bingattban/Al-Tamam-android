package android.database.sqlite
import android.content.Context
import android.content.ContentValues
import android.database.Cursor
import android.database.DatabaseErrorHandler
class SQLiteDatabaseCorruptException(message: String) : RuntimeException(message)
open class SQLiteDatabase : java.io.Closeable {
    override fun close() {}
    open fun setForeignKeyConstraintsEnabled(enabled: Boolean) {}
    open fun execSQL(sql: String) {}
    open fun execSQL(sql: String, bindArgs: Array<out Any?>) {}
    open fun rawQuery(sql: String, args: Array<String>?): Cursor = object : Cursor {}
    open fun insert(table: String, nullColumnHack: String?, values: ContentValues): Long = 0L
    open fun insertOrThrow(table: String, nullColumnHack: String?, values: ContentValues): Long = 0L
    open fun insertWithOnConflict(table: String, nullColumnHack: String?, values: ContentValues, conflictAlgorithm: Int): Long = 0L
    open fun update(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?): Int = 0
    open fun delete(table: String, whereClause: String?, whereArgs: Array<String>?): Int = 0
    open val isReadOnly: Boolean = false
    open fun beginTransaction() {}
    open fun inTransaction(): Boolean = false
    open fun setTransactionSuccessful() {}
    open fun endTransaction() {}
    companion object { fun create(factory: Any?): SQLiteDatabase = SQLiteDatabase(); const val CONFLICT_REPLACE = 5; const val CONFLICT_IGNORE = 4 }
}
open class SQLiteOpenHelper(context: Context, name: String, factory: Any?, version: Int, val testErrorHandler: DatabaseErrorHandler? = null) : java.io.Closeable {
    override fun close() {}
    var testDatabase: SQLiteDatabase = SQLiteDatabase()
    open val readableDatabase: SQLiteDatabase get() = testDatabase
    open val writableDatabase: SQLiteDatabase get() = readableDatabase
    open fun setWriteAheadLoggingEnabled(enabled: Boolean) {}
    open fun onCreate(db: SQLiteDatabase) {}
    open fun onConfigure(db: SQLiteDatabase) {}
    open fun onOpen(db: SQLiteDatabase) {}
    open fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
}
