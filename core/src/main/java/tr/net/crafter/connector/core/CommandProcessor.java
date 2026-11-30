package tr.net.crafter.connector.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs one delivery command at most once (protocol sections 4.5, 5 and 9.5): dedupe by {@code commandId} against the
 * persisted journal and the set of commands running right now, connector-side variables, online rules, ack / nack into
 * the shared outbox. Both transports use one processor, so a command handed out by HTTP and pushed on the socket in
 * the same moment still runs once.
 */
final class CommandProcessor {
    /** Commands kept in memory while their player is offline (or the game was busy), at most. */
    static final int MAX_HELD = 1000;

    enum Result {
        /** Ran and acked. */
        EXECUTED,
        /** Ran before (journal): acked again, not run. */
        DUPLICATE,
        /** Being run right now by another thread: nothing to do, that run acks it. */
        IN_FLIGHT,
        /** Final failure: nacked. */
        NACKED,
        /** Waits for the player (or the game): not acked, retried later or redelivered. */
        HELD,
        /** No command id. */
        IGNORED
    }

    private final GameAdapter game;
    private final ExecutedJournal journal;
    private final AckOutbox outbox;
    private final Object lock = new Object();
    private final Set<String> inFlight = new HashSet<>();
    private final Map<String, PendingCommand> held = new LinkedHashMap<>();

    CommandProcessor(GameAdapter game, ExecutedJournal journal, AckOutbox outbox) {
        this.game = game;
        this.journal = journal;
        this.outbox = outbox;
    }

    /** Player matching the command: SteamID64 first, then the in-game name (case-insensitive). */
    static OnlinePlayer findOnline(String id, List<OnlinePlayer> online) {
        if (id == null || id.isEmpty()) return null;
        for (OnlinePlayer player : online) {
            if (id.equals(player.steamId64())) return player;
        }
        for (OnlinePlayer player : online) {
            if (player.name().equalsIgnoreCase(id)) return player;
        }
        return null;
    }

    /** Identity type of a buyer with a linked Hytale account (#674): {@code identity.value} is the profile UUID. */
    static final String HYTALE_UUID = "hytale_uuid";

    /**
     * The online player a command is for. A {@code hytale_uuid} identity matches by UUID (the username is only used
     * for players whose UUID the game does not report); otherwise SteamID64, then the in-game name.
     */
    static OnlinePlayer findOnline(PendingCommand command, List<OnlinePlayer> online) {
        CommandIdentity identity = command.identity();
        if (identity != null && HYTALE_UUID.equals(identity.type())) {
            return findByUuid(identity.value(), command.player(), online);
        }
        return findOnline(command.playerId(), online);
    }

    /** By UUID; a player without a UUID may match {@code fallbackName}. */
    static OnlinePlayer findByUuid(String rawUuid, String fallbackName, List<OnlinePlayer> online) {
        String uuid = OnlinePlayer.normalizeUuid(rawUuid);
        if (uuid != null) {
            for (OnlinePlayer player : online) {
                if (uuid.equals(OnlinePlayer.normalizeUuid(player.uuid()))) return player;
            }
        }
        if (fallbackName == null || fallbackName.isEmpty()) return null;
        for (OnlinePlayer player : online) {
            if (player.uuid() == null && player.name().equalsIgnoreCase(fallbackName)) return player;
        }
        return null;
    }

    /**
     * Processes one command. {@link GameBusyException} / {@link InterruptedException} mean it was not started: it is
     * kept for a retry and the exception is passed on (the HTTP cycle stops there; the socket retries it later).
     */
    Result process(PendingCommand command, List<OnlinePlayer> online, ConnectorSettings settings)
            throws GameBusyException, InterruptedException {
        String commandId = command.commandId();
        if (commandId.isEmpty()) return Result.IGNORED;
        synchronized (lock) {
            if (journal.contains(commandId)) {
                // Ran before but the ack was lost: ack again, never run twice
                held.remove(commandId);
                outbox.ack(commandId);
                return Result.DUPLICATE;
            }
            if (!inFlight.add(commandId)) return Result.IN_FLIGHT;
            held.remove(commandId);
        }
        try {
            return run(command, online, settings);
        } finally {
            synchronized (lock) {
                inFlight.remove(commandId);
            }
        }
    }

