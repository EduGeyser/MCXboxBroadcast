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
import java.util.function.Predicate;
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
    private final Map<String, SessionManager> unsaved = new ConcurrentHashMap<>();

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
    public synchronized void start() {
        create(ROOT_ACCOUNT).start();

        Set<String> ids;
        try {
            ids = savedIds();
        } catch (IOException e) {
            logger.failure("Failed to load the account list, so only the account in the data folder root starts", e);
            return;
        }

        for (String id : ids) {
            // An empty ID would be the account in the root a second time
            if (id.equals(ROOT_ACCOUNT)) {
                continue;
            }

            // One account with unusable files must not keep the others from starting
            try {
                create(id).start();
            } catch (RuntimeException e) {
                logger.error("Failed to start account " + id, e);
            }
        }
    }

    /**
     * Stop every account
     */
    public synchronized void shutdown() {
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
    public synchronized void addAccount(String id) {
        if (!VALID_ID.matcher(id).matches()) {
            logger.error("An account ID can only contain letters, numbers, '-' and '_'");
            return;
        }

        try {
            if (accounts.containsKey(id) || savedIds().contains(id)) {
                logger.error("An account with the ID " + id + " already exists");
                return;
            }
        } catch (IOException e) {
            logger.failure("Failed to load the account list, so no account can be added", e);
            return;
        }

        // Files that were there before, such as a restored sign-in, are not this attempt's to delete
        boolean hadFiles = storageManager.hasSubSession(id);

        SessionManager account;
        try {
            account = create(id);
        } catch (RuntimeException e) {
            logger.error("Failed to add account " + id, e);
            return;
        }
        unsaved.put(id, account);

        logger.info("Starting the sign-in for account " + id);
        account.start().thenAccept(signedIn -> finishAdd(id, account, signedIn, hadFiles));
    }

    /**
     * Save a new account once it is signed in, or drop it if the sign-in did not finish.
     * Synchronized like the commands, so it can't interleave with a remove or another add.
     */
    private synchronized void finishAdd(String id, SessionManager account, boolean signedIn, boolean hadFiles) {
        // Removed while it was signing in. The check is for this attempt, a later one may use
        // the same ID
        if (!unsaved.remove(id, account)) {
            return;
        }

        if (signedIn) {
            try {
                updateSavedIds(ids -> ids.add(id));
            } catch (IOException e) {
                logger.failure("Failed to save account " + id + " to the account list. It runs now, but will be missing after a restart", e);
            }
        } else {
            accounts.remove(id, account);
            account.stop();
            if (!hadFiles) {
                deleteStorage(id, account.storageManager());
            }
            logger.warn("Account " + id + " did not finish signing in, so it was not added");
        }
    }

    /**
     * Remove an account and delete its sign-in. This also cancels a sign-in that is still waiting.
     *
     * @param id The ID of the account to remove
     */
    public synchronized void removeAccount(String id) {
        if (id.equals(ROOT_ACCOUNT)) {
            logger.error("There is no account with the ID " + id);
            return;
        }

        // Take it off the saved list first. If that fails nothing else is touched, so the list
        // and the files stay in step. An account that failed to start is saved but not running
        boolean wasSaved;
        try {
            wasSaved = updateSavedIds(ids -> ids.remove(id));
        } catch (IOException e) {
            logger.failure("Failed to update the account list, so the account was not removed", e);
            return;
        }

        SessionManager account = accounts.remove(id);
        unsaved.remove(id);

        if (account == null && !wasSaved) {
            logger.error("There is no account with the ID " + id);
            return;
        }

        boolean deleted;
        if (account != null) {
            account.stop();
            deleted = deleteStorage(id, account.storageManager());
        } else {
            try {
                deleted = deleteStorage(id, storageManager.subSession(id));
            } catch (RuntimeException e) {
                logger.failure("Failed to delete the files of account " + id, e);
                deleted = false;
            }
        }

        if (deleted) {
            logger.info("Removed account " + id);
        } else {
            logger.warn("Removed account " + id + " from the account list, but its folder still holds files. Delete the folder " + id + " in the data folder by hand, it can contain the sign-in");
        }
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
                    messages.add("   Friends: " + account.friendCount());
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

    /**
     * @return True if the files of the account are gone
     */
    private boolean deleteStorage(String id, StorageManager storage) {
        try {
            storage.cleanup();
            return true;
        } catch (IOException | RuntimeException e) {
            logger.failure("Failed to delete the files of account " + id, e);
            return false;
        }
    }

    /**
     * @return The saved account IDs
     * @throws IOException If the list can't be read. Callers must not treat that as an empty
     *         list, or the next save would drop every saved account
     */
    private Set<String> savedIds() throws IOException {
        Set<String> ids = new TreeSet<>();
        String json = storageManager.subSessions();
        if (!json.isBlank()) {
            try {
                ids.addAll(List.of(Constants.GSON.fromJson(json, String[].class)));
            } catch (JsonParseException | NullPointerException e) {
                throw new IOException("sub_sessions.json is not a list of account IDs", e);
            }
        }
        return ids;
    }

    /**
     * Change the saved list of account IDs. The list on disk is the truth, not the running
     * accounts, so an account that failed to start stays saved.
     *
     * @param update The change to make, which returns true if it changed the list
     * @return True if the list changed
     */
    private synchronized boolean updateSavedIds(Predicate<Set<String>> update) throws IOException {
        Set<String> ids = savedIds();
        if (!update.test(ids)) {
            return false;
        }

        storageManager.subSessions(Constants.GSON.toJson(ids));
        return true;
    }
}
