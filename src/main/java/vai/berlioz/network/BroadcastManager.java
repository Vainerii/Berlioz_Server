package vai.berlioz.network;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import vai.berlioz.Messages;
import vai.berlioz.ambient.AmbientZone;
import vai.berlioz.ambient.AmbientZoneStore;

/**
 * Server-side brain of the music broadcast system: decides, for every online player, which track they should hear
 * and sends the matching orders over the Berlioz plugin channel.
 * <p>
 * Three kinds of sources exist: DJ broadcasts (a player's own music, centred on that player and following them),
 * server broadcasts (fixed in the world at a location, started by command or command block) and ambient zones
 * (looping playlists tied to an {@link AmbientZone}). A single task ({@link #tick()}) runs every
 * {@link #TICK_PERIOD} ticks and picks one source per player (server over DJ over ambient). Players without the
 * mod only receive a clickable chat link. Playback position is tracked by wall-clock time so late joiners can be
 * started at the right offset. All state is accessed from the main server thread only.
 */
public final class BroadcastManager implements Listener {
    /** Fade value meaning "use the client's own fade setting". */
    static final float FADE_CLIENT_DEFAULT = -1f;
    /** Upper bound in seconds for a DJ-chosen fade. */
    private static final float MAX_FADE = 30f;
    /** Period in server ticks of the main {@link #tick()} task. */
    private static final int TICK_PERIOD = 10;
    /** Maximum broadcast radius in blocks. */
    private static final int MAX_RADIUS = 256;
    private static final byte[] EMPTY = new byte[0];
    /** Play-order kind: DJ broadcast. */
    private static final byte KIND_DJ = 0x0;
    /** Play-order kind: ambient zone track. */
    private static final byte KIND_AMBIENT = 0x1;
    /** Play-order kind: server (world-placed) broadcast. */
    private static final byte KIND_SERVER = 0x2;
    /** Maximum number of times a DJ listener whose track ended early is re-synced to the DJ's timeline. */
    private static final int MAX_RESYNCS_PER_TRACK = 3;
    /** Maximum title length in characters kept for a DJ broadcast. */
    private static final int MAX_TITLE_CHARS = 128;
    /** Seconds past a track's duration before the timeline check declares it ended. */
    private static final double END_SLACK_S = 1.0;
    /** Seconds before the end of a track within which a listener's "track ended" report is not a premature end. */
    private static final double NEAR_END_S = 2.0;
    /** Minimum track length in seconds assumed for a server source whose duration was learned from the timeline. */
    private static final float MIN_SERVER_TRACK_S = 5f;
    /** Extra blocks beyond a DJ's radius in which an approaching player is told to pre-cache the track. */
    private static final int APPROACH_MARGIN = 20;
    /** Minimum delay in milliseconds between two server-broadcast restarts for the same listener. */
    private static final long MIN_SERVER_LOOP_MS = 5000L;
    /** Age in milliseconds after which a server source is removed regardless of anything else (8 hours). */
    private static final long SERVER_SOURCE_MAX_AGE_MS = 8L * 3600L * 1000L;
    /** Number of ticks between two prunes of the server sources. */
    private static final int PRUNE_EVERY_TICKS = 20;
    /** Longest time in ms a SYNC_REQUEST is kept waiting for the DJ's real start (old DJ clients never report it). */
    private static final long SYNC_MAX_WAIT_MS = 5000L;

    /** One active broadcast, either a DJ's (owned by a player) or a server one (fixed at {@link #origin}). */
    private static final class Source {
        /** Owning player for a DJ source, or a UUID derived from the location for a server source. */
        private UUID ownerId;
        /** Centre of a server source; null for DJ sources, which follow their owner. */
        private Location origin;
        private boolean server;
        /** Whether the server source was started by a command block (removed when the block disappears). */
        private boolean commandBlock;
        /** Creation time (epoch ms) of a server source; unused for DJ sources. */
        private long createdMillis;
        private String url;
        /** Audible radius in blocks. */
        private int radius;
        private boolean paused;
        /** Playback position in seconds at {@link #startMillis}, or the frozen position while paused. */
        private double baseOffset;
        /** Epoch ms at which {@link #baseOffset} was valid. */
        private long startMillis;
        /** DJ-chosen fade in seconds listeners apply on stop, seek and track change; may be client default. */
        private float fade = FADE_CLIENT_DEFAULT;
        /** Track length in seconds, 0 while unknown. */
        private float duration = 0f;
        private boolean ended;
        private String title = "";
        /**
         * Whether the timeline is anchored on the owner's real playback start (PLAYBACK_STARTED received since
         * the last start or seek). Always true for server sources, whose timeline is the server clock.
         */
        private boolean startConfirmed;

