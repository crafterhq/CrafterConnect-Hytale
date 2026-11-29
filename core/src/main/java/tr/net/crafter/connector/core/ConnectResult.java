package tr.net.crafter.connector.core;

/** Result of a successful connect. {@code storeName} may be null. */
public record ConnectResult(String serverId, String serverToken, String identityType, String storeName) {
    @Override
    public String toString() {
        // Never print the token
        return "ConnectResult[serverId=" + serverId + ", identityType=" + identityType + ", storeName=" + storeName + "]";
    }
}
