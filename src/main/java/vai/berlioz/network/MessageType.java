package vai.berlioz.network;

/**
 * Identifiers and body layouts of the messages exchanged on the {@link BerliozChannel}.
 * <p>
 * Wire format: one type byte, then a body written with {@link java.io.DataOutputStream}.
 * New fields must only ever be appended at the end of a body, never inserted or reordered.
 * Readers ignore trailing bytes they do not know, so an old client or server keeps working.
 * A trailing field missing from a body (sent by an older peer) takes its default value.
 * Fields marked "?" in the layouts below are such optional trailing fields; "=x" gives the default.
 * <p>
 * Directions: C->S is client to server, S->C is server to client.
 * Layout notation: UTF/str is a {@code writeUTF} string, 16B id is a UUID as two longs (most significant
 * bits first), "raw utf8" is the remaining bytes of the body decoded as UTF-8 (no length prefix).
 */
public final class MessageType {
    /** C->S [raw utf8 version]. Handshake sent by the client mod right after joining. */
    public static final byte HELLO = 0x01;
    /** S->C [raw utf8 version]. Answer to {@link #HELLO} carrying the server plugin version. */
    public static final byte WELCOME = 0x02;
    // 0x03-0x05: removed message types, ids not reused
    /**
     * S->C [byte playlist][byte ambient][byte features?=0].
     * Permission flags of the receiving player; features holds bits of {@code FEATURE_*},
     * absent on old servers.
     */
    public static final byte PERMISSION = 0x06;
    /** C->S [int radius][raw utf8 url]. Asks the server to have nearby players pre-download a track. */
    public static final byte CACHE_REQUEST = 0x07;
    /** S->C [raw utf8 url]. Orders the client to pre-download (cache) a track. */
    public static final byte CACHE_ORDER = 0x08;
    /**
     * C->S [int radius][UTF url][float fade?=-1][float duration?=-1][UTF title?=""].
     * Starts a DJ broadcast around the sender.
     * A duration of 0 or less means unknown; title is the track's alias, "" = use the track's own title.
     */
    public static final byte BROADCAST_START = 0x09;
    /**
     * S->C [float offset][bool paused][byte kind][UTF url][float fade?=-1][UTF title?=""].
     * Orders the client to play a track; kind: 0=DJ 1=ambient 2=server.
     */
    public static final byte PLAY_ORDER = 0x0A;
    /** C->S empty. Pauses the sender's broadcast. */
    public static final byte BROADCAST_PAUSE = 0x0B;
    /** C->S empty. Resumes the sender's paused broadcast. */
    public static final byte BROADCAST_RESUME = 0x0C;
    /** C->S [float fade?=-1]. Stops the sender's broadcast. */
    public static final byte BROADCAST_STOP = 0x0D;
    /** C->S [float offsetSeconds][float fade?=-1]. Seeks the sender's broadcast to an absolute offset. */
    public static final byte BROADCAST_SEEK = 0x0E;
    /** S->C [float fade?=-1]. Orders the client to stop the current broadcast playback. */
    public static final byte STOP_ORDER = 0x0F;
    /** S->C empty. Orders the client to pause the current broadcast playback. */
    public static final byte PAUSE_ORDER = 0x10;
    /** S->C empty. Orders the client to resume the current broadcast playback. */
    public static final byte RESUME_ORDER = 0x11;
    /** C->S [int radius][UTF nameFilter?=""]. Requests the ambient zones near the player. */
    public static final byte ZONE_LIST_REQUEST = 0x12;
    /**
     * S->C [int count]{16B id, str name, 6 ints box, int n, str[] urls}, then optionally one alias block
     * per zone in the same order: {int n, str[] aliases} ("" = no alias), aligned with that zone's urls,
     * then optionally [int n]{16B id, str name}: the zones containing the player, highest priority first.
     */
    public static final byte ZONE_LIST = 0x13;
    /**
     * C->S [byte hasId][16B id(?)][str name][6 ints box][int n][str[] urls], then optionally
     * [int n][str[] aliases] aligned with urls ("" = no alias).
     * The id is present only when hasId is non-zero (edit of an existing zone); otherwise a new zone is created.
     */
    public static final byte ZONE_SAVE = 0x14;
    /** C->S [16B id]. Deletes an ambient zone. */
    public static final byte ZONE_DELETE = 0x15;
    // 0x16: removed message type, id not reused
    /**
     * C->S [float duration?=-1].
     * A track ended on this client (the DJ too); duration of that track if known.
     */
    public static final byte ASK_NEXT = 0x17;
    /** S->C [UTF url]. Sent to the DJ: the broadcast of url reached its end, advance the playlist. */
    public static final byte SOURCE_ENDED = 0x18;
    /** C->S [int n]{16B id}. Zones ordered from highest to lowest priority. */
    public static final byte ZONE_PRIORITY = 0x19;
    /** C->S [UTF url][float position]. The DJ's client really started playing its broadcast url at position. */
    public static final byte PLAYBACK_STARTED = 0x1A;
    /**
     * C->S [UTF url]. A listener's track is decoded and held: asks for the current timeline position.
     * Sent only if the server announced {@link #FEATURE_SYNC}.
     */
    public static final byte SYNC_REQUEST = 0x1B;
    /**
     * S->C [UTF url][float position][bool paused][int heldMs]. Answer to {@link #SYNC_REQUEST}: timeline position
     * in seconds at sending time, negative = play without correction. heldMs = time the server kept the request
     * waiting for the DJ's real start, to subtract from the measured round trip.
     */
    public static final byte SYNC_POSITION = 0x1C;

    /** {@link #PERMISSION} feature bit: the server understands {@link #PLAYBACK_STARTED}. */
    public static final int FEATURE_PLAYBACK_STARTED = 1;
    /** {@link #PERMISSION} feature bit: the server answers {@link #SYNC_REQUEST}. */
    public static final int FEATURE_SYNC = 2;

    private MessageType() {}
}
