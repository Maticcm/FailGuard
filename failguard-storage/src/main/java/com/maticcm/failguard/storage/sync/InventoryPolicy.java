package com.maticcm.failguard.storage.sync;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Classification is based on location and name. Approval requires prior review of the artifact bytes. */
public final class InventoryPolicy {
    public enum Category {
        WORLD, REGION, ENTITY, POI, PLAYER, PLUGIN_JAR, PLUGIN_CONFIGURATION, PLUGIN_DATA,
        SERVER_SOFTWARE, SERVER_CONFIGURATION, DATAPACK, RESOURCE_PACK, STARTUP_SCRIPT,
        GENERATED, HOST_SPECIFIC, CREDENTIAL, LOG, TEMPORARY, CACHE, LOCK, UNKNOWN, UNSUPPORTED_OBJECT
    }

    public enum Disposition {
        EXCLUDED, AUTHORITATIVE_SNAPSHOT_REQUIRED, REVIEW_REQUIRED, OFFLINE_STAGING
    }

    public record Decision(Category category, Disposition disposition) {
    }

    private static final Set<String> HOST_FILES = Set.of("server.properties", "velocity.toml",
            "paper-global.yml", "paper-world-defaults.yml", "bukkit.yml", "spigot.yml", "ops.json",
            "whitelist.json", "banned-ips.json", "banned-players.json", "eula.txt");
    private static final Set<String> CONFIGS = Set.of(".yml", ".yaml", ".json", ".toml", ".conf",
            ".properties", ".xml", ".ini", ".cfg");

    private final Set<String> worldRoots;
    private final Set<ArtifactPath> approved;
    private final Set<String> excluded;

    public InventoryPolicy(Set<ArtifactPath> worldRoots, Set<ArtifactPath> approved, Set<ArtifactPath> excluded) {
        this.worldRoots = keys(worldRoots);
        this.approved = Set.copyOf(approved);
        this.excluded = keys(excluded);
    }

    public Decision classify(ArtifactPath path) {
        Objects.requireNonNull(path);
        String key = path.portableKey();
        boolean world = under(key, worldRoots);
        Category category = category(List.of(key.split("/")), world);
        Disposition disposition = switch (category) {
            case WORLD, REGION, ENTITY, POI, PLAYER -> Disposition.AUTHORITATIVE_SNAPSHOT_REQUIRED;
            case PLUGIN_JAR, PLUGIN_CONFIGURATION, PLUGIN_DATA, SERVER_SOFTWARE, SERVER_CONFIGURATION,
                    RESOURCE_PACK, STARTUP_SCRIPT -> deploymentDisposition(path);
            case DATAPACK -> world ? Disposition.AUTHORITATIVE_SNAPSHOT_REQUIRED : deploymentDisposition(path);
            default -> Disposition.EXCLUDED;
        };
        if (under(key, excluded)) {
            disposition = Disposition.EXCLUDED;
        }
        return new Decision(category, disposition);
    }

    private Disposition deploymentDisposition(ArtifactPath path) {
        return approved.contains(path) ? Disposition.OFFLINE_STAGING : Disposition.REVIEW_REQUIRED;
    }

    private static Category category(List<String> parts, boolean world) {
        for (String part : parts) {
            if (credentialName(part)) {
                return Category.CREDENTIAL;
            }
        }
        String file = parts.getLast();
        if (file.equals("session.lock") || file.endsWith(".lock") || file.endsWith(".lck")) {
            return Category.LOCK;
        }
        if (HOST_FILES.contains(file) || parts.contains(".git") || parts.contains(".aws")
                || parts.contains("failguard")) {
            return Category.HOST_SPECIFIC;
        }
        if (parts.contains("logs") || file.endsWith(".log")) {
            return Category.LOG;
        }
        if (parts.contains("temp") || parts.contains("tmp") || file.endsWith(".tmp") || file.endsWith(".part")) {
            return Category.TEMPORARY;
        }
        if (parts.contains("cache") || parts.contains("caches")) {
            return Category.CACHE;
        }
        if (parts.contains(".paper-remapped") || parts.contains("libraries") || parts.contains("versions")
                || parts.contains("crash-reports")) {
            return Category.GENERATED;
        }
        if (world) {
            // World datapacks can affect generator identity, so they stay inside the world gate.
            if (parts.contains("datapacks")) {
                return Category.DATAPACK;
            }
            if (isPlayerData(parts)) {
                return Category.PLAYER;
            }
            return switch (parts.size() > 1 ? parts.get(parts.size() - 2) : "") {
                case "region" -> Category.REGION;
                case "entities" -> Category.ENTITY;
                case "poi" -> Category.POI;
                default -> Category.WORLD;
            };
        }
        if (parts.getFirst().equals("plugins") && parts.size() > 1) {
            if (parts.size() == 2) {
                return file.endsWith(".jar") ? Category.PLUGIN_JAR : Category.UNKNOWN;
            }
            return isConfiguration(file) ? Category.PLUGIN_CONFIGURATION : Category.PLUGIN_DATA;
        }
        if (parts.getFirst().equals("datapacks")) {
            return Category.DATAPACK;
        }
        if (parts.getFirst().equals("resourcepacks")) {
            return Category.RESOURCE_PACK;
        }
        if (parts.size() == 1) {
            if (file.endsWith(".jar")) {
                return Category.SERVER_SOFTWARE;
            }
            if (file.endsWith(".sh") || file.endsWith(".bat") || file.endsWith(".cmd") || file.endsWith(".ps1")) {
                return Category.STARTUP_SCRIPT;
            }
        }
        if (isConfiguration(file) && (parts.size() == 1 || parts.getFirst().equals("config"))) {
            return Category.SERVER_CONFIGURATION;
        }
        return Category.UNKNOWN;
    }

    private static boolean isPlayerData(List<String> parts) {
        if (parts.contains("playerdata") || parts.contains("advancements") || parts.contains("stats")) {
            return true;
        }
        int size = parts.size();
        return size >= 3 && parts.get(size - 3).equals("players") && parts.get(size - 2).equals("data");
    }

    private static boolean credentialName(String name) {
        return name.startsWith(".env") || name.endsWith(".env") || name.contains("secret")
                || name.contains("credential") || name.contains("private") || name.contains("password")
                || name.contains("token") || name.contains("license") || name.contains("keystore")
                || name.equals("id_rsa") || name.equals("id_ed25519") || name.equals(".ssh")
                || name.endsWith(".pem") || name.endsWith(".key") || name.endsWith(".p12")
                || name.endsWith(".pfx") || name.endsWith(".jks");
    }

    private static boolean isConfiguration(String file) {
        return CONFIGS.stream().anyMatch(file::endsWith);
    }

    private static Set<String> keys(Set<ArtifactPath> paths) {
        return paths.stream().map(ArtifactPath::portableKey).collect(Collectors.toUnmodifiableSet());
    }

    private static boolean under(String key, Set<String> roots) {
        if (roots.contains(key)) {
            return true;
        }
        for (int slash = key.lastIndexOf('/'); slash >= 0; slash = key.lastIndexOf('/', slash - 1)) {
            if (roots.contains(key.substring(0, slash))) {
                return true;
            }
        }
        return false;
    }
}
