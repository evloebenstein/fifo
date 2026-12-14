package com.fifo.voicepipeline.data.local

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.fifo.voicepipeline.data.model.CommunityActivityItem
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * DAO de actividades comunitarias y sus inscripciones.
 *
 * Vive fuera de [FifoDatabaseHelper] para que el helper central no conozca el
 * SQL de cada agregado. El ciclo de vida de la base sigue siendo del helper;
 * este DAO solo recibe las funciones que abren las conexiones.
 */
class CommunityActivityDao(
    private val readableDatabase: () -> SQLiteDatabase,
    private val writableDatabase: () -> SQLiteDatabase,
    private val gson: Gson = Gson()
) {
    fun getCommunityActivities(userId: String): List<CommunityActivityItem> {
        val list = mutableListOf<CommunityActivityItem>()
        val db = readableDatabase()
        val cursor: Cursor? = db.rawQuery(
            """
            SELECT a.id, a.title, a.description, a.spots_label, a.spots_max, a.spots_taken,
                   a.date_label, a.location_name, a.distance_label, a.icon_category,
                   a.organizer_id, a.organizer_name, a.organizer_type, a.target_tastes,
                   a.created_at,
                   (SELECT COUNT(*) FROM activity_participants ap WHERE ap.activity_id = a.id AND ap.user_id = ? AND ap.status = 'joined') as is_user_joined,
                   (SELECT COUNT(*) FROM activity_participants ap WHERE ap.activity_id = a.id AND ap.status = 'joined') as real_joined_count
            FROM community_activities a
            ORDER BY a.created_at DESC
            """.trimIndent(),
            arrayOf(userId)
        )
        cursor?.use { c ->
            while (c.moveToNext()) {
                val tastesJson = c.getString(13) ?: "[]"
                val tastesList: List<String> = try {
                    gson.fromJson(tastesJson, object : TypeToken<List<String>>() {}.type) ?: emptyList()
                } catch (e: Exception) {
                    emptyList()
                }
                val realJoined = c.getInt(16)
                val baseSpotsTaken = c.getInt(5)
                val totalTaken = if (realJoined > baseSpotsTaken) realJoined else baseSpotsTaken
                val maxSpots = c.getInt(4).takeIf { it > 0 } ?: 15
                val remaining = (maxSpots - totalTaken).coerceAtLeast(0)

                list.add(
                    CommunityActivityItem(
                        id = c.getString(0),
                        title = c.getString(1),
                        description = c.getString(2) ?: "",
                        spotsLabel = if (remaining > 0) "Quedan $remaining cupos" else "Cupos completos",
                        spotsMax = maxSpots,
                        spotsTaken = totalTaken,
                        dateLabel = c.getString(6),
                        locationName = c.getString(7),
                        distanceLabel = c.getString(8) ?: "Cerca de ti",
                        iconCategory = c.getString(9) ?: "book",
                        organizerId = c.getString(10) ?: "",
                        organizerName = c.getString(11) ?: "Fifo",
                        organizerType = c.getString(12) ?: "fifo",
                        targetTastes = tastesList,
                        isJoined = c.getInt(15) > 0,
                        createdAt = c.getString(14) ?: ""
                    )
                )
            }
        }
        return list
    }

    fun addCommunityActivity(item: CommunityActivityItem): Boolean {
        val cv = ContentValues().apply {
            put("id", item.id)
            put("title", item.title)
            put("description", item.description)
            put("spots_label", item.spotsLabel)
            put("spots_max", item.spotsMax)
            put("spots_taken", item.spotsTaken)
            put("date_label", item.dateLabel)
            put("location_name", item.locationName)
            put("distance_label", item.distanceLabel)
            put("icon_category", item.iconCategory)
            put("organizer_id", item.organizerId)
            put("organizer_name", item.organizerName)
            put("organizer_type", item.organizerType)
            put("target_tastes", gson.toJson(item.targetTastes))
            if (item.createdAt.isNotBlank()) {
                put("created_at", item.createdAt)
            }
        }
        val result = writableDatabase().insertWithOnConflict(
            "community_activities",
            null,
            cv,
            SQLiteDatabase.CONFLICT_REPLACE
        )
        return result != -1L
    }

    fun joinCommunityActivity(activityId: String, userId: String): Boolean {
        val cv = ContentValues().apply {
            put("activity_id", activityId)
            put("user_id", userId)
            put("status", "joined")
        }
        val res = writableDatabase().insertWithOnConflict(
            "activity_participants",
            null,
            cv,
            SQLiteDatabase.CONFLICT_REPLACE
        )
        if (res != -1L) {
            writableDatabase().execSQL(
                "UPDATE community_activities SET spots_taken = spots_taken + 1 WHERE id = ?",
                arrayOf(activityId)
            )
            return true
        }
        return false
    }

    fun leaveCommunityActivity(activityId: String, userId: String): Boolean {
        val deleted = writableDatabase().delete(
            "activity_participants",
            "activity_id = ? AND user_id = ?",
            arrayOf(activityId, userId)
        )
        if (deleted > 0) {
            writableDatabase().execSQL(
                "UPDATE community_activities SET spots_taken = MAX(0, spots_taken - 1) WHERE id = ?",
                arrayOf(activityId)
            )
            return true
        }
        return false
    }

    fun deleteCommunityActivity(activityId: String): Boolean {
        writableDatabase().delete("activity_participants", "activity_id = ?", arrayOf(activityId))
        val rows = writableDatabase().delete("community_activities", "id = ?", arrayOf(activityId))
        return rows > 0
    }

    // Sin sembrado de actividades de ejemplo (issue #24): un adulto mayor que no
    // participa en ningún grupo no puede recibir cuatro encuentros inventados con
    // cupos, sedes y distancias que nadie publicó. `community_activities` solo
    // guarda lo que la persona crea desde la app o lo que el backend devuelve.
}
