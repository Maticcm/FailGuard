package com.maticcm.failguard.storage.sync;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** Canonical, portable, root-relative identity for a managed file or directory. */
public record ArtifactPath(String value) implements Comparable<ArtifactPath> {
    private static final Pattern COMPONENT = Pattern.compile("[a-zA-Z0-9._ -]{1,255}");
    private static final Pattern DEVICE = Pattern.compile(
            "CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9]", Pattern.CASE_INSENSITIVE);

    public ArtifactPath {
        Objects.requireNonNull(value);
        if (value.length() > 512) {
            throw new IllegalArgumentException("Artifact path exceeds the length limit");
        }
        for (String part : value.split("/", -1)) {
            if (!COMPONENT.matcher(part).matches() || part.startsWith(" ")
                    || part.endsWith(".") || part.endsWith(" ")) {
                throw new IllegalArgumentException("Invalid portable artifact path component");
            }
            int dot = part.indexOf('.');
            String stem = dot < 0 ? part : part.substring(0, dot);
            if (DEVICE.matcher(stem.stripTrailing()).matches()) {
                throw new IllegalArgumentException("Reserved portable artifact path component");
            }
        }
    }

    static ArtifactPath fromRelative(Path path) {
        if (path.isAbsolute()) {
            throw new IllegalArgumentException("Expected a relative artifact path");
        }
        var components = new ArrayList<String>(path.getNameCount());
        for (Path component : path) {
            components.add(component.toString());
        }
        return new ArtifactPath(String.join("/", components));
    }

    String portableKey() {
        return value.toLowerCase(Locale.ROOT);
    }

    @Override
    public int compareTo(ArtifactPath other) {
        return value.compareTo(other.value);
    }
}
