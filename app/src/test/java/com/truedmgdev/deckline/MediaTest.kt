package com.truedmgdev.deckline

import com.google.gson.JsonObject
import com.truedmgdev.deckline.data.local.WidgetConfigCodec
import com.truedmgdev.deckline.data.remote.ActionContext
import com.truedmgdev.deckline.data.remote.ActionFailure
import com.truedmgdev.deckline.data.remote.AudioSnapshot
import com.truedmgdev.deckline.data.remote.AudioTarget
import com.truedmgdev.deckline.data.remote.ControlReceipt
import com.truedmgdev.deckline.data.remote.MediaCodec
import com.truedmgdev.deckline.data.remote.MediaGateway
import com.truedmgdev.deckline.data.remote.MediaPlayer
import com.truedmgdev.deckline.data.remote.MediaSnapshot
import com.truedmgdev.deckline.data.repository.MediaController
import com.truedmgdev.deckline.data.repository.MediaUiState
import com.truedmgdev.deckline.domain.model.Accent
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.IconKey
import com.truedmgdev.deckline.domain.model.MediaKind
import com.truedmgdev.deckline.domain.model.WidgetConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MediaTest {
    private val player = MediaPlayer(
        "player", "instance", "Fixture", "Playing", "Track",
        "Artist", "Album", "track", 10000, 1000, setOf("pause", "next", "seek", "shuffle"),
        false, "None", 50.0, null
    )
    private val targets = listOf(
        AudioTarget(
            "output",
            "output",
            "Speakers",
            50.0,
            true,
            false,
            setOf("volume", "mute", "default")
        ),
        AudioTarget("input", "input", "Microphone", 30.0, true, false, setOf("volume", "mute")),
        AudioTarget("stream", "stream", "Application", 40.0, false, false, setOf("volume", "mute"))
    )
    private val context = ActionContext(
        Device("profile", "PC", "localhost", 8443),
        1,
        setOf("media.v1", "audio.v1")
    )
    private val uuid = "00000000-0000-0000-0000-000000000001"
    private class Gateway(var mediaState: MediaSnapshot, var audioState: AudioSnapshot) :
        MediaGateway {
        var mediaFailure: Exception? = null
        var audioFailure: Exception? = null
        var commandFailure: Exception? = null
        var calls = 0
        var mediaReads = 0
        var audioReads = 0
        var onControl: (() -> Unit)? = null
        var gate: CompletableDeferred<Unit>? = null
        var last: JsonObject? = null
        var returnedStatus = "accepted"
        override suspend fun media(): MediaSnapshot {
            mediaReads++
            mediaFailure?.let { throw it }
            return mediaState
        }
        override suspend fun audio(): AudioSnapshot {
            audioReads++
            audioFailure?.let { throw it }
            return audioState
        }
        override suspend fun control(domain: String, body: JsonObject): ControlReceipt {
            calls++
            last = body.deepCopy()
            onControl?.invoke()
            gate?.await()
            commandFailure?.let { throw it }
            return ControlReceipt(body.get("requestId").asString, returnedStatus)
        }
        override suspend fun artwork(player: String, id: String) = byteArrayOf()
        override fun close() = Unit
    }
    private fun gateway() = Gateway(
        MediaSnapshot(listOf(player), "player"),
        AudioSnapshot(targets, "output", "input")
    )
    private fun body(command: String = "next", target: String = "player") = JsonObject().apply {
        addProperty("target", target)
        addProperty("instance", "instance")
        addProperty("command", command)
    }

    @Test fun olderAgentAndOfflineNeverOpenControlTransport() = runTest {
        var chosen: ActionContext? = null
        var opened = 0
        val c = MediaController({ chosen }, {
            opened++
            error("must not open")
        })
        c.refresh()
        assertEquals("offline", c.state.value.mediaError)
        chosen = context.copy(capabilities = setOf("telemetry", "actions.v1"))
        c.refresh()
        assertEquals("unsupported", c.state.value.mediaError)
        c.control(chosen, "media", body())
        assertEquals("unsupported", c.state.value.feedback["player"])
        assertEquals(0, opened)
    }

    @Test fun stateAndIndependentPermissionFailuresSynchronize() = runTest {
        val gateway = gateway()
        val c = MediaController({ context }, { gateway })
        c.refresh()
        assertEquals("Track", c.state.value.media?.players?.single()?.title)
        gateway.mediaState =
            MediaSnapshot(listOf(player.copy(playback = "Paused", title = "Changed")), "player")
        gateway.audioState =
            AudioSnapshot(listOf(targets[0].copy(mute = false, volume = 60.0)), "output", "")
        c.refresh()
        assertEquals("Changed", c.state.value.media?.players?.single()?.title)
        assertEquals(false, c.state.value.audio?.targets?.single()?.mute)
        gateway.mediaFailure = ActionFailure("permission_denied")
        c.refresh()
        assertEquals("permission_denied", c.state.value.mediaError)
        assertNull(c.state.value.media)
        assertNotNull(c.state.value.audio)
        gateway.audioFailure = ActionFailure("backend_unavailable")
        c.refresh()
        assertEquals("backend_unavailable", c.state.value.audioError)
        c.offline()
        assertNull(c.state.value.context)
        assertNull(c.state.value.audio)
    }

    @Test fun explicitAndAutomaticTargetsNeverRedirectMissingBindings() {
        val s = MediaUiState(
            context,
            MediaSnapshot(listOf(player), "player"),
            AudioSnapshot(targets, "output", "input")
        )
        assertEquals(player, s.player(WidgetConfig.Media()))
        assertNull(s.player(WidgetConfig.Media(playerId = "closed-player")))
        assertEquals("input", s.target(WidgetConfig.Media(mediaKind = MediaKind.MICROPHONE))?.id)
        assertEquals("output", s.target(WidgetConfig.Media(mediaKind = MediaKind.VOLUME))?.id)
        assertEquals(
            "stream",
            s.target(
                WidgetConfig.Media(
                    mediaKind = MediaKind.VOLUME,
                    targetId = "stream"
                )
            )?.id
        )
        assertNull(s.target(WidgetConfig.Media(mediaKind = MediaKind.VOLUME, targetId = "gone")))
        assertEquals(
            "input",
            s.target(
                WidgetConfig.Media(
                    mediaKind = MediaKind.MUTE,
                    targetId = "default.input"
                )
            )?.id
        )
    }

    @Test fun acceptedCommandRefreshesObservedStateAndDoesNotRetry() = runTest {
        val gateway = gateway()
        val c = MediaController({ context }, { gateway }, uuid = { uuid })
        c.refresh()
        gateway.onControl =
            {
                gateway.mediaState =
                    MediaSnapshot(listOf(player.copy(title = "Next track")), "player")
            }
        c.control(context, "media", body())
        assertEquals(1, gateway.calls)
        assertEquals(uuid, gateway.last?.get("requestId")?.asString)
        assertEquals("accepted", c.state.value.feedback["player"])
        assertEquals("Next track", c.state.value.media?.players?.single()?.title)
        assertFalse(c.state.value.busy)
    }

    @Test fun ambiguousCommandsRemainUnknownWithoutFallbackReplay() = runTest {
        var chosen = context
        val gateway = gateway()
        val c = MediaController({ chosen }, { gateway })
        c.refresh()
        gateway.commandFailure = ActionFailure("result_unknown", true)
        c.control(context, "media", body())
        assertEquals("unknown_outcome", c.state.value.feedback["player"])
        assertEquals(1, gateway.calls)
        gateway.commandFailure = null
        gateway.onControl = { chosen = context.copy(epoch = 2) }
        c.control(context, "media", body())
        assertEquals(2, gateway.calls)
        assertEquals("unknown_outcome", c.state.value.feedback["player"])
        c.control(context, "media", body())
        assertEquals(2, gateway.calls)
    }

    @Test fun definitiveRejectionsAndRuntimeRemovalHaveSeparateStates() = runTest {
        val gateway = gateway()
        val c = MediaController({ context }, { gateway })
        c.refresh()
        for (error in listOf(
            "permission_denied",
            "unsupported",
            "stale_target",
            "control_limited"
        )) {
            gateway.commandFailure = ActionFailure(error)
            c.control(context, "media", body())
            assertEquals(error, c.state.value.feedback["player"])
        }
        gateway.mediaState = MediaSnapshot(emptyList(), "")
        gateway.audioState = AudioSnapshot(emptyList(), "", "")
        c.refresh()
        assertNull(c.state.value.player(WidgetConfig.Media()))
        assertNull(c.state.value.target(WidgetConfig.Media(mediaKind = MediaKind.VOLUME)))
    }

    @Test fun duplicateActivationAndCancellationCannotReplay() = runTest {
        val gateway = gateway().apply { gate = CompletableDeferred() }
        val c = MediaController({ context }, { gateway })
        c.refresh()
        val first = async { c.control(context, "media", body()) }
        runCurrent()
        c.control(context, "media", body())
        assertEquals(1, gateway.calls)
        first.cancel()
        runCurrent()
        assertEquals("unknown_outcome", c.state.value.feedback["player"])
        assertFalse(c.state.value.busy)
        assertEquals(1, gateway.calls)
    }

    @Test fun volumeUsesOneAbsoluteValueWithoutMuteField() = runTest {
        val gateway = gateway()
        val c = MediaController({ context }, { gateway })
        c.refresh()
        val value = JsonObject().apply {
            addProperty("target", "output")
            addProperty("command", "volume")
            addProperty("volume", 65)
        }
        c.control(context, "audio", value)
        assertEquals(1, gateway.calls)
        assertEquals(65, gateway.last?.get("volume")?.asInt)
        assertFalse(requireNotNull(gateway.last).has("mute"))
        assertEquals(true, c.state.value.audio?.targets?.first()?.mute)
    }

    @Test fun operationFeedbackExpiresWithoutReplacingObservedState() = runTest {
        var clock = 0L
        val gateway = gateway()
        val controller = MediaController({ context }, { gateway }, now = { clock })
        controller.refresh()
        controller.control(context, "media", body())
        assertEquals("accepted", controller.state.value.feedback["player"])
        clock = 10001L
        controller.refresh()
        assertTrue(controller.state.value.feedback.isEmpty())
        assertNotNull(controller.state.value.media)
        assertEquals(1, gateway.calls)
    }

    @Test fun mediaConfigurationIsBackwardCompatibleAndAllSubtypesRoundTrip() {
        val legacy = """{"version":1,"showVolume":true}"""
        assertEquals(WidgetConfig.Media(), WidgetConfigCodec.decode("media", legacy))
        for (kind in MediaKind.entries) {
            val value = WidgetConfig.Media(
                "player",
                false,
                kind,
                "stream",
                IconKey.LOCK,
                Accent.GREEN
            )
            assertEquals(value, WidgetConfigCodec.decode("media", WidgetConfigCodec.encode(value)))
        }
        assertEquals(
            WidgetConfig.Unsupported,
            WidgetConfigCodec.decode(
                "media",
                """{"version":1,"showVolume":true,"mediaKind":"unknown"}"""
            )
        )
    }
    private val mediaJson =
        """{"players":[{"id":"player","instance":"instance","name":"Fixture",""" +
            """"playback":"Playing","title":"Track","artist":"Artist","album":"Album",""" +
            """"trackId":"track",""" +
            """"durationMs":10000,"positionMs":1000,"controls":["pause"],""" +
            """"shuffle":false,"repeat":"None",""" +
            """"volume":50,"artwork":"art"}],"active":"player"}"""
    private val audioJson =
        """{"targets":[{"id":"output","kind":"output","name":"Speakers","volume":50,""" +
            """"mute":true,"amplified":false,"controls":["volume","mute"]}],""" +
            """"defaultOutput":"output","defaultInput":""}"""

    @Test fun codecsBoundMetadataValuesAndControlResponses() {
        assertEquals(1000L, MediaCodec.media(mediaJson).players.single().positionMs)
        assertTrue(MediaCodec.audio(audioJson).targets.single().mute)
        assertEquals(
            "accepted",
            MediaCodec.receipt("""{"requestId":"$uuid","status":"accepted"}""").status
        )
        assertEquals(
            "permission_denied",
            MediaCodec.error("""{"error":{"code":"permission_denied"}}""")
        )
        assertEquals(
            "unknown_outcome",
            MediaCodec.error("""{"error":{"code":"raw-private-error"}}""")
        )
        for (bad in listOf(
            mediaJson.replace("Playing", "invalid"),
            mediaJson.replace("1000", "-1"),
            mediaJson.replace("\"Fixture\"", "\"${"x".repeat(65)}\""),
            mediaJson.replace("\"active\":\"player\"", "\"active\":\"absent\""),
            "x".repeat(65537)
        )) {
            assertThrows(ActionFailure::class.java) { MediaCodec.media(bad) }
        }
        for (bad in listOf(
            audioJson.replace("50", "101"),
            audioJson.replace("output\",\"kind\":\"output", "output\",\"kind\":\"invalid"),
            audioJson.replace("true", "\"true\"")
        )) {
            assertThrows(ActionFailure::class.java) { MediaCodec.audio(bad) }
        }
    }
}
