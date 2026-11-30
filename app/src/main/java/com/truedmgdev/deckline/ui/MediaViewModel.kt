package com.truedmgdev.deckline.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.truedmgdev.deckline.data.remote.ActionContext
import com.truedmgdev.deckline.data.repository.MediaRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltViewModel
class MediaViewModel @Inject constructor(val repository: MediaRepository) : ViewModel() {
    private val images = object : android.util.LruCache<String, android.graphics.Bitmap>(8388608) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
    }
    private val downloads = kotlinx.coroutines.sync.Semaphore(2)
    suspend fun artwork(
        context: ActionContext,
        player: String,
        id: String
    ): android.graphics.Bitmap? {
        val key = "${context.device.id}:${context.epoch}:$player:$id"
        images.get(key)?.let { return it }
        downloads.acquire()
        return try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val data = repository.artwork(context, player, id)
                val bounds = android.graphics.BitmapFactory.Options().apply {
                    inJustDecodeBounds =
                        true
                }
                android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                require(bounds.outWidth in 1..1024 && bounds.outHeight in 1..1024)
                android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size)?.also {
                    images.put(key, it)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            downloads.release()
        }
    }
    fun control(context: ActionContext, domain: String, body: JsonObject) = viewModelScope.launch {
        repository.control(context, domain, body)
    }
}
fun mediaLabel(value: String): Int = when (value) {
    "loading" -> com.truedmgdev.deckline.R.string.media_loading
    "offline" -> com.truedmgdev.deckline.R.string.action_offline
    "unsupported" -> com.truedmgdev.deckline.R.string.media_unsupported
    "permission_denied" -> com.truedmgdev.deckline.R.string.media_permission_denied
    "pending" -> com.truedmgdev.deckline.R.string.action_pending
    "accepted" -> com.truedmgdev.deckline.R.string.media_accepted
    "unknown_outcome", "result_unknown" -> com.truedmgdev.deckline.R.string.action_unknown
    "no_active_media" -> com.truedmgdev.deckline.R.string.media_none
    "player_unavailable" -> com.truedmgdev.deckline.R.string.media_no_player
    "target_unavailable", "stale_target" -> com.truedmgdev.deckline.R.string.audio_no_target
    "control_busy", "control_limited" -> com.truedmgdev.deckline.R.string.action_busy
    else -> com.truedmgdev.deckline.R.string.media_backend_failure
}
