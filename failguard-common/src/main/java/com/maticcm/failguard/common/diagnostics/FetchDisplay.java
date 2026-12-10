package com.maticcm.failguard.common.diagnostics;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

public final class FetchDisplay {
    public static final String PERMISSION = "failguard.fetch";
    public static final String SUBCOMMAND = "fetch";

    public enum Surface { CHAT, CONSOLE }

    private static final TextColor VIOLET = TextColor.color(0x7025EF);
    private static final TextColor LIGHT_VIOLET = TextColor.color(0xBB8CF8);
    private static final TextColor CAUTION = TextColor.color(0xF5C77C);
    private static final int LOGO_WIDTH = 23;
    // Sampled from the six faces of the supplied interlocking-cube SVG.
    private static final List<String> LOGO = List.of(
            "      +++",
            "   ++++++++++",
            "x  +++++++++  ###",
            "xxxxx  +  ###########",
            "xxxxxxx #####     ####",
            "xxxxxxx ##  ++++++++",
            "  xxxxx # #  +++++++  x",
            "  #  xx # #####   xxxxx",
            "  ##### ######## xxxxxx",
            "    ########xxxx xxxxxx",
            "       #  xxxxxx xxxx",
            "              xx");

    private FetchDisplay() { }

    public static List<String> complete(String[] arguments) {
        if (arguments.length == 0
                || (arguments.length == 1 && SUBCOMMAND.startsWith(arguments[0].toLowerCase(Locale.ROOT)))) {
            return List.of(SUBCOMMAND);
        }
        return List.of();
    }

    public static boolean matches(String[] arguments) {
        return arguments.length == 1 && SUBCOMMAND.equalsIgnoreCase(arguments[0]);
    }

    public static Component usage(boolean chat) {
        return Component.text("Usage: " + (chat ? "/" : "") + "failguard fetch", LIGHT_VIOLET);
    }

    public static Component busy() {
        return Component.text("A FailGuard report is already being prepared.", CAUTION);
    }

    public static List<Component> report(LocalStatus status, Surface surface) {
        return layout(surface, List.of(
                title("FailGuard"),
                field(surface, "Version", status.version(), LIGHT_VIOLET),
                field(surface, "Server role", status.platform().label(), NamedTextColor.WHITE),
                field(surface, "Cluster health", "Inactive", CAUTION),
                field(surface, "Connected nodes", "0 authenticated", CAUTION),
                field(surface, "Replication", "Disabled", CAUTION),
                field(surface, "Replication latency", "No samples", NamedTextColor.GRAY),
                field(surface, "Database", "Unconfigured", CAUTION),
                field(surface, "Uptime", uptime(status.uptime()), NamedTextColor.WHITE),
                field(surface, "Protected players", "0 of " + status.onlinePlayers() + " online", CAUTION),
                field(surface, "Failover readiness", "Unavailable", CAUTION),
                field(surface, "Last failover", "No local history", NamedTextColor.GRAY)));
    }

    public static List<Component> boot(LocalStatus status, int javaFeature) {
        return layout(Surface.CONSOLE, List.of(title("FailGuard"),
                field(Surface.CONSOLE, "Version", status.version(), LIGHT_VIOLET),
                field(Surface.CONSOLE, "Server role", status.platform().label(), NamedTextColor.WHITE),
                field(Surface.CONSOLE, "Java", Integer.toString(javaFeature), NamedTextColor.WHITE),
                field(Surface.CONSOLE, "Cluster health", "Inactive", CAUTION),
                field(Surface.CONSOLE, "Online players", Integer.toString(status.onlinePlayers()), NamedTextColor.WHITE)));
    }

    public static Component bootPhase(boolean ready) {
        return ready ? Component.text("[FailGuard] Diagnostics ready  ", LIGHT_VIOLET)
                .append(Component.text("|  Cluster protection disabled", CAUTION))
                : Component.text("[FailGuard] Initializing diagnostics", LIGHT_VIOLET);
    }

    private static List<Component> layout(Surface surface, List<Component> details) {
        var lines = new ArrayList<Component>(LOGO.size());
        for (int row = 0; row < LOGO.size(); row++) {
            var line = Component.text().append(logoLine(LOGO.get(row), surface));
            if (row < details.size()) {
                line.append(Component.text("   ")).append(details.get(row));
            }
            lines.add(line.build());
        }
        return List.copyOf(lines);
    }

    private static Component logoLine(String pixels, Surface surface) {
        var line = Component.text();
        int index = 0;
        while (index < pixels.length()) {
            char pixel = pixels.charAt(index);
            int end = index + 1;
            while (end < pixels.length() && pixels.charAt(end) == pixel) {
                end++;
            }
            // In the stock chat font, '*' and the space both advance four pixels.
            String glyph = pixel != ' ' && surface == Surface.CHAT ? "*" : String.valueOf(pixel);
            TextColor color = switch (pixel) {
                case '+' -> LIGHT_VIOLET;
                case '#' -> VIOLET;
                case 'x' -> NamedTextColor.DARK_GRAY;
                default -> NamedTextColor.WHITE;
            };
            line.append(Component.text(glyph.repeat(end - index), color));
            index = end;
        }
        return line.append(Component.text(" ".repeat(LOGO_WIDTH - pixels.length()))).build();
    }

    private static Component title(String text) {
        return Component.text(text, LIGHT_VIOLET, TextDecoration.BOLD);
    }

    private static Component field(Surface surface, String label, String value, TextColor color) {
        String header = surface == Surface.CONSOLE ? String.format(Locale.ROOT, "%-20s", label) : label + "  ";
        return Component.text(header, NamedTextColor.GRAY).append(Component.text(value, color));
    }

    static String uptime(Duration uptime) {
        long days = uptime.toDays();
        long hours = uptime.toHoursPart();
        long minutes = uptime.toMinutesPart();
        long seconds = uptime.toSecondsPart();
        if (days > 0) {
            return String.format(Locale.ROOT, "%dd %02dh %02dm", days, hours, minutes);
        }
        if (hours > 0) {
            return String.format(Locale.ROOT, "%dh %02dm %02ds", hours, minutes, seconds);
        }
        return String.format(Locale.ROOT, "%dm %02ds", minutes, seconds);
    }
}
