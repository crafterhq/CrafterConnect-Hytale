package tr.net.crafter.connector.core;

/** Standard nack reasons (protocol section 4.5). */
public final class NackReasons {
    public static final String PLAYER_IDENTITY_INVALID = "player_identity_invalid";
    public static final String UNSAFE_VARIABLE = "unsafe_variable";
    public static final String COMMAND_FAILED = "command_failed";
    public static final String CONNECTOR_UNSUPPORTED = "connector_unsupported";
    public static final String UNKNOWN_VARIABLE = "unknown_variable";

    private NackReasons() {
    }
}
