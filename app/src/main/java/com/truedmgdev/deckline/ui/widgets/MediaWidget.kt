package com.truedmgdev.deckline.ui.widgets

import android.graphics.Bitmap
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.gson.JsonObject
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.data.remote.ActionContext
import com.truedmgdev.deckline.data.repository.MediaUiState
import com.truedmgdev.deckline.domain.model.MediaKind
import com.truedmgdev.deckline.domain.model.Widget
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.ui.mediaLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Bind only observed state; slider release emits one final absolute value. */
class MediaWidget {
    var dragging = false
    private var boundContext: ActionContext? = null
    private var imageKey: String? = null
    private var imageJob: Job? = null
    fun recycle() {
        imageJob?.cancel()
        imageJob = null
        imageKey = null
        dragging = false
    }
    fun bind(
        b: com.truedmgdev.deckline.databinding.ItemWidgetBinding,
        widget: Widget,
        state: MediaUiState,
        editing: Boolean,
        control: (ActionContext, String, JsonObject) -> Unit,
        scope: CoroutineScope?,
        artwork: suspend (ActionContext, String, String) -> Bitmap?
    ) {
        val config = widget.config as? WidgetConfig.Media ?: return
        if (dragging && state.context != null && boundContext == state.context) return
        dragging = false
        boundContext = state.context
        val icons = intArrayOf(
            R.drawable.ic_terminal,
            R.drawable.ic_game,
            R.drawable.ic_lock,
            R.drawable.ic_folder,
            R.drawable.ic_music,
            R.drawable.ic_power
        )
        b.title.setCompoundDrawablesRelativeWithIntrinsicBounds(icons[config.icon.ordinal], 0, 0, 0)
        val player = state.player(config)
        val target = state.target(config)
        val context = state.context
        val playback = config.mediaKind <= MediaKind.PLAYBACK
        val selector = config.mediaKind >= MediaKind.OUTPUT_DEVICE
        val volume =
            config.mediaKind == MediaKind.VOLUME || config.mediaKind == MediaKind.MICROPHONE ||
                (config.mediaKind == MediaKind.NOW_PLAYING && config.showVolume)
        val mute = volume || config.mediaKind == MediaKind.MUTE
        b.unavailable.isVisible = false
        b.media.isVisible = true
        b.trackTitle.isVisible = playback
        b.trackArtist.isVisible = config.mediaKind == MediaKind.NOW_PLAYING
        b.trackAlbum.isVisible = b.trackArtist.isVisible
        b.trackTitle.text = player?.title?.ifBlank { player.name }
            ?: b.root.context.getString(R.string.media_no_player)
        b.trackArtist.text = player?.artist.orEmpty()
        b.trackAlbum.text = player?.album.orEmpty()
        b.playbackButtons.isVisible = playback
        b.seek.isVisible = config.mediaKind == MediaKind.NOW_PLAYING
        b.extraPlayback.isVisible = playback
        b.audioLevel.isVisible = volume
        b.volume.isVisible = mute
        b.selectAudioDevice.isVisible = selector
        val enabled = context != null && !state.busy && !editing
        val id = if (playback) player?.id else target?.id
        val error = if (playback) state.mediaError else state.audioError
        val status =
            error ?: state.feedback[id] ?: state.feedback[target?.id]
                ?: if (id == null && !selector) {
                    if (playback) {
                        if (config.playerId == null) "no_active_media" else "player_unavailable"
                    } else {
                        "target_unavailable"
                    }
                } else {
                    null
                }
        b.status.text = status?.let { b.root.context.getString(mediaLabel(it)) }
            ?: if (playback) {
                b.root.context.getString(R.string.media_playback, player?.playback.orEmpty())
            } else {
                target?.name.orEmpty()
            }
        b.status.accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        b.detail.text = if (playback) {
            val position = player?.positionMs
            val duration = player?.durationMs
            if (position != null && duration != null) {
                b.root.context.getString(R.string.media_position, position / 1000, duration / 1000)
            } else {
                player?.name.orEmpty()
            }
        } else {
            target?.let {
                b.root.context.getString(R.string.audio_level_named, it.name, it.volume.toInt())
            }
                ?: b.root.context.getString(R.string.audio_no_target)
        }
        fun media(command: String, value: JsonObject.() -> Unit = {}) {
            if (context == null || player == null) return
            control(
                context,
                "media",
                JsonObject().apply {
                    addProperty("target", player.id)
                    addProperty("instance", player.instance)
                    addProperty("command", command)
                    value()
                }
            )
        }
        fun audio(
            command: String,
            chosen: String? = target?.id,
            value: JsonObject.() -> Unit = {}
        ) {
            if (context == null || chosen == null) return
            control(
                context,
                "audio",
                JsonObject().apply {
                    addProperty("target", chosen)
                    addProperty("command", command)
                    value()
                }
            )
        }
        val buttons = listOf(
            b.previous to "previous",
            b.play to "play_pause",
            b.next to "next",
            b.mediaStop to "stop",
            b.mediaShuffle to "shuffle",
            b.mediaRepeat to "repeat"
        )
        for ((button, command) in buttons) {
            button.isEnabled = enabled && command in player?.controls.orEmpty()
            button.isVisible = playback && (
                command in setOf("previous", "play_pause", "next") ||
                    command in player?.controls.orEmpty()
                )
            button.setOnClickListener {
                when (command) {
                    "shuffle" -> media(command) { addProperty("shuffle", player?.shuffle != true) }

                    "repeat" -> {
                        val next = when (player?.repeat) {
                            "None" -> "Track"
                            "Track" -> "Playlist"
                            else -> "None"
                        }
                        media(command) { addProperty("repeat", next) }
                    }

                    else -> media(command)
                }
            }
        }
        b.mediaShuffle.text = b.root.context.getString(
            R.string.media_setting,
            b.root.context.getString(R.string.media_shuffle),
            player?.shuffle?.toString().orEmpty()
        )
        b.mediaRepeat.text = b.root.context.getString(
            R.string.media_setting,
            b.root.context.getString(R.string.media_repeat),
            player?.repeat.orEmpty()
        )
        b.play.setIconResource(
            if (player?.playback ==
                "Playing"
            ) {
                R.drawable.ic_pause
            } else {
                R.drawable.ic_play
            }
        )
        b.seek.isEnabled =
            enabled && "seek" in player?.controls.orEmpty() && player?.durationMs != null
        b.seek.valueTo = maxOf(1f, (player?.durationMs ?: 1000) / 1000f)
        b.seek.value = ((player?.positionMs ?: 0) / 1000f).coerceIn(0f, b.seek.valueTo)
        b.seek.clearOnChangeListeners()
        b.seek.addOnChangeListener { slider, _, fromUser ->
            if (fromUser && !dragging) {
                media("seek") {
                    addProperty("trackId", player?.trackId)
                    addProperty("positionMs", (slider.value * 1000).toLong())
                }
            }
        }
        b.seek.clearOnSliderTouchListeners()
        b.seek.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                dragging = true
            }
            override fun onStopTrackingTouch(slider: Slider) {
                dragging = false
                media("seek") {
                    addProperty("trackId", player?.trackId)
                    addProperty("positionMs", (slider.value * 1000).toLong())
                }
            }
        })
        b.audioLevel.isEnabled = enabled && "volume" in target?.controls.orEmpty()
        b.audioLevel.value = (target?.volume ?: 0.0).toFloat().coerceIn(0f, 100f)
        b.audioLevel.clearOnChangeListeners()
        b.audioLevel.addOnChangeListener { slider, _, fromUser ->
            if (fromUser && !dragging) {
                audio("volume") {
                    addProperty("volume", slider.value.toInt())
                }
            }
        }
        b.audioLevel.clearOnSliderTouchListeners()
        b.audioLevel.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                dragging = true
            }
            override fun onStopTrackingTouch(slider: Slider) {
                dragging = false
                audio("volume") { addProperty("volume", slider.value.toInt()) }
            }
        })
        // Programmatic value updates never dispatch commands. Mute is independent.
        b.volume.isEnabled = enabled && "mute" in target?.controls.orEmpty()
        b.volume.setText(if (target?.mute == true) R.string.audio_unmute else R.string.audio_mute)
        b.volume.contentDescription = b.root.context.getString(
            if (target?.mute == true) R.string.audio_unmute_named else R.string.audio_mute_named,
            target?.name ?: widget.title
        )
        b.audioStatus.isVisible = volume || mute || selector
        b.audioStatus.text = state.audioError?.let { b.root.context.getString(mediaLabel(it)) }
            ?: if (playback) target?.name.orEmpty() else ""
        b.volume.setOnClickListener { audio("mute") { addProperty("mute", target?.mute != true) } }
        b.selectAudioDevice.isEnabled = enabled && state.audioError == null
        b.selectAudioDevice.setOnClickListener {
            val kind = if (config.mediaKind == MediaKind.INPUT_DEVICE) "input" else "output"
            val choices = state.audio?.targets.orEmpty().filter {
                it.kind == kind &&
                    "default" in it.controls
            }
            MaterialAlertDialogBuilder(b.root.context).setTitle(R.string.audio_select_device)
                .setItems(
                    choices.map {
                        it.name
                    }.toTypedArray()
                ) { _, n -> audio("default", choices[n].id) }
                .setNegativeButton(R.string.cancel, null).show()
        }
        val key = if (config.mediaKind == MediaKind.NOW_PLAYING && context != null &&
            player?.artwork != null
        ) {
            "${context.device.id}:${context.epoch}:${player.id}:${player.artwork}"
        } else {
            null
        }
        if (key != imageKey) {
            imageJob?.cancel()
            imageKey = key
            b.artwork.isVisible = false
            b.artwork.setImageDrawable(null)
            if (key != null && scope != null && context != null && player?.artwork != null) {
                imageJob = scope.launch {
                    val bitmap = artwork(context, player.id, player.artwork)
                    if (key == imageKey && bitmap != null) {
                        b.artwork.setImageBitmap(bitmap)
                        b.artwork.isVisible = true
                    }
                }
            }
        }
        val colors = intArrayOf(
            0xFFC4A7FF.toInt(),
            0xFF90CAF9.toInt(),
            0xFFA5D6A7.toInt(),
            0xFFFFCC80.toInt(),
            0xFFF48FB1.toInt(),
            android.graphics.Color.GRAY
        )
        b.root.strokeColor = colors[config.accent.ordinal]
        androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
            b.title,
            android.content.res.ColorStateList.valueOf(
                com.google.android.material.color.MaterialColors.getColor(
                    b.title,
                    com.google.android.material.R.attr.colorOnSurface
                )
            )
        )
    }
}
