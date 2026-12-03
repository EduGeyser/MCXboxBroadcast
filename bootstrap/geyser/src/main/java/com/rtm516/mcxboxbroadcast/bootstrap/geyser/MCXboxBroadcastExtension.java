package com.rtm516.mcxboxbroadcast.bootstrap.geyser;

import com.rtm516.mcxboxbroadcast.core.AccountManager;
import com.rtm516.mcxboxbroadcast.core.BroadcastSource;
import com.rtm516.mcxboxbroadcast.core.BuildData;
import com.rtm516.mcxboxbroadcast.core.Constants;
import com.rtm516.mcxboxbroadcast.core.Endpoint;
import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.SessionInfo;
import com.rtm516.mcxboxbroadcast.core.configs.ConfigLoader;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.notifications.SlackNotificationManager;
import com.rtm516.mcxboxbroadcast.core.ping.PingUtil;
import com.rtm516.mcxboxbroadcast.core.storage.FileStorageManager;
import org.cloudburstmc.protocol.bedrock.BedrockPong;
import org.geysermc.event.subscribe.Subscribe;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.command.Command;
import org.geysermc.geyser.api.command.CommandSource;
import org.geysermc.geyser.api.event.connection.GeyserBedrockPingEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineCommandsEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserPostInitializeEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserShutdownEvent;
import org.geysermc.geyser.api.extension.Extension;
import org.geysermc.geyser.api.network.NethernetManager;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

public class MCXboxBroadcastExtension implements Extension, BroadcastSource {
    Logger logger;
    NotificationManager notificationManager;
    AccountManager accountManager;
    CoreConfig config;

    // The last known server values, guarded by the object itself. A failed ping keeps them
    private final SessionInfo sessionInfo = new SessionInfo();
    private boolean hasSessionInfo;

    @Subscribe
    public void onCommandDefine(GeyserDefineCommandsEvent event) {
        event.register(Command.builder(this)
            .source(CommandSource.class)
            .name("restart")
            .description("Restart the connection to Xbox Live.")
            .executor((source, command, args) -> {
                if (!canRun(source)) {
                    return;
                }

                accountManager.shutdown();
                startAccounts();
            })
            .build());

        event.register(Command.builder(this)
            .source(CommandSource.class)
            .name("dumpsession")
            .description("Dump the current session to json files.")
            .executor((source, command, args) -> {
                if (!canRun(source)) {
                    return;
                }

                logger.info("Dumping session responses to 'lastSessionResponse.json' and 'currentSessionResponse.json' in each account's folder");

                accountManager.dumpSessions();
            })
            .build());

        event.register(Command.builder(this)
            .source(CommandSource.class)
            .name("accounts")
            .description("Manage the accounts that broadcast the server.")
            .executor((source, command, args) -> {
                if (!canRun(source)) {
                    return;
                }

                if (args.length < 2) {
                    if (args.length == 1 && args[0].equalsIgnoreCase("list")) {
                        accountManager.listAccounts();
                        return;
                    }

                    source.sendMessage("Usage:");
                    source.sendMessage("accounts list");
                    source.sendMessage("accounts add/remove <account-id>");
                    return;
                }

                switch (args[0].toLowerCase()) {
                    case "add":
                        accountManager.addAccount(args[1]);
                        break;
                    case "remove":
                        accountManager.removeAccount(args[1]);
                        break;
                    default:
                        source.sendMessage("Unknown accounts command: " + args[0]);
                }
            })
            .build());

        event.register(Command.builder(this)
            .source(CommandSource.class)
            .name("version")
            .description("Get the version of the extension.")
            .executor((source, command, args) -> {
                source.sendMessage("MCXboxBroadcast Extension " + BuildData.VERSION);
            })
            .build());
    }

    private boolean canRun(CommandSource source) {
        if (!source.isConsole()) {
            source.sendMessage("This command can only be ran from the console.");
            return false;
        }

        if (accountManager == null) {
            source.sendMessage("The extension did not start, check the log for the reason.");
            return false;
        }

        return true;
    }

