import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.data.local.PreserveCorruptDatabase

fun main() {
    val context = object : Context() {
        override fun deleteDatabase(name: String): Boolean = error("Deletion is forbidden")
    }
    val helper = AlTamamDbHelper(context, "synthetic.db")
    check(helper.testErrorHandler === PreserveCorruptDatabase)
    println("PASS: explicit non-destructive handler installed")
    val db = object : SQLiteDatabase() {
        override fun close() = error("Unexpected close")
        override fun execSQL(sql: String) = error("Unexpected mutation")
        override fun delete(table: String, whereClause: String?, whereArgs: Array<String>?): Int = error("Unexpected deletion")
    }
    repeat(2) {
        val ex = runCatching { helper.testErrorHandler!!.onCorruption(db) }.exceptionOrNull()
        check(ex is SQLiteDatabaseCorruptException)
        check(ex.message == "Local database corruption; recovery required")
        println("PASS: corruption aborts without mutation (attempt ${it + 1})")
    }
    println("3/3 corruption policy checks passed (stubs)")
}
