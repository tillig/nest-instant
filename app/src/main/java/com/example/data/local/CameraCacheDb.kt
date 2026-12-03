package com.example.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import com.example.data.model.CameraDeviceType
import com.example.data.model.NestCamera
import com.example.data.model.StreamProtocol
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "cached_cameras")
data class CachedCameraEntity(
    @PrimaryKey val id: String,
    val resourceName: String,
    val displayName: String,
    val roomName: String,
    val deviceType: String,
    val supportedProtocolsCsv: String,
    val supportsTwoWayAudio: Boolean,
    val lastLatencyMs: Long?,
    val updatedAtEpochMs: Long,
    val batteryPercent: Int? = null,
    val isBatteryCharging: Boolean = false,
    val isOffline: Boolean = false,
    val supportsEventImage: Boolean = false,
) {
    fun toDomain(pinnedCameraId: String?): NestCamera {
        val protocols = supportedProtocolsCsv
            .split(",")
            .mapNotNull { raw -> runCatching { StreamProtocol.valueOf(raw.trim()) }.getOrNull() }
            .ifEmpty { listOf(StreamProtocol.UNKNOWN) }

        val type = runCatching { CameraDeviceType.valueOf(deviceType) }
            .getOrDefault(CameraDeviceType.CAMERA)

        return NestCamera(
            id = id,
            resourceName = resourceName,
            displayName = displayName,
            roomName = roomName,
            type = type,
            supportedProtocols = protocols,
            supportsTwoWayAudio = supportsTwoWayAudio,
            isPinnedDoorbell = id == pinnedCameraId,
            lastLatencyMs = lastLatencyMs,
            batteryPercent = batteryPercent,
            isBatteryCharging = isBatteryCharging,
            isOffline = isOffline,
            supportsEventImage = supportsEventImage,
        )
    }

    companion object {
        fun fromDomain(camera: NestCamera, nowMs: Long = System.currentTimeMillis()): CachedCameraEntity {
            return CachedCameraEntity(
                id = camera.id,
                resourceName = camera.resourceName,
                displayName = camera.displayName,
                roomName = camera.roomName,
                deviceType = camera.type.name,
                supportedProtocolsCsv = camera.supportedProtocols.joinToString(",") { it.name },
                supportsTwoWayAudio = camera.supportsTwoWayAudio,
                lastLatencyMs = camera.lastLatencyMs,
                updatedAtEpochMs = nowMs,
                batteryPercent = camera.batteryPercent,
                isBatteryCharging = camera.isBatteryCharging,
                isOffline = camera.isOffline,
                supportsEventImage = camera.supportsEventImage,
            )
        }
    }
}

@Dao
interface CachedCameraDao {
    @Query("SELECT * FROM cached_cameras ORDER BY CASE WHEN deviceType = 'DOORBELL' THEN 0 ELSE 1 END, displayName ASC")
    fun observeCameras(): Flow<List<CachedCameraEntity>>

    @Query("SELECT * FROM cached_cameras ORDER BY CASE WHEN deviceType = 'DOORBELL' THEN 0 ELSE 1 END, displayName ASC")
    suspend fun getAllCameras(): List<CachedCameraEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(cameras: List<CachedCameraEntity>)

    @Query("UPDATE cached_cameras SET lastLatencyMs = :latencyMs WHERE id = :cameraId")
    suspend fun updateLatency(cameraId: String, latencyMs: Long)

    @Query("DELETE FROM cached_cameras")
    suspend fun clearAll()

    // One transaction, so observers never see the empty table between the delete and the insert.
    @Transaction
    suspend fun replaceAll(cameras: List<CachedCameraEntity>) {
        clearAll()
        upsertAll(cameras)
    }
}

@Database(entities = [CachedCameraEntity::class], version = 4, exportSchema = false)
abstract class NestInstantDatabase : RoomDatabase() {
    abstract fun cachedCameraDao(): CachedCameraDao

    companion object {
        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_cameras ADD COLUMN batteryPercent INTEGER")
                db.execSQL("ALTER TABLE cached_cameras ADD COLUMN isBatteryCharging INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_cameras ADD COLUMN isOffline INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_cameras ADD COLUMN supportsEventImage INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile
        private var instance: NestInstantDatabase? = null

        fun getInstance(context: Context): NestInstantDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    NestInstantDatabase::class.java,
                    "nestinstant_cache.db",
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
