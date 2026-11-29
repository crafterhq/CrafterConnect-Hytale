package tr.net.crafter.connector.core;

/** The server token was revoked (401 server_token_invalid): stop polling until connect runs again. */
public final class TokenRevokedException extends CrafterApiException {
    public TokenRevokedException() {
        super("Server token is no longer valid");
    }
}