        /** Returns the current playback position in seconds. */
        private double offset(long now) {
            return paused ? baseOffset : baseOffset + (now - startMillis) / 1000.0;
        }

        /** Whether the position is at least {@code slack} seconds past the end; always false while duration is unknown. */
        private boolean over(long now, double slack) {
            return duration > 0f && offset(now) >= duration + slack;
        }
    }

    /** What a player is currently being served, so the tick only sends orders on change. */
    private static final class Heard {
        /** Source id: DJ owner, server source owner id, or ambient zone id depending on the flags. */
        private UUID source;
        private String url;
        private boolean isPaused;
        /** True for an ambient zone track. */
        private boolean isAmbiant;
        /** True for a server broadcast. If both flags are false, the source is a DJ. */
        private boolean isServer;
        /** Index in the zone's URL list of the ambient track playing; ambient only. */
        private int ambientIndex;
        /** Number of re-syncs already sent for the current DJ track. */
        private int resyncs;
    }

    private final JavaPlugin plugin;
    private final AmbientZoneStore zones;
    /** Delay in milliseconds before ambient music may start after a broadcast was lost. */
    private final long graceMillis;
    /** Active DJ sources by owner UUID. */
    private final Map<UUID, Source> sources = new HashMap<>();
    /** What each player is currently hearing, by player UUID. */
    private final Map<UUID, Heard> heard = new HashMap<>();
    /** Per player, epoch ms until which ambient music is held back after a broadcast stopped. */
    private final Map<UUID, Long> graceUntil = new HashMap<>();
    /** Last permission state sent per player (bit 0: playlist, bit 1: ambient). */
    private final Map<UUID, Integer> permSent = new HashMap<>();
    /** Last track URL each approaching player was told to pre-cache, to avoid resend. */
    private final Map<UUID, String> approachCached = new HashMap<>();
    /** Last track URL each modless player was sent a chat link for, to avoid resend. */
    private final Map<UUID, String> chatNotified = new HashMap<>();
    /** Last time (epoch ms) each player looped the server broadcast, to throttle a failing stream. */
    private final Map<UUID, Long> lastServerLoop = new HashMap<>();
    /** Active server sources by location key (see {@link #serverKey(Location)}). */
    private final Map<String, Source> serverSources = new HashMap<>();
    /** Ticks since the last server-source prune. */
    private int pruneCounter = 0;
    /** SYNC_REQUESTs waiting for their DJ's real start, by player UUID. */
    private final Map<UUID, PendingSync> pendingSyncs = new HashMap<>();

    /** A listener's SYNC_REQUEST kept until the DJ's timeline is anchored. */
    private static final class PendingSync {
        private final String url;
        /** Epoch ms of reception, to report how long it was held and to give up after {@link #SYNC_MAX_WAIT_MS}. */
        private final long receivedMillis;

        PendingSync(String url, long receivedMillis) {
            this.url = url;
            this.receivedMillis = receivedMillis;
        }
    }

    BroadcastManager(JavaPlugin plugin, AmbientZoneStore zones, long graceMillis) {
        this.plugin = plugin;
        this.zones = zones;
        this.graceMillis = graceMillis;
    }

