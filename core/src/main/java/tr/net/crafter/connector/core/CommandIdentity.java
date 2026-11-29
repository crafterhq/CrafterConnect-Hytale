package tr.net.crafter.connector.core;

/** The command's {@code identity}: {@code type} (steam64, hytale, game_account, …) and {@code value}. */
public record CommandIdentity(String type, String value) {
}
