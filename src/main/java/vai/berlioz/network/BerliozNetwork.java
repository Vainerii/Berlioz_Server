package vai.berlioz.network;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import vai.berlioz.Messages;
import vai.berlioz.ambient.AmbientZone;
import vai.berlioz.ambient.AmbientZoneStore;

/**
 * Server side of the Berlioz plugin-message protocol (see {@link MessageType}, {@link BerliozChannel}).
 * <p>
 * Registers the channel, dispatches incoming messages to per-type {@link Handler}s on the main server
 * thread, owns the {@link BroadcastManager} and the {@link AmbientZoneStore}, and implements the
 * zone list / save / delete / priority protocol. All state is static; {@link #init} must be called once
 * from the plugin's enable phase.
 */
public final class BerliozNetwork {
    /** Permission allowing a player to start and control DJ broadcasts and cache requests. */
    public static final String PLAYLIST_PERMISSION = "berlioz.playlist";

    /** Permission allowing a player to list and edit ambient zones. */
    public static final String AMBIENT_PERMISSION = "berlioz.ambient";

    /** Permission for the plugin's commands (checked outside this class). */
    public static final String COMMAND_PERMISSION = "berlioz.command";

    /** Maximum radius, in blocks, of a cache order; larger requests are clamped. */
    private static final int MAX_CACHE_RADIUS = 256;

    /** Default radius, in blocks, of a zone list when the client sends none. */
    private static final int NEARBY_RADIUS = 2000;

    /** Maximum radius, in blocks, of a zone list; larger requests are clamped. */
    private static final int MAX_LIST_RADIUS = 2000;
    /** Maximum number of zones in one zone list, and of ids accepted in a priority order. */
    private static final int MAX_LISTED_ZONES = 30;

    /** Maximum number of urls kept per zone on save; extra urls are dropped. */
    private static final int MAX_ZONE_URLS = 100;

    /** Receivers by message type byte. */
    private static final Map<Byte, Handler> HANDLERS = new HashMap<>();
    /** Radius of each player's last zone list request, reused when the list is re-sent after an edit. */
    private static final Map<UUID, Integer> zoneListRadius = new HashMap<>();
    /** Name filter of each player's last zone list request, reused when the list is re-sent. */
    private static final Map<UUID, String> zoneListFilter = new HashMap<>();

    /** Players whose client sent {@link MessageType#HELLO} this session; cleared on quit. */
    private static final Set<UUID> handshaked = new HashSet<>();

    private static BroadcastManager broadcasts;
    private static AmbientZoneStore ambientZones;

    private static JavaPlugin plugin;

    /** Receiver of one incoming message type. */
    public interface Handler {
        /**
         * Handles a message on the main server thread.
         *
         * @param player the sender
         * @param body   message bytes without the leading type byte
         */
        void handle(Player player, byte[] body);
    }

    private BerliozNetwork() {}

