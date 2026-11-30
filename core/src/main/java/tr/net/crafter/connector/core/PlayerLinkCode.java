package tr.net.crafter.connector.core;

/**
 * Answer to an in-game link code request (#674).
 *
 * @param status           {@code code_issued} or {@code already_linked}
 * @param code             6-character code the player enters on the store website; null when already linked
 * @param expiresAt        ISO-8601 expiry, or null
 * @param expiresInSeconds lifetime in seconds (0 when unknown)
 */
public record PlayerLinkCode(String status, String code, String expiresAt, int expiresInSeconds) {
    public static final String ISSUED = "code_issued";
    public static final String ALREADY_LINKED = "already_linked";

    public boolean alreadyLinked() {
        return ALREADY_LINKED.equals(status);
    }

    public boolean issued() {
        return ISSUED.equals(status) && code != null && !code.isEmpty();
    }

    @Override
    public String toString() {
        // The code is a short-lived secret: never in logs
        return "PlayerLinkCode[status=" + status + ", expiresInSeconds=" + expiresInSeconds + "]";
    }
}
