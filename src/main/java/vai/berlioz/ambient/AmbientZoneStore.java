package vai.berlioz.ambient;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/** Stores AmbientZones in zones.yml. */
public final class AmbientZoneStore {

    private final JavaPlugin plugin;
    private final File file;
    private final Map<UUID, AmbientZone> zones = new HashMap<>();

    /** Creates the store for plugin and loads any persisted zones. */
    public AmbientZoneStore(JavaPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "zones.yml");
        load();
    }

    private void load() {
        if (!file.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection root = yaml.getConfigurationSection("zones");
        if (root == null) return;
        for (String key : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(key);
            if (s == null) continue;
            try {
                UUID id = UUID.fromString(key);
                UUID world = UUID.fromString(Objects.requireNonNullElse(s.getString("world"), ""));
                String name = Objects.requireNonNullElse(s.getString("name"), "");
                AmbientZone zone = new AmbientZone(id, name, world,
                        s.getInt("x1"), s.getInt("y1"), s.getInt("z1"),
                        s.getInt("x2"), s.getInt("y2"), s.getInt("z2"),
                        s.getStringList("urls"), s.getStringList("aliases"), AmbientZoneStore.readIds(s));
                zones.put(id, zone);
            } catch (IllegalArgumentException e) {
                plugin.getLogger().warning("Skipping malformed ambient zone: " + key);
            }
        }
    }

    /**
     * Writes all zones to disk, creating the plugin folder if needed.
     * I think it's ok to do it in the main thread, as saving a new zone is a rare occurrence.
     * Btw it's ugly, but I think it's faster
     */
    public void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (AmbientZone z : zones.values()) {
            String base = "zones." + z.id();
            yaml.set(base + ".name", z.name());
            yaml.set(base + ".world", z.world().toString());
            yaml.set(base + ".x1", z.x1());
            yaml.set(base + ".y1", z.y1());
            yaml.set(base + ".z1", z.z1());
            yaml.set(base + ".x2", z.x2());
            yaml.set(base + ".y2", z.y2());
            yaml.set(base + ".z2", z.z2());
            yaml.set(base + ".urls", new ArrayList<>(z.urls()));
            yaml.set(base + ".aliases", new ArrayList<>(z.aliases()));
            List<String> above = new ArrayList<>();
            for (UUID other : z.above()) above.add(other.toString());
            yaml.set(base + ".above", above);
        }
        try {
            File dir = plugin.getDataFolder();
            if (!dir.exists() && !dir.mkdirs()) {
                plugin.getLogger().warning("Could not create plugin folder for zones.yml");
            }
            backup();
            yaml.save(file);
        } catch (IOException e) {
            plugin.getLogger().severe("Failed to save zones.yml: " + e.getMessage());
        }
    }

    /** Copies the current zones.yml to zones.yml.bak,nothing is lost if save fails. */
    private void backup() {
        if (!file.exists()) return;
        File bak = new File(file.getParentFile(), file.getName() + ".bak");
        try {
            Files.copy(file.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not back up zones.yml: " + e.getMessage());
        }
    }

    public void put(AmbientZone zone) {
        AmbientZone old = zones.get(zone.id());
        zones.put(zone.id(), old != null ? zone.withAbove(old.above()) : zone);
        save();
    }

    public void remove(UUID id) {
        if (zones.remove(id) == null) return;
        for (AmbientZone z : new ArrayList<>(zones.values())) {
            if (z.above().contains(id)) {
                Set<UUID> above = new HashSet<>(z.above());
                above.remove(id);
                zones.put(z.id(), z.withAbove(above));
            }
        }
        save();
    }

    public void setOrder(List<UUID> topToBottom) {
        List<UUID> ids = new ArrayList<>();
        for (UUID id : topToBottom) {
            if (zones.containsKey(id) && !ids.contains(id)) ids.add(id);
        }
        if (ids.size() < 2) return;
        for (int i = 0; i < ids.size(); i++) {
            AmbientZone z = zones.get(ids.get(i));
            Set<UUID> above = new HashSet<>(z.above());
            for (int j = 0; j < ids.size(); j++) {
                if (j > i) above.add(ids.get(j));
                if (j < i) above.remove(ids.get(j));
            }
            zones.put(z.id(), z.withAbove(above));
        }
        save();
    }

    public AmbientZone get(UUID id) {
        return zones.get(id);
    }

    // Zones of loc's world within radius of their nearest edge whose name contains nameFilter
    // (case-insensitive, "" = all), nearest first, at most limit of them
    public List<AmbientZone> nearby(Location loc, double radius, String nameFilter, int limit) {
        double r2 = radius * radius;
        String filter = nameFilter.toLowerCase(Locale.ROOT);
        List<AmbientZone> out = new ArrayList<>();
        for (AmbientZone z : zones.values()) {
            if (z.edgeDistanceSq(loc) > r2) continue;
            if (!filter.isEmpty() && !z.name().toLowerCase(Locale.ROOT).contains(filter)) continue;
            out.add(z);
        }
        out.sort(Comparator.comparingDouble(a -> a.edgeDistanceSq(loc)));
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /** Zones containing loc, highest priority first. */
    public List<AmbientZone> zonesAt(Location loc) {
        List<AmbientZone> here = new ArrayList<>();
        for (AmbientZone z : zones.values()) {
            if (z.contains(loc)) here.add(z);
        }
        Map<UUID, Integer> score = new HashMap<>();
        for (AmbientZone a : here) {
            int n = 0;
            for (AmbientZone b : here) {
                if (a != b && AmbientZoneStore.beats(a, b)) n++;
            }
            score.put(a.id(), n);
        }
        here.sort(Comparator.<AmbientZone>comparingInt(z -> -score.get(z.id()))
                .thenComparingLong(AmbientZone::volume)
                .thenComparing(AmbientZone::id));
        return here;
    }

    public AmbientZone zoneAt(Location loc) {
        List<AmbientZone> here = zonesAt(loc);
        return here.isEmpty() ? null : here.getFirst();
    }

    private static boolean beats(AmbientZone a, AmbientZone b) {
        if (a.above().contains(b.id())) return true;
        if (b.above().contains(a.id())) return false;
        if (a.volume() != b.volume()) return a.volume() < b.volume();
        return a.id().compareTo(b.id()) < 0;
    }

    private static Set<UUID> readIds(ConfigurationSection s) {
        Set<UUID> out = new HashSet<>();
        for (String raw : s.getStringList("above")) {
            try {
                out.add(UUID.fromString(raw));
            } catch (IllegalArgumentException ignored) {
                // Skip
            }
        }
        return out;
    }
}
