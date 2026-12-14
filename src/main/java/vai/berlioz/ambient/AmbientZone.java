package vai.berlioz.ambient;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Immutable ambient music zone: an axis-aligned block box in one world with a list of track URLs.
 * <p>
 * Corners are kept as given (x1..z2, either order) and normalized into inclusive min/max block bounds.
 * Persisted by {@link AmbientZoneStore}.
 */
public final class AmbientZone {
    private final UUID id;
    private final String name;
    /** UID of the world containing the zone. */
    private final UUID world;
    private final int x1;
    private final int y1;
    private final int z1;
    private final int x2;
    private final int y2;
    private final int z2;
    /** Track URLs played in this zone. */
    private final List<String> urls;
    /** Display aliases, index-aligned with {@link #urls}; an empty string means no alias. */
    private final List<String> aliases;
    /** Ids of the zones this one has explicit priority over when zones overlap. */
    private final Set<UUID> above;
    /** Inclusive block bounds of the box. */
    private final int minx;
    private final int maxx;
    private final int miny;
    private final int maxy;
    private final int minz;
    private final int maxz;

    /** Creates a zone with no aliases and no explicit priorities. */
    public AmbientZone(UUID id, String name, UUID world, int x1, int y1, int z1, int x2, int y2, int z2, List<String> urls) {
        this(id, name, world, x1, y1, z1, x2, y2, z2, urls, List.of());
    }

    /** Creates a zone with no explicit priorities. */
    public AmbientZone(UUID id, String name, UUID world, int x1, int y1, int z1, int x2, int y2, int z2,
                       List<String> urls, List<String> aliases) {
        this(id, name, world, x1, y1, z1, x2, y2, z2, urls, aliases, Set.of());
    }

    /**
     * Creates a zone, defensively copying the collections.
     *
     * @param aliases aliases matched to {@code urls} by index; missing or null entries become empty strings,
     *                extra entries are dropped
     * @param above   ids of the zones this zone takes priority over
     */
    public AmbientZone(UUID id, String name, UUID world, int x1, int y1, int z1, int x2, int y2, int z2,
                       List<String> urls, List<String> aliases, Set<UUID> above) {
        this.id = id;
        this.name = name;
        this.world = world;
        this.x1 = x1;
        this.y1 = y1;
        this.z1 = z1;
        this.x2 = x2;
        this.y2 = y2;
        this.z2 = z2;
        this.minx = Math.min(x1, x2);
        this.maxx = Math.max(x1, x2);
        this.miny = Math.min(y1, y2);
        this.maxy = Math.max(y1, y2);
        this.minz = Math.min(z1, z2);
        this.maxz = Math.max(z1, z2);
        this.urls = List.copyOf(urls);
        List<String> aligned = new java.util.ArrayList<>(urls.size());
        for (int i = 0; i < urls.size(); i++) {
            aligned.add(i < aliases.size() && aliases.get(i) != null ? aliases.get(i) : "");
        }
        this.aliases = List.copyOf(aligned);
        this.above = Set.copyOf(above);
    }

    /** Returns a copy of this zone with {@code newAbove} as its priority set. */
    public AmbientZone withAbove(Set<UUID> newAbove) {
        return new AmbientZone(id, name, world, x1, y1, z1, x2, y2, z2, urls, aliases, newAbove);
    }

    public Set<UUID> above() {
        return above;
    }

    /** Returns the number of blocks in the box. */
    public long volume() {
        return (long) (maxx - minx + 1) * (maxy - miny + 1) * (maxz - minz + 1);
    }

    public List<String> aliases() {
        return aliases;
    }

    public UUID id() {
        return id;
    }

    public String name() {
        return name;
    }

    public UUID world() {
        return world;
    }

    public int x1() {
        return x1;
    }

    public int y1() {
        return y1;
    }

    public int z1() {
        return z1;
    }

    public int x2() {
        return x2;
    }

    public int y2() {
        return y2;
    }

    public int z2() {
        return z2;
    }

    public List<String> urls() {
        return urls;
    }

    /** Returns whether the block containing {@code loc} lies inside the box (same world, bounds inclusive). */
    public boolean contains(Location loc) {
        World w = loc.getWorld();
        if (w == null || !w.getUID().equals(world)) return false;
        int bx = loc.getBlockX();
        int by = loc.getBlockY();
        int bz = loc.getBlockZ();
        return bx >= minx && bx <= maxx && by >= miny && by <= maxy && bz >= minz && bz <= maxz;
    }

    /** Returns the X coordinate of the box center, in world coordinates. */
    public double centerX() {
        return (minx + maxx) / 2.0 + 0.5;
    }

    /** Returns the Y coordinate of the box center, in world coordinates. */
    public double centerY() {
        return (miny + maxy) / 2.0 + 0.5;
    }

    /** Returns the Z coordinate of the box center, in world coordinates. */
    public double centerZ() {
        return (minz + maxz) / 2.0 + 0.5;
    }

    /**
     * Returns the squared distance, in blocks, from {@code loc} to the nearest point of the box
     * (0 inside, {@link Double#MAX_VALUE} in another world).
     */
    public double edgeDistanceSq(Location loc) {
        World w = loc.getWorld();
        if (w == null || !w.getUID().equals(world)) return Double.MAX_VALUE;
        double dx = AmbientZone.outside(loc.getX(), minx, maxx + 1);
        double dy = AmbientZone.outside(loc.getY(), miny, maxy + 1);
        double dz = AmbientZone.outside(loc.getZ(), minz, maxz + 1);
        return dx * dx + dy * dy + dz * dz;
    }

    private static double outside(double v, double min, double max) {
        return v < min ? min - v : (v > max ? v - max : 0);
    }
}
