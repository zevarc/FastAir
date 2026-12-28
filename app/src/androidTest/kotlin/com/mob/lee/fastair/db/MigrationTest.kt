package com.mob.lee.fastair.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java
    )

    @Test
    fun migrate1To3KeepsRecordsAndCreatesTaskTable() {
        helper.createDatabase(AppDatabase.NAME, 1).use { db ->
            db.execSQL(
                "INSERT INTO Record(id, size, date, path, state, duration) " +
                    "VALUES(1, 10, 20, '/tmp/a', 4, 0)"
            )
            db.close()
        }

        val migrated = helper.runMigrationsAndValidate(
            AppDatabase.NAME,
            3,
            true,
            AppDatabase.MIGRATION_1_2,
            AppDatabase.MIGRATION_2_3
        )
        migrated.query("SELECT COUNT(*) FROM Record").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }
        migrated.query("SELECT COUNT(*) FROM transfer_task").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        migrated.close()
    }
}
