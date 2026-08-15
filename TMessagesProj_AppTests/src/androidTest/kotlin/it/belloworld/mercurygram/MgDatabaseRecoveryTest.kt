package it.belloworld.mercurygram

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.DatabaseMigrationHelper
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessagesStorage
import java.io.File

/**
 * Rebuilding a damaged cache4.db copies the readable tables into a new file.
 * One table name the schema does not have fails the whole copy, and the
 * account's secret chats, which no server can give back, go with it.
 */
class MgDatabaseRecoveryTest {

    private val dir = File(ApplicationLoader.getFilesDirFixed(), "mg_recovery_test")
    private val db = File(dir, "cache4.db")
    private val wal = File(dir, "cache4.db-wal")
    private val shm = File(dir, "cache4.db-shm")
    private val secret = DialogObject.makeEncryptedDialogId(7)

    @Before
    fun createDir() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun deleteDir() {
        dir.deleteRecursively()
    }

    private fun <T> withDb(block: (SQLiteDatabase) -> T): T {
        val database = SQLiteDatabase(db.path)
        try {
            return block(database)
        } finally {
            database.close()
        }
    }

    private fun SQLiteDatabase.exec(sql: String) = executeFast(sql).stepThis().dispose()

    @Test
    fun everyListedTableExists() = withDb { database ->
        MessagesStorage.createTables(database)
        assertEquals(emptyList<String>(), MessagesStorage.DATABASE_TABLES.filter { !database.tableExists(it) })
    }

    @Test
    fun recoveryKeepsParamsAndSecretChats() {
        withDb {
            MessagesStorage.createTables(it)
            it.exec("UPDATE params SET seq = 1, pts = 2, date = 3, qts = 4, lsv = 5, sg = 6 WHERE id = 1")
            it.exec("INSERT INTO enc_chats(uid, name) VALUES(7, 'secret')")
            it.exec("INSERT INTO dialogs(did, date, last_mid) VALUES($secret, 10, -5)")
            it.exec("INSERT INTO messages_v2(mid, uid, date) VALUES(-5, $secret, 10)")
            it.exec("INSERT INTO messages_v2(mid, uid, date) VALUES(-4, $secret, 9)")
            it.exec("INSERT INTO dialogs(did, date, last_mid, last_mid_i) VALUES(42, 10, 100, 100)")
            it.exec("INSERT INTO messages_v2(mid, uid, date) VALUES(100, 42, 10)")
        }

        assertTrue(DatabaseMigrationHelper.recoverDatabase(db, wal, shm, 0))

        withDb {
            assertEquals(MessagesStorage.LAST_DB_VERSION, it.executeInt("PRAGMA user_version"))
            for ((column, value) in listOf("seq" to 1, "pts" to 2, "date" to 3, "qts" to 4, "lsv" to 5, "sg" to 6)) {
                assertEquals(column, value, it.executeInt("SELECT $column FROM params WHERE id = 1"))
            }
            assertEquals(1, it.executeInt("SELECT COUNT(*) FROM enc_chats WHERE uid = 7"))
            assertEquals(2, it.executeInt("SELECT COUNT(*) FROM messages_v2 WHERE uid = $secret"))
            assertEquals(-5, it.executeInt("SELECT last_mid FROM dialogs WHERE did = $secret"))
            // Server chats come back from the server.
            assertEquals(0, it.executeInt("SELECT COUNT(*) FROM dialogs WHERE did = 42"))
        }
    }
}
