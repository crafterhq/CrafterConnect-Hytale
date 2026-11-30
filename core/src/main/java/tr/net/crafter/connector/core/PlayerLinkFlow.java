package tr.net.crafter.connector.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The in-game account link command (#674), game-independent: {@code link} asks the backend for a code the player
 * types on the store website; {@code link <code>} claims a code the store website showed. Returns the lines to show
 * the player; never throws. Blocking HTTP: call it off the game thread. Codes and account ids are never logged.
 */
public final class PlayerLinkFlow {
    /** One request per player per this many milliseconds (the backend also throttles). */
    static final long COOLDOWN_MS = 5_000;
    private static final int MAX_CODE_INPUT = 32;

    private final DeliveryService delivery;
    private final LongSupplier clockMillis;
    private final Map<String, Long> lastRequest = new ConcurrentHashMap<>();

    public PlayerLinkFlow(DeliveryService delivery) {
        this(delivery, System::currentTimeMillis);
    }

    PlayerLinkFlow(DeliveryService delivery, LongSupplier clockMillis) {
        this.delivery = delivery;
        this.clockMillis = clockMillis;
    }

    /** {@code /crafter link}: a code for the store website. */
    public List<String> requestCode(String playerUuid, String username) {
        String refused = precheck(playerUuid, username);
        if (refused != null) return List.of(refused);
        try {
            PlayerLinkCode code = delivery.requestLinkCode(playerUuid, username);
            if (code.alreadyLinked()) {
                return List.of("[Crafter] Your account is already linked to a store account.");
            }
            if (!code.issued()) return List.of("[Crafter] Account linking is not available right now. Try again later.");
            return List.of(
                    "[Crafter] Your link code: " + code.code(),
                    "[Crafter] Enter it on the store website while signed in. It expires in "
                            + expiryText(code.expiresInSeconds()) + ".");
        } catch (PlayerLinkException refusedByStore) {
            return List.of(messageFor(refusedByStore.errorType()));
        } catch (TokenRevokedException revoked) {
            return List.of("[Crafter] This server is not linked to a store.");
        } catch (CrafterApiException unreachable) {
            return List.of("[Crafter] Could not reach the store. Try again later.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return List.of("[Crafter] Cancelled.");
        }
    }

    /** {@code /crafter link <code>}: claim a code shown on the store website. */
    public List<String> claimCode(String code, String playerUuid, String username) {
        String input = code == null ? "" : code.strip();
        if (input.isEmpty() || input.length() > MAX_CODE_INPUT) {
            return List.of(messageFor("hytale_link_code_invalid"));
        }
        String refused = precheck(playerUuid, username);
        if (refused != null) return List.of(refused);
        try {
            PlayerLinkResult result = delivery.claimLinkCode(input, playerUuid, username);
            if (!result.linked()) return List.of("[Crafter] Account linking is not available right now. Try again later.");
            String account = result.storeUsername();
            return List.of(account == null || account.isEmpty()
                    ? "[Crafter] Your account is now linked to your store account."
                    : "[Crafter] Your account is now linked to the store account " + account + ".");
        } catch (PlayerLinkException refusedByStore) {
            return List.of(messageFor(refusedByStore.errorType()));
        } catch (TokenRevokedException revoked) {
            return List.of("[Crafter] This server is not linked to a store.");
        } catch (CrafterApiException unreachable) {
            return List.of("[Crafter] Could not reach the store. Try again later.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return List.of("[Crafter] Cancelled.");
        }
    }

    private String precheck(String playerUuid, String username) {
        if (playerUuid == null || playerUuid.isBlank() || username == null || username.isBlank()) {
            return messageFor("hytale_player_invalid");
        }
        ConnectorSettings settings = delivery.settings();
        if (settings.serverToken() == null || settings.serverToken().isBlank()) {
            return "[Crafter] This server is not linked to a store yet.";
        }
        long now = clockMillis.getAsLong();
        Long last = lastRequest.get(playerUuid);
        if (last != null && now - last < COOLDOWN_MS) return "[Crafter] Please wait a few seconds and try again.";
        lastRequest.put(playerUuid, now);
        if (lastRequest.size() > 1000) lastRequest.entrySet().removeIf(entry -> now - entry.getValue() >= COOLDOWN_MS);
        return null;
    }

    /** Player-facing text for a backend error type. */
    static String messageFor(String errorType) {
        String type = errorType == null ? "" : errorType;
        if (type.endsWith("link_code_invalid")) {
            return "[Crafter] That code is not valid or has expired. Get a new code on the store website.";
        }
        if (type.endsWith("already_linked")) {
            return "[Crafter] This account is already linked to another store account.";
        }
        if (type.endsWith("rate_limited") || "http_429".equals(type)) {
            return "[Crafter] Too many attempts. Try again in a minute.";
        }
        if (type.endsWith("player_invalid")) {
            return "[Crafter] Your account could not be read. Rejoin the server and try again.";
        }
        if (type.endsWith("server_not_hytale")) {
            return "[Crafter] This server is not registered for account linking in the store.";
        }
        return "[Crafter] Account linking is not available right now. Try again later.";
    }

    /** "10 minutes", "1 minute", "45 seconds". */
    static String expiryText(int seconds) {
        if (seconds <= 0) return "a few minutes";
        if (seconds >= 60 && seconds % 60 == 0) {
            int minutes = seconds / 60;
            return minutes + (minutes == 1 ? " minute" : " minutes");
        }
        if (seconds > 90) return (seconds / 60) + " minutes";
        return seconds + (seconds == 1 ? " second" : " seconds");
    }
}
