package com.maticcm.failguard.common.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.maticcm.failguard.common.diagnostics.FetchDisplay.Surface;
import java.time.Duration;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;
import org.junit.jupiter.api.Test;

class FetchDisplayTest {
    private static final LocalStatus STATUS = new LocalStatus(
            "1.2.3", LocalStatus.Platform.PAPER, Duration.ofSeconds(75), 7);

    @Test
    void consoleUsesConsistentColumnsForLiveAndUnavailableValues() {
        var lines = FetchDisplay.report(STATUS, Surface.CONSOLE).stream().map(FetchDisplayTest::plain).toList();
        assertEquals(12, lines.size());
        assertTrue(lines.getFirst().contains("+++"));
        assertEquals("FailGuard", lines.getFirst().substring(26));
        assertEquals(List.of("Version", "Server role", "Cluster health", "Connected nodes", "Replication",
                        "Replication latency", "Database", "Uptime", "Protected players", "Failover readiness",
                        "Last failover"),
                lines.subList(1, lines.size()).stream().map(line -> line.substring(26, 46).stripTrailing()).toList());
        assertEquals(List.of("1.2.3", "Paper backend (unassigned)", "Inactive", "0 authenticated", "Disabled",
                        "No samples", "Unconfigured", "1m 15s", "0 of 7 online", "Unavailable", "No local history"),
                lines.subList(1, lines.size()).stream().map(line -> line.substring(46)).toList());
    }

    @Test
    void chatUsesEqualWidthAsciiCellsAndOfficialViolets() {
        var lines = FetchDisplay.report(STATUS, Surface.CHAT);
        for (var line : lines) {
            assertTrue(plain(line).substring(0, 26).matches("[ *]{26}"));
        }
        assertTrue(lines.stream().anyMatch(line -> hasColor(line, 0x7025EF)));
        assertTrue(lines.stream().anyMatch(line -> hasColor(line, 0xBB8CF8)));
        assertFalse(plain(lines.getFirst()).contains("#"));
        assertEquals("Protected players  0 of 7 online", plain(lines.get(9)).substring(26));
    }

    @Test
    void bootDisplaysPlatformVersionAndJavaWithReadyStateSeparate() {
        var proxy = new LocalStatus("2.0", LocalStatus.Platform.VELOCITY, Duration.ZERO, 2);
        var lines = FetchDisplay.boot(proxy, 25).stream().map(FetchDisplayTest::plain).toList();
        assertEquals("Velocity proxy", lines.get(2).substring(46));
        assertEquals("25", lines.get(3).substring(46));
        assertEquals("2", lines.get(5).substring(46));
        assertTrue(plain(FetchDisplay.bootPhase(true)).contains("Cluster protection disabled"));
    }

    @Test
    void formatsElapsedTimeWithoutExposingAnAbsoluteClock() {
        assertEquals("0m 00s", FetchDisplay.uptime(Duration.ZERO));
        assertEquals("2h 03m 04s", FetchDisplay.uptime(Duration.ofHours(2).plusMinutes(3).plusSeconds(4)));
        assertEquals("3d 01h 02m", FetchDisplay.uptime(Duration.ofDays(3).plusHours(1).plusMinutes(2)));
        assertThrows(IllegalArgumentException.class,
                () -> new LocalStatus("1", LocalStatus.Platform.PAPER, Duration.ZERO, -1));
    }

    @Test
    void matchesOnlyTheFetchSubcommandAndCompletesOnlyItsPrefix() {
        assertTrue(FetchDisplay.matches(new String[] { "FETCH" }));
        assertFalse(FetchDisplay.matches(new String[] { "fetch", "extra" }));
        assertEquals(List.of("fetch"), FetchDisplay.complete(new String[0]));
        assertEquals(List.of("fetch"), FetchDisplay.complete(new String[] { "FE" }));
        assertEquals(List.of(), FetchDisplay.complete(new String[] { "fetch", "" }));
        assertEquals(List.of(), FetchDisplay.complete(new String[] { "status" }));
    }

    private static boolean hasColor(Component component, int rgb) {
        return TextColor.color(rgb).equals(component.color())
                || component.children().stream().anyMatch(child -> hasColor(child, rgb));
    }

    private static String plain(Component component) {
        var text = new StringBuilder(((TextComponent) component).content());
        component.children().forEach(child -> text.append(plain(child)));
        return text.toString();
    }
}
