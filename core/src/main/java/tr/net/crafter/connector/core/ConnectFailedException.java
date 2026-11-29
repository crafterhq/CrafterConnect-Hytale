package tr.net.crafter.connector.core;

/** Connect was refused; {@link #errorType()} is the API error type (link_code_invalid, …). */
public final class ConnectFailedException extends Exception {
    private final String errorType;

    public ConnectFailedException(String errorType) {
        super("Connect failed: " + errorType);
        this.errorType = errorType;
    }

    public String errorType() {
        return errorType;
    }
}
