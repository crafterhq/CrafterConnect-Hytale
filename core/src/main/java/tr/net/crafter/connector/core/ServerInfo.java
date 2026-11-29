package tr.net.crafter.connector.core;

/** Server facts sent on connect and in hello / heartbeat. */
public record ServerInfo(String name, String host, int port, String gameVersion, int maxPlayers) {
}
