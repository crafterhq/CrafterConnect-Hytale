package tr.net.crafter.connector.hytale;

import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.CommandSender;
import com.hypixel.hytale.server.core.command.system.arguments.system.OptionalArg;
import com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractCommandCollection;
import com.hypixel.hytale.server.core.command.system.basecommands.CommandBase;
import tr.net.crafter.connector.core.ConnectFailedException;
import tr.net.crafter.connector.core.ConnectorSettings;
import tr.net.crafter.connector.core.DeliveryService;
import tr.net.crafter.connector.core.PlayerLinkFlow;
import java.util.List;
import java.util.UUID;

/**
 * {@code /crafter connect <CODE>}, {@code /crafter status}, {@code /crafter reload}: console only (the server link code
 * and the token belong to the server admin). {@code /crafter link [code]}: for players, links their account to their
 * store account (#674); open to every player, so this collection and {@code link} need no permission.
 */
final class CrafterCommand extends AbstractCommandCollection {
    CrafterCommand(CrafterConnectorPlugin plugin) {
        super("crafter", "Crafter store connector");
        requireNoPermission();
        addSubCommand(new Connect(plugin));
        addSubCommand(new Status(plugin));
        addSubCommand(new Reload(plugin));
        addSubCommand(new Link(plugin));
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
                    + (delivery != null && delivery.isRunning()) + ", transport: "
                    + (delivery == null ? "stopped" : delivery.transportMode()) + ", api: " + settings.normalizedApiUrl()));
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

    /**
     * {@code /crafter link}: shows a code to enter on the store website. {@code /crafter link <code>}: claims a code the
     * store website showed. The HTTP call runs on a worker thread; the answer goes back to the player.
     */
    private static final class Link extends CommandBase {
        private final CrafterConnectorPlugin plugin;
        private final OptionalArg<String> code;

        Link(CrafterConnectorPlugin plugin) {
            super("link", "Link your account to your store account");
            this.plugin = plugin;
            this.code = withOptionalArg("code", "Code shown on the store website (optional)", ArgTypes.STRING);
            requireNoPermission();
        }

        @Override
        protected void executeSync(CommandContext context) {
            if (!context.isPlayer()) {
                context.sendMessage(Message.raw("[Crafter] Players run this command in game."));
                return;
            }
            PlayerLinkFlow flow = plugin.linkFlow();
            if (flow == null) {
                context.sendMessage(Message.raw("[Crafter] The connector is not started yet."));
                return;
            }
            CommandSender sender = context.sender();
            UUID uuid = sender.getUuid();
            String playerUuid = uuid == null ? null : uuid.toString();
            String username = sender.getUsername();
            String typed = context.provided(code) ? context.get(code) : null;
            Thread worker = new Thread(() -> {
                List<String> lines = typed == null || typed.isBlank()
                        ? flow.requestCode(playerUuid, username)
                        : flow.claimCode(typed, playerUuid, username);
                for (String line : lines) {
                    try {
                        sender.sendMessage(Message.raw(line));
                    } catch (RuntimeException playerLeft) {
                        return;
                    }
                }
            }, "Crafter-Link");
            worker.setDaemon(true);
            worker.start();
        }
    }
}
