package tr.net.crafter.connector.core;

/**
 * Answer to claiming a website link code in game (#674).
 *
 * @param status        {@code linked}
 * @param storeUsername the store account the player was linked to, or null
 */
public record PlayerLinkResult(String status, String storeUsername) {
    public boolean linked() {
        return "linked".equals(status);
    }
}
