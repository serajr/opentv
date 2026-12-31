/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.data.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import app.opentv.data.model.DriveHistoryRemoval
import app.opentv.data.model.PlaybackPosition
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Open a real v19 fixture from the checked-in schema, then let Room validate v20. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DriveHistoryRemovalMigrationTest {
    @Test fun migratesExistingRowsAndPersistsScopedRemovalJournal() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "drive-removal-migration-test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        val schema = context.assets.open("app.opentv.data.db.OpenTvDatabase/19.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONObject("database")
        }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                old.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices")
                if (indices != null) for (j in 0 until indices.length()) {
                    old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO profiles(id,name,createdAtMillis) VALUES (1,'One',1),(2,'Two',1)")
            old.execSQL("INSERT INTO playback_positions VALUES (1,'movie:10',25,100,100),(2,'movie:10',40,100,100)")
            old.version = 19
        }
        val db = Room.databaseBuilder(context, OpenTvDatabase::class.java, name)
            .addMigrations(OpenTvDatabase.MIGRATION_19_20)
            .allowMainThreadQueries().build()
        try {
            val positions = db.positions()
            val markers = db.driveHistoryRemovals()
            assertEquals(25L, positions.get(1L, "movie:10")?.positionMillis ?: -1L)
            assertEquals(40L, positions.get(2L, "movie:10")?.positionMillis ?: -1L)
            assertTrue(markers.forSlot(1, "slot").isEmpty())

            val removal = DriveHistoryRemoval(1, "slot", "movie", "hash", 101L, true)
            db.withTransaction {
                markers.upsertAll(listOf(removal))
                positions.deleteAllThrough(1, listOf("movie:10"), 101L)
            }
            assertNull(positions.get(1, "movie:10"))
            assertNotNull(positions.get(2, "movie:10"))
            assertTrue(markers.hasPending(1, "slot"))
            assertFalse(markers.hasPending(2, "slot"))
            assertFalse(markers.hasPending(1, "another-slot"))
            assertEquals(101L, markers.barrier(1, "slot", "movie", "hash", null) ?: -1L)
            markers.upsertAll(listOf(removal.copy(updatedAtMillis = 102)))
            markers.acknowledge(1, "slot", "movie", "hash", 101)
            assertTrue(markers.hasPending(1, "slot")) // stale network readback
            markers.acknowledge(1, "slot", "movie", "hash", 102)
            assertFalse(markers.hasPending(1, "slot"))
            positions.upsert(PlaybackPosition(1, "movie:10", 1, 100, 103))
            positions.deleteAllThrough(1, listOf("movie:10"), 102)
            assertNotNull(positions.get(1, "movie:10")) // replay after removal
            markers.upsertAll(listOf(DriveHistoryRemoval(1, "slot", "all", "", 104, true)))
            markers.pruneCovered(1, "slot", 104)
            assertEquals("all", markers.forSlot(1, "slot").single().kind)
            assertEquals(104L, markers.barrier(1, "slot", "ep", "other", null) ?: -1L)
            db.openHelper.writableDatabase.execSQL("DELETE FROM profiles WHERE id = 1")
            assertTrue(markers.forSlot(1, "slot").isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
