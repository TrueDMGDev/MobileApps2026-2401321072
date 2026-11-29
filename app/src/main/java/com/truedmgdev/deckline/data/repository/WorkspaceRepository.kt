package com.truedmgdev.deckline.data.repository

import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.domain.model.Workspace
import kotlinx.coroutines.flow.Flow

interface WorkspaceRepository {
    val workspace: Flow<Workspace>
    suspend fun saveDevice(id: String?, name: String, host: String, port: String): String
    suspend fun saveDashboard(id: String?, deviceId: String, name: String): String
    suspend fun saveWidget(
        id: String?,
        dashboardId: String,
        title: String,
        span: Int,
        config: WidgetConfig
    ): String
    suspend fun deleteDevice(id: String)
    suspend fun deleteDashboard(id: String)
    suspend fun deleteWidget(id: String)
    suspend fun moveDashboard(id: String, delta: Int)
    suspend fun moveWidget(id: String, delta: Int, actionsOnly: Boolean = false)
}
