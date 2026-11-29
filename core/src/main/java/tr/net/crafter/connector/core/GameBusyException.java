package tr.net.crafter.connector.core;

/**
 * The game could not run the work right now (for example the server is still booting). Not a delivery failure: the
 * command is not acked and is handed out again later.
 */
public final class GameBusyException extends Exception {
    public GameBusyException() {
        super("The game server is not available right now");
    }
}
