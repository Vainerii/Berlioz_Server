package vai.berlioz.network;

/**
 * Identifiers for messages exchanged on the Berlioz channel.
 * Wire format: one type byte, then a body written with DataOutputStream
 * Must only ever append new fields at the end of a body, never insert or reorder
 * Readers ignore trailing bytes they dont know, so an old client or server keeps working
 * Trailing field missing from a body (sent by an older peer) takes its default value
 * Fields marked "(?)" below are optional
 */
public final class MessageType {
    public static final byte HELLO = 0x01; // C->S [raw utf8 version]
    public static final byte WELCOME = 0x02; // S->C [raw utf8 version]
    // Removed
    // S->C [byte playlist][byte ambient][byte features?=0]; features: bits of FEATURE_*, absent on old servers
    public static final byte PERMISSION = 0x06;
    public static final byte CACHE_REQUEST = 0x07; // C->S [int radius][raw utf8 url]
    public static final byte CACHE_ORDER = 0x08; // S->C [raw utf8 url]
    // C->S [int radius][UTF url][float fade?=-1][float duration?=-1][UTF title?=""]
    // duration <= 0 means unknown; title is the track's alias, "" = use the track's own title
    public static final byte BROADCAST_START = 0x09;
    // S->C [float offset][bool paused][byte kind][UTF url][float fade?=-1][UTF title?=""]; kind: 0=DJ 1=ambient 2=server
    public static final byte PLAY_ORDER = 0x0A;
    public static final byte BROADCAST_PAUSE = 0x0B; // C->S empty
    public static final byte BROADCAST_RESUME = 0x0C; // C->S empty
    public static final byte BROADCAST_STOP = 0x0D; // C->S [float fade?=-1]
    public static final byte BROADCAST_SEEK = 0x0E; // C->S [float offsetSeconds][float fade?=-1]
    public static final byte STOP_ORDER = 0x0F; // S->C [float fade?=-1]
    public static final byte PAUSE_ORDER = 0x10; // S->C empty
    public static final byte RESUME_ORDER = 0x11; // S->C empty
    public static final byte ZONE_LIST_REQUEST = 0x12; // C->S [int radius][UTF nameFilter?=""]
    // S->C [int count]{16B id, str name, 6 ints box, int n, str[] urls} then, optional, one alias block per
    // zone in the same order: {int n, str[] aliases} ("" = no alias), aligned with that zone's urls,
    // then, optional, [int n]{16B id, str name} the zones containing the player, highest priority first
    public static final byte ZONE_LIST = 0x13;
    // C->S [byte hasId][16B id(?)][str name][6 ints box][int n][str[] urls] then, optional,
    // [int n][str[] aliases] aligned with urls ("" = no alias)
    public static final byte ZONE_SAVE = 0x14;
    public static final byte ZONE_DELETE = 0x15; // C->S [16B id]
    // Removed
    // C->S [float duration?=-1] a track ended on this client (the DJ too); duration of that track if known
    public static final byte ASK_NEXT = 0x17;
    // S->C [UTF url] to the DJ: the broadcast of url reached its end, advance the playlist
    public static final byte SOURCE_ENDED = 0x18;
    // C->S [int n]{16B id} zones ordered from highest to lowest priority
    public static final byte ZONE_PRIORITY = 0x19;
    // C->S [UTF url][float position] the DJ's client really started playing its broadcast url at position
    public static final byte PLAYBACK_STARTED = 0x1A;

    // PERMISSION feature bit: the server understands PLAYBACK_STARTED
    public static final int FEATURE_PLAYBACK_STARTED = 1;

    private MessageType() {}
}