    @Subscribe
    public void onPostInitialize(GeyserPostInitializeEvent event) {
        logger = new ExtensionLoggerImpl(this.logger());

        logger.info("Starting MCXboxBroadcast Extension " + BuildData.VERSION + " for Bedrock " + Constants.BEDROCK_VERSION + " (" + Constants.BEDROCK_PROTOCOL_VERSION + ")");

        // Load the config file
        File configFile = dataFolder().resolve("config.yml").toFile();

        // Ensure the data folder exists
        if (!dataFolder().toFile().exists()) {
            if (!dataFolder().toFile().mkdirs()) {
                logger.error("Failed to create data folder, extension will not start!");
                this.disable();
                return;
            }
        }

        try {
            config = ConfigLoader.loadConfig(configFile);
        } catch (IOException e) {
            logger.failure("Failed to load config, extension will not start!", e);
            this.disable();
            return;
        }

        // Start Nethernet via Geyser's API
        NethernetManager nethernet = this.geyserApi().nethernetManager();
        if (nethernet == null) {
            logger.error("Nethernet transport is not available. Extension will not start.");
            this.disable();
            return;
        }
        if (!nethernet.start()) {
            logger.error("Failed to start Nethernet server. Extension will not start.");
            this.disable();
            return;
        }
        logger.info("Nethernet connection ID: " + nethernet.getConnectionId());

        // TODO Support multiple notification types
        notificationManager = new SlackNotificationManager(logger, config.notifications());

        startAccounts();
    }

    private void startAccounts() {
        accountManager = new AccountManager(new FileStorageManager(this.dataFolder().toString(), this.dataFolder().resolve("screenshot.jpg").toString()), notificationManager, logger, config, this);
        accountManager.start();
    }

    @Subscribe
    public void onShutdown(GeyserShutdownEvent event) {
        if (accountManager != null) {
            accountManager.shutdown();
        }
    }

    @Subscribe
    public void onBedrockPing(GeyserBedrockPingEvent event) {
        // Allows support for motd and player count passthrough
        synchronized (sessionInfo) {
            sessionInfo.setHostName(event.secondaryMotd());
            sessionInfo.setWorldName(event.primaryMotd());
            sessionInfo.setPlayers(event.playerCount());
            sessionInfo.setMaxPlayers(event.maxPlayerCount());
            hasSessionInfo = true;
        }
    }

    /**
     * Ping Geyser on each call, so the session follows the server even when no client pings it.
     * Geyser applies the MOTD and player count passthrough to the pong, so these are the
     * values clients see.
     */
    @Override
    public SessionInfo sessionInfo() {
        // Ping without holding the lock. Geyser raises the ping event for this ping too, and it
        // only answers once the event handler returned
        BedrockPong pong = pingGeyser();

        synchronized (sessionInfo) {
            if (pong != null) {
                sessionInfo.setHostName(pong.subMotd());
                sessionInfo.setWorldName(pong.motd());
                sessionInfo.setPlayers(pong.playerCount());
                sessionInfo.setMaxPlayers(pong.maximumPlayerCount());
                hasSessionInfo = true;
            } else if (!hasSessionInfo) {
                logger.warn("Geyser did not answer a ping, the session starts with the config values");
                sessionInfo.setHostName(this.geyserApi().bedrockListener().secondaryMotd());
                sessionInfo.setWorldName(this.geyserApi().bedrockListener().primaryMotd());
                sessionInfo.setPlayers(this.geyserApi().onlineConnections().size());
                sessionInfo.setMaxPlayers(GeyserImpl.getInstance().config().motd().maxPlayers()); // TODO Find API equivalent
                hasSessionInfo = true;
            }

            return sessionInfo.copy();
        }
    }

    @Override
    public Endpoint endpoint() {
        NethernetManager nethernet = this.geyserApi().nethernetManager();
        if (nethernet == null) {
            return null;
        }

        // Geyser has no pmsgId until its signaling connection has authenticated
        String pmsgId = nethernet.getPmsgId();
        if (pmsgId == null) {
            return null;
        }

        return new Endpoint(new BigInteger(nethernet.getConnectionId()), pmsgId);
    }

    /**
     * Ping the local Geyser listener.
     *
     * @return The pong, or null when Geyser does not answer in time
     */
    private BedrockPong pingGeyser() {
        String address = this.geyserApi().bedrockListener().address();
        if (address == null || address.isBlank() || address.equals("0.0.0.0")) {
            address = "127.0.0.1";
        } else if (address.equals("::")) {
            address = "::1";
        }

        try {
            return PingUtil.ping(new InetSocketAddress(address, this.geyserApi().bedrockListener().port()), 1500, TimeUnit.MILLISECONDS).get();
        } catch (Exception e) {
            logger.debug("Failed to ping Geyser: " + e.getMessage());
            return null;
        }
    }
}