    /**
     * Registers the plugin channel, creates the zone store and broadcast manager, and registers all
     * message receivers and the join/quit listener.
     * <p>
     * Reads {@code ambient-grace-seconds} (default 3) from the config as the broadcast manager's grace period.
     *
     * @param owner the plugin owning the channel
     */
    public static void init(@NonNull JavaPlugin owner) {
        plugin = owner;
        var messenger = owner.getServer().getMessenger();
        messenger.registerOutgoingPluginChannel(owner, BerliozChannel.KEY);
        messenger.registerIncomingPluginChannel(owner, BerliozChannel.KEY, new Listener());

        ambientZones = new AmbientZoneStore(owner);
        long graceMillis = Math.max(0L, owner.getConfig().getLong("ambient-grace-seconds", 3)) * 1000L;
        broadcasts = new BroadcastManager(owner, ambientZones, graceMillis);
        broadcasts.start();

        owner.getServer().getPluginManager().registerEvents(new ConnectionListener(), owner);

        registerReceiver(MessageType.HELLO, (player, body) -> {
            handshaked.add(player.getUniqueId());
            String version = new String(body, StandardCharsets.UTF_8);
            owner.getLogger().info("Berlioz client " + version + " connected for " + player.getName());
            send(player, MessageType.WELCOME,
                    owner.getPluginMeta().getVersion().getBytes(StandardCharsets.UTF_8));
            sendPermission(player);
        });
        registerReceiver(MessageType.CACHE_REQUEST,
                (player, body) -> relayToNearby(player, body, MessageType.CACHE_ORDER, "cache"));

        registerReceiver(MessageType.BROADCAST_START, (player, body) -> {
            if (!player.hasPermission(PLAYLIST_PERMISSION)) return;
            int radius;
            String url;
            float fade;
            float duration;
            String title;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
                radius = in.readInt();
                url = in.readUTF();
                fade = BerliozNetwork.readOptionalFloat(in, BroadcastManager.FADE_CLIENT_DEFAULT);
                duration = BerliozNetwork.readOptionalFloat(in, -1f);
                title = in.available() > 0 ? in.readUTF() : "";
            } catch (IOException e) {
                return;
            }
            if (!url.isEmpty())
                broadcasts.startBroadcast(player, radius, url, fade, duration, title);
        });
        registerReceiver(MessageType.BROADCAST_PAUSE, (player, body) -> {
            if (player.hasPermission(PLAYLIST_PERMISSION)) {
                broadcasts.pauseBroadcast(player);
            }
        });
        registerReceiver(MessageType.BROADCAST_RESUME, (player, body) -> {
            if (player.hasPermission(PLAYLIST_PERMISSION)) {
                broadcasts.resumeBroadcast(player);
            }
        });
        registerReceiver(MessageType.BROADCAST_STOP, (player, body) -> {
            float fade = BroadcastManager.FADE_CLIENT_DEFAULT;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
                fade = BerliozNetwork.readOptionalFloat(in, BroadcastManager.FADE_CLIENT_DEFAULT);
            } catch (IOException ignored) {
                // Unreadable optional field = listeners use their own
            }
            broadcasts.stopBroadcast(player, fade);
        });
        registerReceiver(MessageType.BROADCAST_SEEK, (player, body) -> {
            if (!player.hasPermission(PLAYLIST_PERMISSION)) return;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
                float offset = in.readFloat();
                float fade = BerliozNetwork.readOptionalFloat(in, BroadcastManager.FADE_CLIENT_DEFAULT);
                broadcasts.seekBroadcast(player, offset, fade);
            } catch (IOException ignored) {
                // Malformed seek = ignored
            }
        });

        registerReceiver(MessageType.PLAYBACK_STARTED, (player, body) -> {
            if (!player.hasPermission(PLAYLIST_PERMISSION)) return;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
                String url = in.readUTF();
                float position = in.readFloat();
                broadcasts.playbackStarted(player, url, position);
            } catch (IOException ignored) {
            }
        });

        registerReceiver(MessageType.SYNC_REQUEST, (player, body) -> {
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
                broadcasts.syncRequest(player, in.readUTF());
            } catch (IOException ignored) {
                // Malformed request = no answer; the client starts uncorrected after its timeout
            }
        });

        registerReceiver(MessageType.ZONE_LIST_REQUEST, BerliozNetwork::handleZoneListRequest);
        registerReceiver(MessageType.ZONE_SAVE, BerliozNetwork::handleZoneSave);
        registerReceiver(MessageType.ZONE_DELETE, BerliozNetwork::handleZoneDelete);
        registerReceiver(MessageType.ZONE_PRIORITY, BerliozNetwork::handleZonePriority);
        registerReceiver(MessageType.ASK_NEXT, (player, body) -> {
            float duration = -1f;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
                duration = BerliozNetwork.readOptionalFloat(in, -1f);
            } catch (IOException ignored) { }
            broadcasts.askNext(player, duration);
        });
    }

    /** Reads a trailing optional float, or returns {@code fallback} when fewer than 4 bytes remain. */
    private static float readOptionalFloat(DataInputStream in, float fallback) throws IOException {
        return in.available() >= Float.BYTES ? in.readFloat() : fallback;
    }

    /** Sends {@link MessageType#PERMISSION}: playlist flag, ambient flag, then the supported feature bits. */
    static void sendPermission(Player player) {
        send(player, MessageType.PERMISSION, new byte[] {
            (byte) (player.hasPermission(PLAYLIST_PERMISSION) ? 1 : 0),
            (byte) (player.hasPermission(AMBIENT_PERMISSION) ? 1 : 0),
            (byte) (MessageType.FEATURE_PLAYBACK_STARTED | MessageType.FEATURE_SYNC)
        });
    }

    /**
     * Schedules the "install Berlioz" reminder for modless players on join, and drops per-player state on quit.
     * The reminder is controlled by {@code join-reminder.enabled} and {@code join-reminder.delay-seconds}.
     */
    private static final class ConnectionListener implements org.bukkit.event.Listener {
        @EventHandler
        public void onJoin(PlayerJoinEvent event) {
            if (!plugin.getConfig().getBoolean("join-reminder.enabled", true)) return;
            long delaySeconds = Math.max(1L, plugin.getConfig().getLong("join-reminder.delay-seconds", 60));
            UUID id = event.getPlayer().getUniqueId();
            Bukkit.getScheduler().runTaskLater(plugin, () -> sendJoinReminder(id), delaySeconds * 20L);
        }

        @EventHandler
        public void onQuit(PlayerQuitEvent event) {
            UUID id = event.getPlayer().getUniqueId();
            handshaked.remove(id);
            zoneListRadius.remove(id);
            zoneListFilter.remove(id);
        }
    }

    /**
     * Sends the clickable Modrinth link to a player still online who neither sent HELLO nor registered the
     * Berlioz channel. Uses {@code join-reminder.modrinth-url} from the config.
     */
    private static void sendJoinReminder(UUID id) {
        Player player = Bukkit.getPlayer(id);
        if (player == null || handshaked.contains(id)
                || player.getListeningPluginChannels().contains(BerliozChannel.KEY)) {
            return;
        }
        String url = plugin.getConfig().getString(
                "join-reminder.modrinth-url", "https://modrinth.com/mod/berlioz");
        Messages.Lang lang = Messages.langOf(player);
        Component link = Component.text(Messages.get(lang, "reminder.link"))
                .color(NamedTextColor.WHITE)
                .decorate(TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(Component.text(url)));
        player.sendMessage(Component.text(Messages.get(lang, "reminder.pre"), NamedTextColor.AQUA)
                .append(link)
                .append(Component.text(Messages.get(lang, "reminder.post"), NamedTextColor.AQUA)));
    }

    /**
     * Forwards a request body's url to every other player of the sender's world within the requested radius.
     * Body layout: [int radius][raw utf8 url]; the radius is clamped to 1..{@link #MAX_CACHE_RADIUS}.
     * Requires {@link #PLAYLIST_PERMISSION}; denied requests are logged. Malformed or empty bodies are ignored.
     *
     * @param orderType message type sent to each recipient, with the url bytes as body
     * @param label     verb used in log messages
     */
    private static void relayToNearby(Player sender, byte[] body, byte orderType, String label) {
        if (!sender.hasPermission(PLAYLIST_PERMISSION)) {
            plugin.getLogger().info(
                    "Denied " + label + " request from " + sender.getName() + " (no permission)");
            return;
        }
        if (body.length < Integer.BYTES) return;
        ByteBuffer buf = ByteBuffer.wrap(body);
        int radius = Math.max(1, Math.min(buf.getInt(), MAX_CACHE_RADIUS));
        byte[] urlBytes = new byte[buf.remaining()];
        buf.get(urlBytes);
        String url = new String(urlBytes, StandardCharsets.UTF_8);
        if (url.isEmpty()) return;

        Location origin = sender.getLocation();
        double maxDistanceSq = (double) radius * radius;
        int sent = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.equals(sender) || !p.getWorld().equals(sender.getWorld())) continue;
            if (p.getLocation().distanceSquared(origin) <= maxDistanceSq) {
                send(p, orderType, urlBytes);
                sent++;
            }
        }
        plugin.getLogger().info(
                sender.getName() + " asked " + sent + " nearby player(s) to " + label + " " + url);
    }

    /**
     * Starts a server-originated broadcast (kind "server") at a location; delegates to
     * {@link BroadcastManager}.
     *
     * @param radius       radius in blocks
     * @param commandBlock whether the broadcast was triggered by a command block
     */
    public static void startServerBroadcast(Location origin, int radius, String url, boolean commandBlock) {
        broadcasts.startServerBroadcast(origin, radius, url, commandBlock);
    }

    /** Stops the server broadcast near the given location; delegates to {@link BroadcastManager}. */
    public static void stopServerBroadcast(Location near) {
        broadcasts.stopServerBroadcast(near);
    }

    /**
     * Sends {@link MessageType#CACHE_ORDER} for the url to every player of the origin's world within the radius
     * (clamped to 1..{@link #MAX_CACHE_RADIUS} blocks). No permission check.
     */
    public static void broadcastCache(Location origin, int radius, String url) {
        if (origin.getWorld() == null || url.isEmpty()) return;
        int r = Math.max(1, Math.min(radius, MAX_CACHE_RADIUS));
        double maxDistanceSq = (double) r * r;
        byte[] urlBytes = url.getBytes(StandardCharsets.UTF_8);
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getWorld().equals(origin.getWorld())
                    && p.getLocation().distanceSquared(origin) <= maxDistanceSq) {
                send(p, MessageType.CACHE_ORDER, urlBytes);
            }
        }
    }

    /**
     * Handles {@link MessageType#ZONE_LIST_REQUEST}: remembers the player's radius and name filter for later
     * re-sends, then replies with the zone list. Requires {@link #AMBIENT_PERMISSION}.
     * Missing fields default to {@link #NEARBY_RADIUS} and no filter.
     */
    private static void handleZoneListRequest(Player player, byte[] body) {
        if (!player.hasPermission(AMBIENT_PERMISSION)) return;
        int radius = NEARBY_RADIUS;
        String nameFilter = "";
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.available() >= Integer.BYTES) radius = in.readInt();
            if (in.available() > 0) nameFilter = in.readUTF().strip();
        } catch (IOException ignored) {
        }
        zoneListRadius.put(player.getUniqueId(), radius);
        zoneListFilter.put(player.getUniqueId(), nameFilter);
        sendZoneList(player, radius, nameFilter);
    }

    /**
     * Sends {@link MessageType#ZONE_LIST}: up to {@link #MAX_LISTED_ZONES} zones near the player (radius clamped
     * to 1..{@link #MAX_LIST_RADIUS} blocks, filtered by name), their alias blocks, then the zones containing
     * the player's current position. Nothing is sent if serialization fails.
     */
    private static void sendZoneList(Player player, int radius, String nameFilter) {
        int r = Math.max(1, Math.min(radius, MAX_LIST_RADIUS));
        List<AmbientZone> nearby = ambientZones.nearby(player.getLocation(), r, nameFilter, MAX_LISTED_ZONES);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(nearby.size());
            for (AmbientZone z : nearby) {
                writeZone(out, z);
            }
            for (AmbientZone z : nearby) {
                out.writeInt(z.aliases().size());
                for (String alias : z.aliases()) {
                    out.writeUTF(alias);
                }
            }
            List<AmbientZone> here = ambientZones.zonesAt(player.getLocation());
            out.writeInt(here.size());
            for (AmbientZone z : here) {
                out.writeLong(z.id().getMostSignificantBits());
                out.writeLong(z.id().getLeastSignificantBits());
                out.writeUTF(z.name());
            }
        } catch (IOException e) {
            return;
        }
        send(player, MessageType.ZONE_LIST, baos.toByteArray());
    }

    /** Writes one zone entry of {@link MessageType#ZONE_LIST}: id, name, box corners, urls (aliases excluded). */
    private static void writeZone(DataOutputStream out, AmbientZone z) throws IOException {
        out.writeLong(z.id().getMostSignificantBits());
        out.writeLong(z.id().getLeastSignificantBits());
        out.writeUTF(z.name());
        out.writeInt(z.x1());
        out.writeInt(z.y1());
        out.writeInt(z.z1());
        out.writeInt(z.x2());
        out.writeInt(z.y2());
        out.writeInt(z.z2());
        List<String> urls = z.urls();
        out.writeInt(urls.size());
        for (String u : urls) {
            out.writeUTF(u);
        }
    }

    /**
     * Handles {@link MessageType#ZONE_SAVE}: creates a zone (random id when none is given) or replaces the one
     * with the given id, then re-sends the zone list. Requires {@link #AMBIENT_PERMISSION}.
     * Urls beyond {@link #MAX_ZONE_URLS} are dropped and aliases are capped to the kept url count. A new zone
     * takes the sender's world; an existing zone keeps its world.
     */
    private static void handleZoneSave(Player player, byte[] body) {
        if (!player.hasPermission(AMBIENT_PERMISSION)) return;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            boolean hasId = in.readBoolean();
            UUID id = hasId ? new UUID(in.readLong(), in.readLong()) : UUID.randomUUID();
            String name = in.readUTF();
            int x1 = in.readInt();
            int y1 = in.readInt();
            int z1 = in.readInt();
            int x2 = in.readInt();
            int y2 = in.readInt();
            int z2 = in.readInt();
            int count = in.readInt();
            List<String> urls = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String url = in.readUTF();
                if (urls.size() < MAX_ZONE_URLS) urls.add(url);
            }
            List<String> aliases = new ArrayList<>();
            if (in.available() > 0) {
                int n = in.readInt();
                for (int i = 0; i < n; i++) {
                    String alias = in.readUTF();
                    if (aliases.size() < urls.size()) aliases.add(alias);
                }
            }
            AmbientZone existing = hasId ? ambientZones.get(id) : null;
            UUID worldId = existing != null ? existing.world() : player.getWorld().getUID();
            ambientZones.put(new AmbientZone(id, name, worldId, x1, y1, z1, x2, y2, z2, urls, aliases));
        } catch (IOException e) {
            plugin.getLogger().warning("Malformed ZONE_SAVE from " + player.getName());
            return;
        }
        resendZoneList(player);
    }

    /** Handles {@link MessageType#ZONE_DELETE}: removes the zone by id and re-sends the list. Requires ambient permission. */
    private static void handleZoneDelete(Player player, byte[] body) {
        if (!player.hasPermission(AMBIENT_PERMISSION) || body.length < 2 * Long.BYTES) {
            return;
        }
        ByteBuffer buf = ByteBuffer.wrap(body);
        ambientZones.remove(new UUID(buf.getLong(), buf.getLong()));
        resendZoneList(player);
    }

    /**
     * Handles {@link MessageType#ZONE_PRIORITY}: stores the new priority order (at most {@link #MAX_LISTED_ZONES}
     * ids) in the store and re-sends the list. Requires {@link #AMBIENT_PERMISSION}.
     */
    private static void handleZonePriority(Player player, byte[] body) {
        if (!player.hasPermission(AMBIENT_PERMISSION)) return;
        List<UUID> order = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            int n = Math.min(in.readInt(), MAX_LISTED_ZONES);
            for (int i = 0; i < n; i++) {
                order.add(new UUID(in.readLong(), in.readLong()));
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Malformed ZONE_PRIORITY from " + player.getName());
            return;
        }
        ambientZones.setOrder(order);
        resendZoneList(player);
    }

    /** Re-sends the zone list using the player's last requested radius and filter (defaults if none). */
    private static void resendZoneList(Player player) {
        UUID id = player.getUniqueId();
        sendZoneList(player, zoneListRadius.getOrDefault(id, NEARBY_RADIUS), zoneListFilter.getOrDefault(id, ""));
    }

    /** Registers the receiver for a message type, replacing any previous one. */
    public static void registerReceiver(byte type, Handler handler) {
        HANDLERS.put(type, handler);
    }

    /**
     * Sends a message to a player: the type byte followed by the body.
     * Silently skipped when the player's client has not registered the Berlioz channel.
     *
     * @throws IllegalStateException if {@link #init} was never called
     */
    public static void send(Player target, byte type, byte[] body) {
        if (plugin == null) {
            throw new IllegalStateException("BerliozNetwork.init(plugin) was never called");
        }
        if (!target.getListeningPluginChannels().contains(BerliozChannel.KEY)) return;
        byte[] data = new byte[1 + body.length];
        data[0] = type;
        System.arraycopy(body, 0, data, 1, body.length);
        target.sendPluginMessage(plugin, BerliozChannel.KEY, data);
    }

    /**
     * Incoming channel listener: splits the type byte from the body and runs the registered {@link Handler}
     * on the main server thread (scheduled with the Bukkit scheduler). Empty packets and unknown types are logged.
     */
    private static final class Listener implements PluginMessageListener {
        /**
         * Ignores other channels, rejects empty packets, then looks up the handler for the type byte and schedules
         * it with the body on the main server thread; logs a warning for empty packets and unknown types.
         */
        @Override
        public void onPluginMessageReceived(String channel, Player player,
                byte[] message) {
            if (!BerliozChannel.KEY.equals(channel)) return;
            if (message.length == 0) {
                plugin.getLogger().log(Level.WARNING,
                        "Empty Berlioz packet from " + player.getName());
                return;
            }
            byte type = message[0];
            byte[] body = new byte[message.length - 1];
            System.arraycopy(message, 1, body, 0, body.length);

            Handler handler = HANDLERS.get(type);
            if (handler == null) {
                plugin.getLogger().log(Level.WARNING,
                        "No handler for Berlioz message type " + type + " from " + player.getName());
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> handler.handle(player, body));
        }
    }
}
