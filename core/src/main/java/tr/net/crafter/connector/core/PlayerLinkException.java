package tr.net.crafter.connector.core;

/**
 * Account linking was refused (#674); {@link #errorType()} is the API error type ({@code hytale_player_invalid},
 * {@code hytale_link_code_invalid}, {@code hytale_already_linked}, {@code hytale_link_rate_limited},
 * {@code hytale_server_not_hytale}, …) or {@code http_<status>}.
 */
public final class PlayerLinkException extends Exception {
    private final String errorType;

    public PlayerLinkException(String errorType) {
        super("Account link failed: " + errorType);
        this.errorType = errorType;
    }

    public String errorType() {
        return errorType;
    }
}