    /** Registers the quit listener and starts the repeating {@link #tick()} task. */
    void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, TICK_PERIOD, TICK_PERIOD);
    }

    /**
     * Starts (or replaces) the DJ broadcast of a player; listeners are served on the next tick.
     * Values are sanitised: radius is clamped to 1..{@link #MAX_RADIUS}, the title truncated, fade clamped.
     *
     * @param fade     fade in seconds, or {@link #FADE_CLIENT_DEFAULT}
     * @param duration track length in seconds, 0 if unknown
     */
    void startBroadcast(Player owner, int radius, String url, float fade, float duration, String title) {
        Source s = new Source();
        s.title = title.length() > MAX_TITLE_CHARS ? title.substring(0, MAX_TITLE_CHARS) : title;
        s.ownerId = owner.getUniqueId();
        s.url = url;
        s.fade = BroadcastManager.clampFade(fade);
        s.duration = Math.max(0f, duration);
        s.radius = Math.max(1, Math.min(radius, MAX_RADIUS));
        s.paused = false;
        s.baseOffset = 0;
        s.startMillis = System.currentTimeMillis();
        sources.put(s.ownerId, s);
        UUID ownerId = s.ownerId;
        heard.values().removeIf(h -> ownerId.equals(h.source) && !h.isAmbiant);
    }

    /**
     * Re-anchors the DJ timeline to the position the owner's client actually started playing at.
     * Ignored if the URL does not match the current track, the source is paused or ended, or the position is invalid.
     *
     * @param position playback position in seconds
     */
    void playbackStarted(Player owner, String url, float position) {
        Source s = sources.get(owner.getUniqueId());
        if (s == null || s.paused || s.ended || !s.url.equals(url)) return;
        if (!Float.isFinite(position) || position < 0f) return;
        if (s.duration > 0f && position > s.duration) return;
        s.baseOffset = position;
        s.startMillis = System.currentTimeMillis();
        s.startConfirmed = true;
        processPendingSyncs(s.startMillis);
    }

    void pauseBroadcast(Player owner) {
        Source s = sources.get(owner.getUniqueId());
        if (s != null && !s.paused) {
            s.baseOffset = s.offset(System.currentTimeMillis());
            s.paused = true;
        }
    }

    void resumeBroadcast(Player owner) {
        Source s = sources.get(owner.getUniqueId());
        if (s != null && s.paused) {
            s.startMillis = System.currentTimeMillis();
            s.paused = false;
        }
    }

    /**
     * Ends the DJ broadcast of a player and immediately sends a stop order to its current DJ listeners.
     * Those listeners are held back from ambient music for the grace delay.
     *
     * @param fade fade in seconds listeners apply, or {@link #FADE_CLIENT_DEFAULT}
     */
    void stopBroadcast(Player owner, float fade) {
        Source s = sources.remove(owner.getUniqueId());
        if (s == null) return;
        long now = System.currentTimeMillis();
        byte[] body = BroadcastManager.fadeBody(BroadcastManager.clampFade(fade));
        heard.entrySet().removeIf(e -> {
            Heard h = e.getValue();
            if (h.isAmbiant || h.isServer || !s.ownerId.equals(h.source)) return false;
            Player listener = Bukkit.getPlayer(e.getKey());
            if (listener != null) BerliozNetwork.send(listener, MessageType.STOP_ORDER, body);
            graceUntil.put(e.getKey(), now + graceMillis);
            return true;
        });
    }

    /**
     * Starts (or replaces) a server broadcast fixed at a world location, keyed by its block coordinates.
     * Current listeners of a replaced source are forgotten so they get a fresh play order on the next tick.
     *
     * @param radius       audible radius in blocks, clamped to 1..{@link #MAX_RADIUS}
     * @param commandBlock whether it was started by a command block; the source is then removed once the block is gone
     */
    public void startServerBroadcast(Location origin, int radius, String url, boolean commandBlock) {
        String key = serverKey(origin);
        Source s = new Source();
        s.ownerId = serverOwnerId(key);
        s.origin = origin.clone();
        s.server = true;
        s.commandBlock = commandBlock;
        s.createdMillis = System.currentTimeMillis();
        s.url = url;
        s.radius = Math.max(1, Math.min(radius, MAX_RADIUS));
        s.paused = false;
        s.baseOffset = 0;
        s.startMillis = System.currentTimeMillis();
        serverSources.put(key, s);
        UUID ownerId = s.ownerId;
        heard.entrySet().removeIf(e -> {
            if (e.getValue().isServer && ownerId.equals(e.getValue().source)) {
                lastServerLoop.remove(e.getKey());
                return true;
            }
            return false;
        });
    }

    /**
     * Removes the closest server broadcast, in the same world as {@code near}, whose radius covers it.
     * Listeners are not notified here; they are stopped by the next tick.
     */
    public void stopServerBroadcast(Location near) {
        String bestKey = null;
        double bestSq = Double.MAX_VALUE;
        for (Map.Entry<String, Source> e : serverSources.entrySet()) {
            Source s = e.getValue();
            Location o = s.origin;
            if (o.getWorld() == null || near.getWorld() == null
                    || !o.getWorld().equals(near.getWorld())) {
                continue;
            }
            double distSq = o.distanceSquared(near);
            if (distSq <= (double) s.radius * s.radius && distSq < bestSq) {
                bestSq = distSq;
                bestKey = e.getKey();
            }
        }
        if (bestKey != null) {
            serverSources.remove(bestKey);
        }
    }


    /** Removes expired server sources and those whose command block no longer exists. */
    private void pruneServerSources(long now) {
        serverSources.values().removeIf(s -> shouldRemoveServer(s, now));
    }

    private static boolean shouldRemoveServer(Source s, long now) {
        if (now - s.createdMillis > SERVER_SOURCE_MAX_AGE_MS) {
            return true;  // 8h backstop
        }
        return s.commandBlock && commandBlockGone(s.origin);
    }

    /** Whether the block at {@code origin} is loaded and no longer a command block; false if its chunk is unloaded. */
    private static boolean commandBlockGone(Location origin) {
        var world = origin.getWorld();
        if (world == null) return false;
        if (!world.isChunkLoaded(origin.getBlockX() >> 4, origin.getBlockZ() >> 4)) return false;
        Material type = origin.getBlock().getType();
        return type != Material.COMMAND_BLOCK
                && type != Material.CHAIN_COMMAND_BLOCK
                && type != Material.REPEATING_COMMAND_BLOCK;
    }

    /** Builds the map key of a server source: world UID plus block coordinates. */
    private static String serverKey(Location loc) {
        UUID world = loc.getWorld() != null ? loc.getWorld().getUID() : new UUID(0L, 0L);
        return world + ":" + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ();
    }

    /** Derives a stable pseudo owner UUID for a server source from its key. */
    private static UUID serverOwnerId(String key) {
        return UUID.nameUUIDFromBytes(("berlioz-server:" + key).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Moves the DJ timeline to {@code offsetSeconds} and re-sends a play order to every current DJ listener.
     *
     * @param fade fade in seconds listeners apply, or {@link #FADE_CLIENT_DEFAULT}
     */
    void seekBroadcast(Player owner, float offsetSeconds, float fade) {
        Source s = sources.get(owner.getUniqueId());
        if (s == null) return;
        s.fade = BroadcastManager.clampFade(fade);
        s.ended = false;
        s.baseOffset = Math.max(0f, offsetSeconds);
        s.startMillis = System.currentTimeMillis();
        s.startConfirmed = false;
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Heard> e : heard.entrySet()) {
            Heard h = e.getValue();
            if (!h.isAmbiant && s.ownerId.equals(h.source)) {
                Player listener = Bukkit.getPlayer(e.getKey());
                if (listener != null) {
                    h.resyncs = 0;
                    sendPlayOrder(listener, s, now);
                }
            }
        }
    }


    /**
     * Handles a "track ended" report from a client: ends the DJ source, restarts a listener, loops a server source
     * or advances to the next ambient track, depending on what the player was hearing.
     *
     * @param reportedDuration track length in seconds if the client knows it, otherwise 0 or less
     */
    public void askNext(Player player, float reportedDuration) {
        UUID id = player.getUniqueId();
        Heard last = heard.get(id);
        if (last == null) return;
        if (last.isServer) {
            serverTrackEnded(player, last, reportedDuration);
            return;
        }
        if (!last.isAmbiant) {
            djTrackEnded(player, last, reportedDuration);
            return;
        }
        AmbientZone zone = zones.get(last.source);
        if (zone == null || zone.urls().isEmpty() || !zone.contains(player.getLocation())) return;
        sendAmbient(player, zone, last.ambientIndex + 1);
    }

    /**
     * A DJ track ended on a client. The owner's report ends the source; a listener's report is treated as a
     * dropout and re-synced unless the timeline is within {@link #NEAR_END_S} of the end.
     */
    private void djTrackEnded(Player player, Heard last, float reportedDuration) {
        Source dj = sources.get(last.source);
        if (dj == null || !dj.url.equals(last.url)) return;
        if (dj.duration <= 0f && reportedDuration > 0f) dj.duration = reportedDuration;
        if (player.getUniqueId().equals(dj.ownerId)) {
            endDjSource(dj);
            return;
        }
        if (dj.ended || dj.over(System.currentTimeMillis(), -NEAR_END_S)) return;
        resyncDjListener(player, last);
    }

    /** Marks a DJ source as ended once and tells its owner with a SOURCE_ENDED message carrying the URL. */
    private void endDjSource(Source dj) {
        if (dj.ended) return;
        dj.ended = true;
        Player owner = Bukkit.getPlayer(dj.ownerId);
        if (owner == null) return;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeUTF(dj.url);
        } catch (IOException e) {
            return;
        }
        BerliozNetwork.send(owner, MessageType.SOURCE_ENDED, baos.toByteArray());
    }

    /** Re-sends the DJ's current position to a listener whose track ended early, at most {@link #MAX_RESYNCS_PER_TRACK} times. */
    private void resyncDjListener(Player player, Heard last) {
        if (last.resyncs >= MAX_RESYNCS_PER_TRACK) return;
        Source dj = sources.get(last.source);
        if (dj == null || dj.paused) return;
        Player owner = Bukkit.getPlayer(dj.ownerId);
        if (owner == null || !owner.getWorld().equals(player.getWorld())) return;
        double distSq = owner.getLocation().distanceSquared(player.getLocation());
        if (distSq > (double) dj.radius * dj.radius) return;
        last.resyncs++;
        sendPlayOrder(player, dj, System.currentTimeMillis());
    }

    /**
     * A server track ended on a client. Learns the track duration if unknown; removes the source when its timeline
     * is over, otherwise re-syncs the listener (throttled by {@link #MIN_SERVER_LOOP_MS}).
     */
    private void serverTrackEnded(Player player, Heard last, float reportedDuration) {
        Source s = serverSourceById(last.source);
        if (s == null || !s.url.equals(last.url) || !covers(s, player)) return;
        long now = System.currentTimeMillis();
        if (s.duration <= 0f) {
            // Learn the track length: from the client if it knows it, else from the timeline
            float learned = reportedDuration > 0f ? reportedDuration : (float) s.offset(now);
            s.duration = Math.max(MIN_SERVER_TRACK_S, learned);
        }
        if (s.over(now, -NEAR_END_S)) {
            endServerSource(s);
            return;
        }
        // This listener ended early (drop, late start): put them back on the shared timeline
        Long prev = lastServerLoop.get(player.getUniqueId());
        if (prev != null && now - prev < MIN_SERVER_LOOP_MS) return;
        lastServerLoop.put(player.getUniqueId(), now);
        sendPlayOrder(player, s, now);
    }

    private void endServerSource(Source s) {
        serverSources.values().remove(s);
    }

    /** Ends DJ sources and drops server sources whose known duration has elapsed by more than {@link #END_SLACK_S}. */
    private void checkTimelines(long now) {
        for (Source s : sources.values()) {
            if (!s.ended && s.over(now, END_SLACK_S)) endDjSource(s);
        }
        serverSources.values().removeIf(s -> s.over(now, END_SLACK_S));
    }

    /** Forgets all per-player state of a leaving player, including their DJ source. */
    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        sources.remove(id);
        heard.remove(id);
        graceUntil.remove(id);
        permSent.remove(id);
        approachCached.remove(id);
        chatNotified.remove(id);
        lastServerLoop.remove(id);
        pendingSyncs.remove(id);
    }

    /**
     * Handles a listener's SYNC_REQUEST: answers with the timeline position of the source it hears, or keeps the
     * request until the DJ's real start is known (at most {@link #SYNC_MAX_WAIT_MS}).
     */
    void syncRequest(Player player, String url) {
        long now = System.currentTimeMillis();
        pendingSyncs.put(player.getUniqueId(), new PendingSync(url, now));
        processPendingSyncs(now);
    }

    /** Answers every pending SYNC_REQUEST that can be answered now; drops those of offline players. */
    private void processPendingSyncs(long now) {
        pendingSyncs.entrySet().removeIf(e -> {
            Player p = Bukkit.getPlayer(e.getKey());
            return p == null || trySendSync(p, e.getValue(), now);
        });
    }

    /**
     * Sends SYNC_POSITION for one request if possible. A request for a track the player is no longer served is
     * answered with a negative position (play uncorrected).
     *
     * @return true if answered, false to keep it waiting
     */
    private boolean trySendSync(Player p, PendingSync req, long now) {
        Heard h = heard.get(p.getUniqueId());
        Source s = null;
        if (h != null && !h.isAmbiant && req.url.equals(h.url)) {
            s = h.isServer ? serverSourceById(h.source) : sources.get(h.source);
        }
        if (s == null || !s.url.equals(req.url)) {
            sendSyncPosition(p, req.url, -1f, false, now - req.receivedMillis);
            return true;
        }
        boolean waitForDj = !s.server && !s.startConfirmed && !s.paused
                && !p.getUniqueId().equals(s.ownerId) && now - req.receivedMillis < SYNC_MAX_WAIT_MS;
        if (waitForDj) return false;
        sendSyncPosition(p, req.url, (float) s.offset(now), s.paused, now - req.receivedMillis);
        return true;
    }

    /** Sends SYNC_POSITION: url, position in seconds (negative = no correction), paused, time held in ms. */
    private static void sendSyncPosition(Player p, String url, float position, boolean paused, long heldMs) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeUTF(url);
            out.writeFloat(position);
            out.writeBoolean(paused);
            out.writeInt((int) Math.min(Integer.MAX_VALUE, heldMs));
        } catch (IOException e) {
            return;
        }
        BerliozNetwork.send(p, MessageType.SYNC_POSITION, baos.toByteArray());
    }

    /**
     * Main periodic task. Prunes server sources, checks timelines, then for each online player picks the active
     * source (server, else nearest DJ) and serves it; with none, serves ambient music or silence and pre-caching.
     * Players without the mod only get a chat link.
     */
    private void tick() {
        long now = System.currentTimeMillis();
        if (++pruneCounter >= PRUNE_EVERY_TICKS) {
            pruneCounter = 0;
            pruneServerSources(now);
        }
        checkTimelines(now);
        if (!pendingSyncs.isEmpty()) processPendingSyncs(now);
        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            boolean hasMod = hasBerlioz(p);
            if (hasMod) refreshPermission(p, id); // Must do it like that bc no real way to detect changes
            Source serverSrc = findServerSource(p);
            Source active = serverSrc != null ? serverSrc : nearestSource(p);
            if (active != null) {
                graceUntil.remove(id);
                approachCached.remove(id);
                if (!hasMod)
                    notifyChatLink(p, id, active.url);
                else if (active.server)
                    serveServer(p, id, active, now);
                else
                    serveDj(p, id, active, now);
            } else {
                chatNotified.remove(id);
                if (hasMod) {
                    serveAmbientOrSilence(p, id, now);
                    precacheApproaching(p, id);
                }
            }
        }
    }

    /**
     * Starts a DJ source for a player if they are not already hearing it, otherwise propagates pause/resume changes.
     * Does nothing once the source has ended or its timeline is over.
     */
    private void serveDj(Player p, UUID id, Source dj, long now) {
        if (dj.ended || dj.over(now, 0)) return;
        Heard last = heard.get(id);
        if (last == null || last.isAmbiant || last.isServer
                || !last.source.equals(dj.ownerId) || !last.url.equals(dj.url)) {
            sendPlayOrder(p, dj, now);
            Heard h = new Heard();
            h.source = dj.ownerId;
            h.url = dj.url;
            h.isPaused = dj.paused;
            h.isAmbiant = false;
            h.isServer = false;
            heard.put(id, h);
        } else if (last.isPaused != dj.paused) {
            BerliozNetwork.send(p, dj.paused ? MessageType.PAUSE_ORDER : MessageType.RESUME_ORDER, EMPTY);
            last.isPaused = dj.paused;
        }
    }


    /** Starts a server source for a player if they are not already hearing it. */
    private void serveServer(Player p, UUID id, Source src, long now) {
        Heard last = heard.get(id);
        if (last == null || !last.isServer
                || !last.source.equals(src.ownerId) || !last.url.equals(src.url)) {
            sendPlayOrder(p, src, now);
            Heard h = new Heard();
            h.source = src.ownerId;
            h.url = src.url;
            h.isServer = true;
            heard.put(id, h);
        }
    }

    /**
     * Called when no broadcast covers the player. Stops a lost DJ/server broadcast and starts the grace delay, then
     * once the delay has passed starts the ambient zone at the player's location or stops music if there is none.
     */
    private void serveAmbientOrSilence(Player p, UUID id, long now) {
        Heard last = heard.get(id);
        if (last != null && !last.isAmbiant) {
            // Just lost a DJ or server broadcast: stop now and hold ambient back for the grace delay.
            BerliozNetwork.send(p, MessageType.STOP_ORDER, BroadcastManager.fadeBody(FADE_CLIENT_DEFAULT));
            heard.remove(id);
            graceUntil.put(id, now + graceMillis);
            return;
        }
        Long until = graceUntil.get(id);
        if (until != null) {
            if (now < until) return;
            graceUntil.remove(id);
        }
        AmbientZone zone = zones.zoneAt(p.getLocation());
        if (zone == null || zone.urls().isEmpty()) {
            if (last != null) {
                BerliozNetwork.send(p, MessageType.STOP_ORDER, BroadcastManager.fadeBody(FADE_CLIENT_DEFAULT));
                heard.remove(id);
            }
            return;
        }
        if (last != null && last.isAmbiant && zone.id().equals(last.source)) return;
        sendAmbient(p, zone, 0);
    }

    /** Sends the PERMISSION message (playlist, ambient flags) when the player's permissions differ from the last sent. */
    private void refreshPermission(Player p, UUID id) {
        boolean playlist = p.hasPermission(BerliozNetwork.PLAYLIST_PERMISSION);
        boolean ambient = p.hasPermission(BerliozNetwork.AMBIENT_PERMISSION);
        int state = (playlist ? 1 : 0) | (ambient ? 2 : 0);
        Integer prev = permSent.get(id);
        if (prev == null || prev != state) {
            BerliozNetwork.sendPermission(p);
            permSent.put(id, state);
        }
    }

    /** Returns the closest DJ source (by owner position) whose radius covers the listener, or null. */
    private Source nearestSource(Player listener) {
        Location at = listener.getLocation();
        Source best = null;
        double bestSq = Double.MAX_VALUE;
        for (Source s : sources.values()) {
            Player owner = Bukkit.getPlayer(s.ownerId);
            if (owner == null || !owner.getWorld().equals(listener.getWorld())) continue;
            double distSq = owner.getLocation().distanceSquared(at);
            if (distSq <= (double) s.radius * s.radius && distSq < bestSq) {
                bestSq = distSq;
                best = s;
            }
        }
        return best;
    }

    /** Returns the closest server source covering the player, or null. */
    private Source findServerSource(Player p) {
        Source best = null;
        double bestSq = Double.MAX_VALUE;
        for (Source s : serverSources.values()) {
            if (covers(s, p)) {
                double distSq = s.origin.distanceSquared(p.getLocation());
                if (distSq < bestSq) {
                    bestSq = distSq;
                    best = s;
                }
            }
        }
        return best;
    }

    /** Whether the server source is in the player's world and its radius covers them. */
    private static boolean covers(Source s, Player p) {
        Location o = s.origin;
        return o != null && o.getWorld() != null && o.getWorld().equals(p.getWorld())
                && o.distanceSquared(p.getLocation()) <= (double) s.radius * s.radius;
    }

    /** Finds a server source by its pseudo owner id, or null. */
    private Source serverSourceById(UUID id) {
        for (Source s : serverSources.values()) {
            if (s.ownerId.equals(id)) return s;
        }
        return null;
    }

    /** Whether the client registered the Berlioz plugin channel, i.e. has the mod. */
    private static boolean hasBerlioz(Player p) {
        return p.getListeningPluginChannels().contains(BerliozChannel.KEY);
    }

    /** Returns the closest DJ source whose radius does not yet cover the listener but is within the approach margin. */
    private Source approachingSource(Player listener) {
        Location at = listener.getLocation();
        Source best = null;
        double bestSq = Double.MAX_VALUE;
        for (Source s : sources.values()) {
            Player owner = Bukkit.getPlayer(s.ownerId);
            if (owner == null || !owner.getWorld().equals(listener.getWorld())) continue;
            double distSq = owner.getLocation().distanceSquared(at);
            int band = s.radius + APPROACH_MARGIN;
            if (distSq > (double) s.radius * s.radius && distSq <= (double) band * band && distSq < bestSq) {
                bestSq = distSq;
                best = s;
            }
        }
        return best;
    }

    /** Tells a player approaching a DJ to pre-cache its current track, once per track. */
    private void precacheApproaching(Player p, UUID id) {
        Source s = approachingSource(p);
        if (s == null) {
            approachCached.remove(id);
            return;
        }
        if (s.url.equals(approachCached.get(id))) return;  // cache already asked
        BerliozNetwork.send(p, MessageType.CACHE_ORDER, s.url.getBytes(StandardCharsets.UTF_8));
        approachCached.put(id, s.url);
    }

    /** Sends a modless player a clickable chat link to the current track, once per track. */
    private void notifyChatLink(Player p, UUID id, String url) {
        if (url.equals(chatNotified.get(id))) return;
        chatNotified.put(id, url);
        if (!url.startsWith("http")) return; // only web URLs can be made clickable
        Messages.Lang lang = Messages.langOf(p);
        Component link = Component.text(Messages.get(lang, "music.listen"))
                .color(NamedTextColor.WHITE)
                .decorate(TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(Component.text(url)));
        p.sendMessage(Component.text(Messages.get(lang, "music.prefix"), NamedTextColor.AQUA)
                .append(link)
                .append(Component.text(Messages.get(lang, "music.suffix"), NamedTextColor.AQUA)));
    }

    /** Sends the ambient track at {@code index} (wrapped around the list) of the zone to the listener and records it. */
    private void sendAmbient(Player listener, AmbientZone zone, int index) {
        List<String> urls = zone.urls();
        int idx = ((index % urls.size()) + urls.size()) % urls.size();
        String url = urls.get(idx);
        sendPlayOrder(listener, url, 0f, false, KIND_AMBIENT, FADE_CLIENT_DEFAULT, zone.aliases().get(idx));
        if (urls.size() > 1) {
            // Resolve the next track ahead so it starts without waiting (stream URL, YouTube ad delay)
            String next = urls.get((idx + 1) % urls.size());
            BerliozNetwork.send(listener, MessageType.CACHE_ORDER, next.getBytes(StandardCharsets.UTF_8));
        }
        Heard h = new Heard();
        h.source = zone.id();
        h.url = url;
        h.isPaused = false;
        h.isAmbiant = true;
        h.ambientIndex = idx;
        heard.put(listener.getUniqueId(), h);
    }

    /** Sends a play order for a DJ or server source at its current timeline position. Server sources use the client fade. */
    private static void sendPlayOrder(Player listener, Source source, long now) {
        byte kind = source.server ? KIND_SERVER : KIND_DJ;
        float fade = source.server ? FADE_CLIENT_DEFAULT : source.fade;
        sendPlayOrder(listener, source.url, (float) source.offset(now), source.paused, kind, fade, source.title);
    }

    /**
     * Sends a PLAY_ORDER. Body: float offset (seconds), boolean paused, byte kind, UTF url, float fade, UTF title.
     * The trailing fade and title fields are optional additions on the client side.
     */
    private static void sendPlayOrder(Player listener, String url, float offset, boolean paused, byte kind,
            float fade, String title) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeFloat(offset);
            out.writeBoolean(paused);
            out.writeByte(kind);
            out.writeUTF(url);
            out.writeFloat(fade);
            out.writeUTF(title);
        } catch (IOException e) {
            return;
        }
        BerliozNetwork.send(listener, MessageType.PLAY_ORDER, baos.toByteArray());
    }

    private static byte[] fadeBody(float fade) {
        return ByteBuffer.allocate(Float.BYTES).putFloat(fade).array();
    }

    /** Maps NaN or negative fades to {@link #FADE_CLIENT_DEFAULT} and caps the rest at {@link #MAX_FADE}. */
    private static float clampFade(float fade) {
        if (Float.isNaN(fade) || fade < 0f) return FADE_CLIENT_DEFAULT;
        return Math.min(fade, MAX_FADE);
    }
}
