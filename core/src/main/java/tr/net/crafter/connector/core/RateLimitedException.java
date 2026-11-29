package tr.net.crafter.connector.core;

/** The API asked us to slow down (429). */
public final class RateLimitedException extends CrafterApiException {
    public RateLimitedException() {
        super("Rate limited by the Crafter API");
    }
}
