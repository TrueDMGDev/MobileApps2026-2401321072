package com.truedmgdev.deckline

import com.truedmgdev.deckline.data.local.WidgetConfigCodec
import com.truedmgdev.deckline.domain.InputException
import com.truedmgdev.deckline.domain.Validation
import com.truedmgdev.deckline.domain.model.Accent
import com.truedmgdev.deckline.domain.model.Dashboard
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.IconKey
import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.Selection
import com.truedmgdev.deckline.domain.model.UserPreferences
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.domain.model.Workspace
import com.truedmgdev.deckline.domain.model.moveItem
import com.truedmgdev.deckline.domain.model.resolveSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DomainTest {
    @Test fun validatesNamesAndDashboardTitles() {
        assertEquals("Gaming", Validation.name(" Gaming "))
        for (name in listOf(
            "",
            "  ",
            "a".repeat(81),
            "A\nB"
        )) {
            assertThrows(InputException::class.java) {
                Validation.name(name)
            }
        }
    }

    @Test fun validatesHostSyntaxWithoutDns() {
        for (host in listOf(
            "localhost",
            "deck.local",
            "my-pc",
            "example.org.",
            "192.168.1.2",
            "0.0.0.0",
            "::1",
            "[2001:db8::1]",
            "::ffff:192.168.1.2",
            "fe80::1%wlan0",
            "1:2:3:4:5:6:7:8"
        )) {
            assertEquals(host.removeSurrounding("[", "]"), Validation.host(host))
        }
        for (host in listOf(
            "",
            "https://deck.local",
            "host/path",
            "host:80",
            "192.168.1.999",
            "1.2.3",
            "01.2.3.4",
            "a..b",
            "-bad",
            "bad-",
            "1:::2",
            "1::2::3",
            "1:2:3:4:5:6:7:8:9",
            "abcd::xyz",
            "::%",
            "a".repeat(64) + ".org"
        )) {
            assertThrows("accepted $host", InputException::class.java) { Validation.host(host) }
        }
    }

    @Test fun validatesPortBounds() {
        assertEquals(1, Validation.port("1"))
        assertEquals(65535, Validation.port("65535"))
        for (port in listOf(
            "",
            "0",
            "-1",
            "65536",
            "8.0",
            "port"
        )) {
            assertThrows(InputException::class.java) {
                Validation.port(port)
            }
        }
    }

    @Test fun widgetConfigurationsRoundTripAndRejectUnsafeReferences() {
        val configs =
            MetricKey.entries.flatMap { key ->
                MetricStyle.entries.map { WidgetConfig.Metric(key, it) }
            } +
                listOf(
                    WidgetConfig.Action("launch.steam", IconKey.GAME, Accent.LAVENDER),
                    WidgetConfig.Media(),
                    WidgetConfig.Media("player-1", false),
                    WidgetConfig.Metric(MetricKey.GPU_USAGE, MetricStyle.GAUGE, "pci-0000:03:00.0")
                )
        for (config in configs) {
            assertEquals(
                config,
                WidgetConfigCodec.decode(
                    WidgetConfigCodec.kind(config),
                    WidgetConfigCodec.encode(config)
                )
            )
        }
        for (reference in listOf(
            "",
            "a/b",
            "a b",
            "a".repeat(129)
        )) {
            assertThrows(InputException::class.java) {
                Validation.config(WidgetConfig.Action(reference, IconKey.TERMINAL, Accent.GRAY))
            }
        }
        assertThrows(InputException::class.java) { Validation.config(WidgetConfig.Unsupported) }
        Validation.span(1)
        Validation.span(2)
        assertThrows(InputException::class.java) { Validation.span(3) }
    }

    @Test fun unknownOrMalformedConfigurationDegradesGracefully() {
        for (json in listOf(
            "not json",
            "{}",
            "{\"version\":2}",
            "{\"version\":1,\"metric\":\"UNKNOWN\"}"
        )) {
            assertEquals(WidgetConfig.Unsupported, WidgetConfigCodec.decode("metric", json))
        }
        assertEquals(
            WidgetConfig.Unsupported,
            WidgetConfigCodec.decode("future", "{\"version\":1}")
        )
    }

    @Test fun reorderingIsStableAndBoundaryMovesAreNoOps() {
        assertEquals(listOf("b", "a", "c"), moveItem(listOf("a", "b", "c"), 1, -1))
        assertEquals(listOf("a", "c", "b"), moveItem(listOf("a", "b", "c"), 1, 1))
        assertEquals(listOf("a"), moveItem(listOf("a"), 0, -1))
        assertThrows(IllegalArgumentException::class.java) { moveItem(listOf("a"), 0, 2) }
    }

    @Test fun selectionRespectsParentAndFallsBackAfterDeletion() {
        val a = Device("a", "PC A", "a", 1)
        val b = Device("b", "PC B", "b", 2)
        val x = Dashboard("x", "a", "General", 0)
        val y = Dashboard("y", "b", "Dev", 0)
        val data = Workspace(listOf(a, b), listOf(x, y))
        assertEquals(Selection(a, x), resolveSelection(data, UserPreferences()))
        assertEquals(
            Selection(b, y),
            resolveSelection(data, UserPreferences(deviceId = "b", dashboardId = "x"))
        )
        assertEquals(
            Selection(a, x),
            resolveSelection(data, UserPreferences(deviceId = "deleted", dashboardId = "deleted"))
        )
        assertEquals(
            Selection(null, null),
            resolveSelection(Workspace(), UserPreferences(deviceId = "a"))
        )
    }
}
