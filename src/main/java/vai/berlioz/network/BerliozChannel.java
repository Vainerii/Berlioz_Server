package vai.berlioz.network;

/** Plugin-message channel used by Berlioz; all {@link MessageType} messages travel on {@link #KEY}. */
public final class BerliozChannel {
    public static final String NAMESPACE = "berlioz";
    public static final String NAME = "main";
    /** Full channel id, {@code "berlioz:main"}. */
    public static final String KEY = NAMESPACE + ":" + NAME;

    private BerliozChannel() {}
}
