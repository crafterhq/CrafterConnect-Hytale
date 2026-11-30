package tr.net.crafter.connector.core;

/**
 * A protocol 3 request got no result (section 9.9): {@code code} is the error code from the response
 * ({@code unknown_method}, {@code capability_missing}, {@code invalid_params}, {@code busy}, {@code failed}, …) or
 * {@code timeout} / {@code not_connected} decided locally.
 */
public final class RequestFailedException extends Exception {
    public static final String TIMEOUT = "timeout";
    public static final String NOT_CONNECTED = "not_connected";
    public static final String BUSY = "busy";

    private final String code;

    public RequestFailedException(String code, String message) {
        super(message == null || message.isEmpty() ? code : code + ": " + message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
