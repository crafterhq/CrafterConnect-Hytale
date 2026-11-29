package tr.net.crafter.connector.core;

/**
 * The Crafter API could not be reached or answered with an error (network failure, timeout, 5xx, 4xx). Retried with
 * backoff. Messages never contain the token or request headers.
 */
public class CrafterApiException extends Exception {
    public CrafterApiException(String message) {
        super(message);
    }

    public CrafterApiException(String message, Throwable cause) {
        super(message, cause);
    }
}
