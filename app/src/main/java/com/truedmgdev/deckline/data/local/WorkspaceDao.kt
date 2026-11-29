package com.truedmgdev.deckline.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface WorkspaceDao {
    @Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun saveRelay(item: RelayEntity)

    @Query("SELECT * FROM relay_endpoints WHERE deviceId = :id ORDER BY priority, id")
    suspend fun relays(id: String): List<RelayEntity>

    @Query("DELETE FROM relay_endpoints WHERE id = :id")
    suspend fun deleteRelay(id: String)

    @Query("DELETE FROM relay_endpoints WHERE deviceId = :id")
    suspend fun clearRelays(id: String)

    @Transaction
    @Query("SELECT * FROM devices ORDER BY createdAt, id")
    fun observeWorkspace(): Flow<List<DeviceWorkspace>>

    @Query("SELECT * FROM devices WHERE id = :id")
    suspend fun device(id: String): DeviceEntity?

    @Query("SELECT * FROM dashboards WHERE id = :id")
    suspend fun dashboard(id: String): DashboardEntity?

    @Query("SELECT * FROM widgets WHERE id = :id")
    suspend fun widget(id: String): WidgetEntity?

    @Query("SELECT * FROM dashboards WHERE deviceId = :id ORDER BY sortOrder, id")
    suspend fun dashboards(id: String): List<DashboardEntity>

    @Query("SELECT * FROM widgets WHERE dashboardId = :id ORDER BY sortOrder, id")
    suspend fun widgets(id: String): List<WidgetEntity>

    @Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun saveEndpoint(item: EndpointEntity)

    @Query("SELECT * FROM endpoints WHERE deviceId = :id ORDER BY priority, id")
    suspend fun endpoints(id: String): List<EndpointEntity>

    @Query("DELETE FROM endpoints WHERE deviceId = :id")
    suspend fun clearEndpoints(id: String)

    @Query("DELETE FROM endpoints WHERE id = :id")
    suspend fun deleteEndpoint(id: String)

    @Query("SELECT * FROM devices WHERE agentId = :agentId AND fingerprint = :fingerprint")
    suspend fun matchingAgents(agentId: String, fingerprint: String): List<DeviceEntity>

    @Query("SELECT * FROM devices")
    suspend fun devices(): List<DeviceEntity>

    @Insert suspend fun insertDevice(item: DeviceEntity)

    @Insert suspend fun insertDashboard(item: DashboardEntity)

    @Insert suspend fun insertWidget(item: WidgetEntity)

    @Update suspend fun updateDevice(item: DeviceEntity)

    @Update suspend fun updateDashboard(item: DashboardEntity)

    @Update suspend fun updateWidget(item: WidgetEntity)

    @Query("DELETE FROM devices WHERE id = :id")
    suspend fun deleteDevice(id: String)

    @Query("DELETE FROM dashboards WHERE id = :id")
    suspend fun deleteDashboard(id: String)

    @Query("DELETE FROM widgets WHERE id = :id")
    suspend fun deleteWidget(id: String)
}
