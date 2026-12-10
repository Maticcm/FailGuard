package com.maticcm.failguard.common.diagnostics;

import java.time.Duration;
import java.util.Objects;

/** Observable data from an enabled plugin with no cluster runtime attached. */
public record LocalStatus(String version, Platform platform, Duration uptime, int onlinePlayers) {
    public LocalStatus {
        Objects.requireNonNull(version);
        Objects.requireNonNull(platform);
        Objects.requireNonNull(uptime);
        if (uptime.isNegative() || onlinePlayers < 0) {
            throw new IllegalArgumentException("Invalid local runtime metrics");
        }
    }

    public enum Platform {
        PAPER("Paper backend (unassigned)"), VELOCITY("Velocity proxy");

        private final String label;

        Platform(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }
}
