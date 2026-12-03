package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonParseException;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.regex.Pattern;

/**
 * Keeps the list of accounts that broadcast the server. It starts and stops them and owns the
 * account commands. The accounts themselves run independently, see {@link SessionManager}.
 * <p>
 * The storage layout matches upstream MCXboxBroadcast, so a data folder works with either:
 * one account lives in the root of the data folder, the others each have a subfolder named
 * after their ID, and sub_sessions.json lists those IDs.
 */
public class AccountManager {
    // The account in the root of the data folder has no ID
    private static final String ROOT_ACCOUNT = "";

    // The ID becomes a folder name
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9_-]+");

    private final StorageManager storageManager;
    private final NotificationManager notificationManager;
    private final Logger logger;
    private final CoreConfig config;
    private final BroadcastSource source;

    // Sorted, so the root account comes first in listings
    private final Map<String, SessionManager> accounts = new ConcurrentSkipListMap<>();

    // Accounts added by command that have not signed in yet. They are only saved once they
    // have, so an abandoned sign-in leaves nothing behind
    private final Set<String> unsaved = ConcurrentHashMap.newKeySet();

    /**
     * @param storageManager The storage of the data folder
     * @param notificationManager The notification manager to use for sending messages
     * @param logger The logger to use for outputting messages
     * @param config The config to use
     * @param source The server to broadcast
     */
    public AccountManager(StorageManager storageManager, NotificationManager notificationManager, Logger logger, CoreConfig config, BroadcastSource source) {
        this.storageManager = storageManager;
        this.notificationManager = notificationManager;
        this.logger = logger;
        this.config = config;
        this.source = source;
    }

    /**
     * Start the account in the data folder root and every saved account. This returns at once,
     * each account signs in on its own thread.
     */
    public void start() {
        create(ROOT_ACCOUNT).start();

        for (String id : savedIds()) {
            create(id).start();
        }
    }

    /**
     * Stop every account
     */
    public void shutdown() {
        for (SessionManager account : accounts.values()) {
            account.stop();
        }
        accounts.clear();
        unsaved.clear();
    }

    /**
     * Add an account and start its sign-in. The sign-in runs in the background, and the
     * account is dropped again if it does not finish.
     *
     * @param id The ID to give the account
     */
    public void addAccount(String id) {
        if (!VALID_ID.matcher(id).matches()) {
            logger.error("An account ID can only contain letters, numbers, '-' and '_'");
            return;
        }

        if (accounts.containsKey(id)) {
            logger.error("An account with the ID " + id + " already exists");
            return;
        }

        unsaved.add(id);
        SessionManager account = create(id);

        logger.info("Starting the sign-in for account " + id);
        account.start().thenAccept(signedIn -> {
            // Removed while it was signing in
            if (!unsaved.remove(id)) {
                return;
            }

            if (signedIn) {
                saveIds();
            } else {
                accounts.remove(id, account);
                account.stop();
                deleteStorage(id, account);
                logger.warn("Account " + id + " did not finish signing in, so it was not added");
            }
        });
    }

    /**
     * Remove an account and delete its sign-in. This also cancels a sign-in that is still waiting.
     *
     * @param id The ID of the account to remove
     */
    public void removeAccount(String id) {
        SessionManager account = id.equals(ROOT_ACCOUNT) ? null : accounts.remove(id);
        if (account == null) {
            logger.error("There is no account with the ID " + id);
            return;
        }

        unsaved.remove(id);
        account.stop();
        deleteStorage(id, account);
        saveIds();

        logger.info("Removed account " + id);
    }

    /**
     * Log every account with its gamertag and friend count
     */
    public void listAccounts() {
        // This makes web requests, so keep it off the calling thread
        Thread.ofVirtual().name("MCXboxBroadcast Accounts").start(() -> {
            List<String> messages = new ArrayList<>();
            messages.add("Accounts: (" + accounts.size() + ")");

            for (Map.Entry<String, SessionManager> entry : accounts.entrySet()) {
                SessionManager account = entry.getValue();
                messages.add(" - ID: " + (entry.getKey().equals(ROOT_ACCOUNT) ? "none (data folder root)" : entry.getKey()));
                if (account.isSignedIn()) {
                    messages.add("   Gamertag: " + account.getGamertag());
                    messages.add("   Friends: " + account.socialSummary().targetFriendCount() + "/" + Constants.MAX_FRIENDS);
                } else {
                    messages.add("   Not signed in");
                }
            }

            for (String message : messages) {
                logger.info(message);
            }
        });
    }

    /**
     * Dump the session of every account into its storage folder
     */
    public void dumpSessions() {
        // This makes web requests, so keep it off the calling thread
        Thread.ofVirtual().name("MCXboxBroadcast Dump").start(() -> {
            for (SessionManager account : accounts.values()) {
                account.dumpSession();
            }
        });
    }

    private SessionManager create(String id) {
        boolean root = id.equals(ROOT_ACCOUNT);
        SessionManager account = new SessionManager(
            root ? "Account" : "Account " + id,
            root ? storageManager : storageManager.subSession(id),
            notificationManager, logger, config, source
        );
        accounts.put(id, account);
        return account;
    }

    private void deleteStorage(String id, SessionManager account) {
        try {
            account.storageManager().cleanup();
        } catch (IOException | RuntimeException e) {
            logger.failure("Failed to delete the files of account " + id, e);
        }
    }

    private Set<String> savedIds() {
        Set<String> ids = new TreeSet<>();
        try {
            String json = storageManager.subSessions();
            if (!json.isBlank()) {
                ids.addAll(List.of(Constants.GSON.fromJson(json, String[].class)));
            }
        } catch (JsonParseException | IOException e) {
            logger.failure("Failed to load the account list", e);
        }
        return ids;
    }

    private synchronized void saveIds() {
        Set<String> ids = new TreeSet<>(accounts.keySet());
        ids.remove(ROOT_ACCOUNT);
        ids.removeAll(unsaved);

        try {
            storageManager.subSessions(Constants.GSON.toJson(ids));
        } catch (JsonParseException | IOException e) {
            logger.failure("Failed to save the account list", e);
        }
    }
}
