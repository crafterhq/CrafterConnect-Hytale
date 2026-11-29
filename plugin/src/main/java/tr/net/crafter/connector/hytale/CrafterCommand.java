package tr.net.crafter.connector.hytale;

import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractCommandCollection;
import com.hypixel.hytale.server.core.command.system.basecommands.CommandBase;
import tr.net.crafter.connector.core.ConnectFailedException;
import tr.net.crafter.connector.core.ConnectorSettings;
import tr.net.crafter.connector.core.DeliveryService;

/**
 * {@code /crafter connect <CODE>}, {@code /crafter status}, {@code /crafter reload}. Console only: the link code and
 * the token belong to the server admin, not to players.
 */
final class CrafterCommand extends AbstractCommandCollection {
    CrafterCommand(CrafterConnectorPlugin plugin) {
        super("crafter", "Crafter store connector");
        addSubCommand(new Connect(plugin));
        addSubCommand(new Status(plugin));
        addSubCommand(new Reload(plugin));
    }

    private static boolean consoleOnly(CommandContext context) {
        if (!context.isPlayer()) return true;
        context.sendMessage(Message.raw("[Crafter] Run this command on the server console."));
        return false;
    }

    private static final class Connect extends CommandBase {
        private final CrafterConnectorPlugin plugin;
        private final RequiredArg<String> code;

        Connect(CrafterConnectorPlugin plugin) {
            super("connect", "Link this server to a Crafter store with a link code from the Crafter panel");
            this.plugin = plugin;
            this.code = withRequiredArg("code", "Link code (XXXX-XXXX)", ArgTypes.STRING);
        }

        @Override
        protected void executeSync(CommandContext context) {
            if (!consoleOnly(context)) return;
            DeliveryService delivery = plugin.delivery();
            if (delivery == null) {
                context.sendMessage(Message.raw("[Crafter] The connector is not started yet."));
                return;
            }
            String linkCode = context.get(code);
            context.sendMessage(Message.raw("[Crafter] Linking…"));
            Thread worker = new Thread(() -> {
                try {
                    var result = delivery.connect(linkCode);
                    plugin.logInfo("[Crafter] Server linked (server id " + result.serverId() + ").");
                } catch (ConnectFailedException error) {
                    plugin.logError("[Crafter] Link failed: " + error.errorType()
                            + ". Create a new code in the Crafter panel and try again.");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                } catch (Exception error) {
                    plugin.logError("[Crafter] Link failed: " + error.getClass().getSimpleName() + ": " + error.getMessage());
                }
            }, "Crafter-Connect");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private static final class Status extends CommandBase {
        private final CrafterConnectorPlugin plugin;

        Status(CrafterConnectorPlugin plugin) {
            super("status", "Show the Crafter connector status");
            this.plugin = plugin;
        }

        @Override
        protected void executeSync(CommandContext context) {
            if (!consoleOnly(context)) return;
            ConnectorSettings settings = plugin.currentSettings();
            DeliveryService delivery = plugin.delivery();
            boolean linked = settings.serverToken() != null && !settings.serverToken().isBlank();
            context.sendMessage(Message.raw("[Crafter] v" + CrafterConnectorPlugin.VERSION + ", linked: " + linked
                    + " (token " + DeliveryService.tokenPrefix(settings.serverToken()) + "), running: "
                    + (delivery != null && delivery.isRunning()) + ", api: " + settings.normalizedApiUrl()));
        }
    }

    private static final class Reload extends CommandBase {
        private final CrafterConnectorPlugin plugin;

        Reload(CrafterConnectorPlugin plugin) {
            super("reload", "Reload config.json and restart delivery");
            this.plugin = plugin;
        }

        @Override
        protected void executeSync(CommandContext context) {
            if (!consoleOnly(context)) return;
            plugin.reload();
            context.sendMessage(Message.raw("[Crafter] Config reloaded."));
        }
    }
}