    private Result run(PendingCommand command, List<OnlinePlayer> online, ConnectorSettings settings)
            throws GameBusyException, InterruptedException {
        String commandId = command.commandId();
        if (command.connector() != null) {
            outbox.nack(commandId, NackReasons.CONNECTOR_UNSUPPORTED);
            return Result.NACKED;
        }
        if (command.identity() != null && "steam64".equals(command.identity().type())
                && !CommandTemplate.isValidSteamId64(command.identity().value())) {
            outbox.nack(commandId, NackReasons.PLAYER_IDENTITY_INVALID);
            return Result.NACKED;
        }

        OnlinePlayer player = findOnline(command, online);
        String playerId = command.playerId();
        boolean hasPlayer = playerId != null && !playerId.isEmpty();
        boolean linkedUuid = command.identity() != null && HYTALE_UUID.equals(command.identity().type());
        boolean needsOnline = hasPlayer && (Boolean.TRUE.equals(command.requireOnline()) || settings.onlineOnly()
                || CommandTemplate.uses(command.command(), CommandTemplate.ONLINE_VARIABLES)
                // {player_uuid} of an unlinked buyer comes from the online player (section 5)
                || (!linkedUuid && CommandTemplate.uses(command.command(), CommandTemplate.UUID_VARIABLES)));
        if (needsOnline && player == null) {
            // Not an error: no ack. It runs when the player joins (or the backend hands it out again).
            if (hold(command) && settings.debug()) {
                game.logInfo("[Crafter] " + commandId + " waits for the player to come online.");
            }
            return Result.HELD;
        }

        CommandTemplate.Rendered rendered = CommandTemplate.render(command.command(), CommandTemplate.values(command, player));
        if (!rendered.ok()) {
            String reason = rendered.failure() != null ? rendered.failure() : NackReasons.UNSAFE_VARIABLE;
            outbox.nack(commandId, reason);
            game.logWarning("[Crafter] " + commandId + " rejected (" + reason + ").");
            return Result.NACKED;
        }

        try {
            game.execute(rendered.command());
        } catch (GameBusyException | InterruptedException notStarted) {
            hold(command);
            throw notStarted;
        } catch (Exception error) {
            outbox.nack(commandId, NackReasons.COMMAND_FAILED);
            game.logWarning("[Crafter] " + commandId + " failed: " + error.getClass().getSimpleName() + ".");
            return Result.NACKED;
        }
        journal.add(commandId);
        outbox.ack(commandId);
        game.logInfo("[Crafter] Delivered " + commandId + ".");
        return Result.EXECUTED;
    }

    /** Keeps the command for {@link #held()}; true when it was not held yet. */
    private boolean hold(PendingCommand command) {
        synchronized (lock) {
            if (journal.contains(command.commandId())) return false;
            boolean added = held.put(command.commandId(), command) == null;
            while (held.size() > MAX_HELD) {
                String oldest = held.keySet().iterator().next();
                held.remove(oldest); // the backend redelivers it after its ack timeout
            }
            return added;
        }
    }

    /** Keeps a command that could not be looked at (game busy) for a later retry. */
    void keep(PendingCommand command) {
        if (!command.commandId().isEmpty()) hold(command);
    }

    /** Commands waiting for their player or for the game, oldest first. */
    List<PendingCommand> held() {
        synchronized (lock) {
            return new ArrayList<>(held.values());
        }
    }

    boolean isInFlight(String commandId) {
        synchronized (lock) {
            return inFlight.contains(commandId);
        }
    }
}
