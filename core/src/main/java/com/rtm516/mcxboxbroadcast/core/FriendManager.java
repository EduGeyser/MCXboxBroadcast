package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonParseException;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.exceptions.XboxFriendsException;
import com.rtm516.mcxboxbroadcast.core.models.friend.FriendAddResponse;
import com.rtm516.mcxboxbroadcast.core.models.friend.FriendModifyResponse;
import com.rtm516.mcxboxbroadcast.core.models.friend.PeopleResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateHandleRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.SessionRef;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class FriendManager {
    private static final int MIN_RETRY_SECONDS = 30;

    private final HttpClient httpClient;
    private final Logger logger;
    private final SessionManager sessionManager;
    private final Map<String, String> toAdd;
    private final Map<String, String> toRemove;

    // Read and changed from the account's threads and its websocket thread
    private volatile List<PeopleResponse.Person> lastFriendCache;
    private Future<?> internalScheduledFuture;
    private boolean initialInvite;
    private boolean autoFriend = true;

    public FriendManager(HttpClient httpClient, Logger logger, SessionManager sessionManager) {
        this.httpClient = httpClient;
        this.logger = logger;
        this.sessionManager = sessionManager;

        this.toAdd = new ConcurrentHashMap<>();
        this.toRemove = new ConcurrentHashMap<>();
    }

    /**
     * Get the list of friends
     *
     * @return A list of {@link PeopleResponse.Person} of your friends
     * @throws XboxFriendsException If there was an error getting friends from Xbox Live
     */
    public List<PeopleResponse.Person> get() throws XboxFriendsException {
        List<PeopleResponse.Person> people = new CopyOnWriteArrayList<>();

        String lastResponse = "";
        try {
            HttpRequest xboxFriendsRequest = HttpRequest.newBuilder()
                .uri(Constants.FRIENDS)
                .header("Authorization", sessionManager.xboxToken())
                .header("x-xbl-contract-version", "7")
                .header("accept-language", "en-GB")
                .timeout(Duration.ofSeconds(15)) // Give a much longer than normal timeout in case the friends list is large and takes a while to return
                .GET()
                .build();

            // Get the list of friends from the api
            lastResponse = httpClient.send(xboxFriendsRequest, HttpResponse.BodyHandlers.ofString()).body();

            // We sometimes get an empty response so don't try and parse it
            if (!lastResponse.isEmpty()) {
                PeopleResponse xboxFriendsResponse = Constants.GSON.fromJson(lastResponse, PeopleResponse.class);

                if (xboxFriendsResponse.people != null) {
                    people.addAll(xboxFriendsResponse.people);
                }
            }
        } catch (JsonParseException | IOException | InterruptedException e) {
            logger.debug("Friends request response: " + lastResponse);
            throw new XboxFriendsException(e.getMessage(), e);
        }

        lastFriendCache = people;
        return people;
    }

    /**
     * Add a friend from xbox live
     *
     * @param xuid The XUID of the friend to add
     * @param gamertag The gamertag of the friend to add
     */
    public void add(String xuid, String gamertag) {
        // Remove the user from the remove list (if they are on it)
        toRemove.remove(xuid);

        // Add the user to the add list
        toAdd.put(xuid, gamertag);

        // Process the add/remove requests
        callInternalProcess();
    }

    /**
     * Remove a friend from xbox live
     *
     * @param xuid The XUID of the friend to remove
     * @param gamertag The gamertag of the friend to remove
     */
    public void remove(String xuid, String gamertag) {
        // Try and get the gamertag from the cache if it wasn't provided
        if (gamertag == null) {
            Optional<PeopleResponse.Person> foundFriend = lastFriendCache().stream().filter(person -> person.xuid.equals(xuid)).findFirst();
            if (foundFriend.isPresent()) {
                gamertag = foundFriend.get().gamertag;
            } else {
                gamertag = "Unknown";
            }
        }

        // Remove the user from the add list (if they are on it)
        toAdd.remove(xuid);

        // Add the user to the remove list
        toRemove.put(xuid, gamertag);

        // Process the add/remove requests
        callInternalProcess();
    }

    public void init(CoreConfig.FriendSyncConfig friendSyncConfig) {
        autoFriend = friendSyncConfig.autoFriend();

        // Initialize the auto friend sync if enabled
        initAutoFriend(friendSyncConfig);

        // Accept any pending friend requests if enabled incase we got any while offline
        acceptPendingFriendRequests();

        if (!friendSyncConfig.expiry().enabled()) return;

        StorageManager.PlayerHistoryStorage playerHistory = sessionManager.storageManager().playerHistory();
        if (playerHistory.isFirstRun()) {
            logger.info("Player history is being initialized for the first time, this may take a few seconds");
            try {
                for (PeopleResponse.Person friend : get()) {
                    playerHistory.lastSeen(friend.xuid, Instant.now());
                }
            } catch (XboxFriendsException | IOException e) {
                logger.failure("Failed to initialize the player history", e);
            }
        } else {
            try {
                Set<String> friendXuids = lastFriendCache().stream().map(person -> person.xuid).collect(Collectors.toUnmodifiableSet());
                Set<String> historyXuids = playerHistory.all().keySet();

                // Remove any players from history that are no longer friends
                for (String xuid : historyXuids) {
                    if (!friendXuids.contains(xuid)) {
                        playerHistory.clear(xuid);
                    }
                }

                // Add any friends that are missing from history
                for (String xuid : friendXuids) {
                    if (!historyXuids.contains(xuid)) {
                        playerHistory.lastSeen(xuid, Instant.now());
                    }
                }
            } catch (IOException e) {
                logger.failure("Failed to clean up the player history", e);
            }
        }

        sessionManager.scheduledThread().scheduleWithFixedDelay(() -> expireFriends(friendSyncConfig, playerHistory), 10, friendSyncConfig.expiry().check(), TimeUnit.SECONDS);
    }

    /**
     * Remove the friends that have not joined through this account for the configured time
     */
    private void expireFriends(CoreConfig.FriendSyncConfig friendSyncConfig, StorageManager.PlayerHistoryStorage playerHistory) {
        try {
            Map<String, String> xuidGamertagMap = new HashMap<>();
            lastFriendCache().forEach(person -> xuidGamertagMap.put(person.xuid, person.gamertag));

            Instant cutoff = Instant.now().minusSeconds(TimeUnit.DAYS.toSeconds(friendSyncConfig.expiry().days()));
            Map<String, Instant> history = playerHistory.all();
            int expired = 0;
            int strangers = 0;

            for (Map.Entry<String, Instant> entry : history.entrySet()) {
                String xuid = entry.getKey();
                Instant lastSeen = entry.getValue();

                if (!xuidGamertagMap.containsKey(xuid)) {
                    // Friends of friends and invited players join the session without being
                    // friends, so the history can hold players we never befriended
                    strangers++;
                    logger.debug(xuid + " is not a friend (last seen " + lastSeen + "), clearing their history");
                    playerHistory.clear(xuid);
                    continue;
                }

                if (lastSeen.isBefore(cutoff)) {
                    expired++;
                    logger.info("Removing " + xuidGamertagMap.get(xuid) + " (" + xuid + ") from friends, last seen " + lastSeen + " is before the cutoff " + cutoff);
                    remove(xuid, xuidGamertagMap.get(xuid));
                }
            }

            logger.debug("Checked " + history.size() + " tracked players against " + xuidGamertagMap.size() + " friends with cutoff " + cutoff + ": " + expired + " expired, " + strangers + " not friends");
        } catch (IOException e) {
            logger.failure("Failed to check for expired friends, retrying on the next check", e);
        } catch (RuntimeException e) {
            // An exception that escapes would end the periodic check for good
            logger.error("Failed to check for expired friends", e);
        }
    }

    /**
     * Set up a scheduled task to accept friend requests
     *
     * @param friendSyncConfig The config to use for the auto friend sync
     */
    private void initAutoFriend(CoreConfig.FriendSyncConfig friendSyncConfig) {
        this.initialInvite = friendSyncConfig.initialInvite();
        if (friendSyncConfig.autoFriend()) {
            sessionManager.scheduledThread().scheduleWithFixedDelay(this::acceptPendingFriendRequests, friendSyncConfig.updateInterval(), friendSyncConfig.updateInterval(), TimeUnit.SECONDS);
        }
    }

    /**
     * Internal function to check if the XUID is a guest account (used by split screen)
     *
     * @return True if the XUID is a guest account
     */
    private boolean isGuestAccount(long xuid) {
        return xuid >> 52 == 1;
    }

    /**
     * @see #isGuestAccount(long)
     */
    private boolean isGuestAccount(String xuid) {
        try {
            return isGuestAccount(Long.parseLong(xuid));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * Calls the internal process to handle adding/removing friends if it isn't already running
     */
    private synchronized void callInternalProcess() {
        // If we are already running then don't run again
        if (internalScheduledFuture != null && !internalScheduledFuture.isDone()) {
            return;
        }

        try {
            internalScheduledFuture = sessionManager.scheduledThread().submit(this::internalProcess);
        } catch (RejectedExecutionException e) {
            // The account was stopped
        }
    }

    /**
     * Internal function to process the add/remove requests
     * This will also handle retrying requests if they fail due to rate limits or other errors
     */
    private void internalProcess() {
        // -1 until Xbox sends a Retry-After header
        int retryAfter = -1;

        // Anything from this set still queued at the end failed or was skipped after a failure
        Set<String> queuedBefore = new HashSet<>(toAdd.keySet());
        queuedBefore.addAll(toRemove.keySet());

        try {
            retryAfter = Math.max(processAdds(), processRemoves());
        } catch (RuntimeException e) {
            logger.error("Failed to process the friend changes", e);
        }

        // If we still have friends to add or remove then schedule another run after the retry after time
        if (!toAdd.isEmpty() || !toRemove.isEmpty()) {
            // Without a Retry-After (network errors, unhandled error codes) a failed request
            // would otherwise retry immediately in a tight loop
            int delay;
            if (retryAfter >= 0) {
                delay = retryAfter;
            } else {
                boolean failed = queuedBefore.stream().anyMatch(xuid -> toAdd.containsKey(xuid) || toRemove.containsKey(xuid));
                delay = failed ? MIN_RETRY_SECONDS : 0;
            }

            try {
                synchronized (this) {
                    internalScheduledFuture = sessionManager.scheduledThread().schedule(this::internalProcess, delay, TimeUnit.SECONDS);
                }
            } catch (RejectedExecutionException e) {
                // The account was stopped
            }
        }
    }

    /**
     * Send the queued friend adds to Xbox
     *
     * @return The seconds Xbox asked to wait before the next request, or -1 if it did not ask
     */
    private int processAdds() {
        // Create a copy of the list to iterate over, so we don't get a concurrent modification exception
        for (Map.Entry<String, String> entry : new HashMap<>(toAdd).entrySet()) {
            String friend = entry.getValue() + " (" + entry.getKey() + ")";

            try {
                HttpRequest xboxFriendRequest = HttpRequest.newBuilder()
                    .uri(URI.create(Constants.FRIEND.formatted(entry.getKey())))
                    .header("Authorization", sessionManager.xboxToken())
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .build();

                HttpResponse<String> response = httpClient.send(xboxFriendRequest, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    // The request was successful so remove them from the list
                    toAdd.remove(entry.getKey());

                    FriendAddResponse addResponse = Constants.GSON.fromJson(response.body(), FriendAddResponse.class);
                    if (addResponse.isFriend) {
                        // Let the user know we added a friend
                        logger.info("Added " + friend + " as a friend");
                        sendInvite(entry.getKey());

                        // Start their expiry period now. Without a record the expiry check
                        // would not see them until the next restart
                        try {
                            sessionManager.storageManager().playerHistory().lastSeen(entry.getKey(), Instant.now());
                        } catch (IOException e) {
                            logger.failure("Failed to record when " + friend + " was added", e);
                        }

                        // Add the user to the cache
                        List<PeopleResponse.Person> cache = lastFriendCache();
                        if (cache.stream().noneMatch(p -> p.xuid.equals(entry.getKey()))) {
                            PeopleResponse.Person person = new PeopleResponse.Person();
                            person.xuid = entry.getKey();
                            person.gamertag = entry.getValue();
                            person.isFriend = true;
                            cache.add(person);
                        }
                    } else {
                        // They hadn't sent us a request so we sent them one
                        logger.info("Sent a friend request to " + friend);
                    }
                } else if (response.statusCode() == 429) {
                    logger.debug("Failed to add " + friend + " as a friend: (" + response.statusCode() + ") " + response.body());

                    // Stop here, so we don't try to add more friends
                    return retryAfter(response);
                } else {
                    FriendModifyResponse modifyResponse = Constants.GSON.fromJson(response.body(), FriendModifyResponse.class);

                    // 1011 - The requested friend operation was forbidden.
                    // 1015 - An invalid request was attempted.
                    // 1028 - The attempted People request was rejected because it would exceed the People list limit.
                    // 1039 - Request could not be completed due to another request taking precedence.
                    // 1049 - Target user privacy settings do not allow friend requests to be received.

                    if (modifyResponse != null && modifyResponse.code() == 1028) {
                        logger.error("The friend list is full, unable to add " + friend + " as a friend");

                        // Nothing else can be added so clear the list
                        toAdd.clear();
                        return -1;
                    } else if (modifyResponse != null && (modifyResponse.code() == 1011 || modifyResponse.code() == 1049)) {
                        // The friend wasn't added successfully so remove them from the list
                        // This seems to happen in some cases, I assume from the user blocking us or having account restrictions
                        toAdd.remove(entry.getKey());

                        // Decline their friend request so we don't keep trying to accept it
                        try {
                            declineFriendRequest(entry.getKey());
                        } catch (IOException | InterruptedException e) {
                            logger.debug("Failed to decline friend request from " + friend + ": " + e.getMessage());
                        }

                        logger.warn("Unable to add " + friend + " as a friend due to restrictions on their account");
                        sessionManager.notificationManager().sendFriendRestrictionNotification(entry.getValue(), entry.getKey());
                    } else {
                        logger.warn("Failed to add " + friend + " as a friend, retrying in " + MIN_RETRY_SECONDS + " seconds: (" + response.statusCode() + ") " + response.body());
                    }
                }
            } catch (JsonParseException | IOException | InterruptedException e) {
                logger.failure("Failed to add " + friend + " as a friend, retrying in " + MIN_RETRY_SECONDS + " seconds", e);
                return -1;
            }
        }

        return -1;
    }

    /**
     * Send the queued friend removals to Xbox. Xbox limits them separately from adds, so
     * this runs even after an add hit the rate limit.
     *
     * @return The seconds Xbox asked to wait before the next request, or -1 if it did not ask
     */
    private int processRemoves() {
        // Create a copy of the list to iterate over, so we don't get a concurrent modification exception
        for (Map.Entry<String, String> entry : new HashMap<>(toRemove).entrySet()) {
            String friend = entry.getValue() + " (" + entry.getKey() + ")";

            try {
                HttpRequest xboxFriendRequest = HttpRequest.newBuilder()
                    .uri(URI.create(Constants.FRIEND.formatted(entry.getKey())))
                    .header("Authorization", sessionManager.xboxToken())
                    .DELETE()
                    .build();

                HttpResponse<String> response = httpClient.send(xboxFriendRequest, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 || response.statusCode() == 204) {
                    // The friend was removed successfully so remove them from the list
                    toRemove.remove(entry.getKey());

                    // Let the user know we removed a friend
                    logger.info("Removed " + friend + " as a friend");

                    try {
                        sessionManager.storageManager().playerHistory().clear(entry.getKey());
                    } catch (IOException e) {
                        logger.failure("Failed to clear the history of " + friend, e);
                    }

                    // Remove the user from the cache
                    lastFriendCache().removeIf(p -> p.xuid.equals(entry.getKey()));
                } else if (response.statusCode() == 429) {
                    logger.debug("Failed to remove " + friend + " as a friend: (" + response.statusCode() + ") " + response.body());

                    // Stop here, so we don't try to remove more friends
                    return retryAfter(response);
                } else {
                    logger.warn("Failed to remove " + friend + " as a friend, retrying in " + MIN_RETRY_SECONDS + " seconds: (" + response.statusCode() + ") " + response.body());
                }
            } catch (IOException | InterruptedException e) {
                logger.failure("Failed to remove " + friend + " as a friend, retrying in " + MIN_RETRY_SECONDS + " seconds", e);
                return -1;
            }
        }

        return -1;
    }

    /**
     * @return The seconds from the Retry-After header of a response, or -1 if it has none
     */
    private static int retryAfter(HttpResponse<String> response) {
        try {
            return response.headers().firstValue("Retry-After").map(Integer::parseInt).orElse(-1);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Decline a friend request from a user
     *
     * @param xuid The XUID of the user to target
     */
    private void declineFriendRequest(String xuid) throws IOException, InterruptedException {
        HttpRequest declineRequest = HttpRequest.newBuilder()
            .uri(URI.create(Constants.FRIEND.formatted(xuid)))
            .header("Authorization", sessionManager.xboxToken())
            .DELETE()
            .build();

        HttpResponse<String> response = httpClient.send(declineRequest, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 && response.statusCode() != 204) {
            throw new IOException(response.statusCode() + ": " + response.body());
        }
    }

    /**
     * Get the last friend cache
     * This is the list of friends we got from the last get request
     *
     * @return The last friend cache
     */
    public List<PeopleResponse.Person> lastFriendCache() {
        List<PeopleResponse.Person> cache = lastFriendCache;
        if (cache == null) {
            try {
                // If the cache is empty then get the current friends from Xbox Live
                cache = get();
            } catch (XboxFriendsException e) {
                logger.failure("Failed to get the friend list", e);
                cache = new CopyOnWriteArrayList<>();
                lastFriendCache = cache;
            }
        }

        return cache;
    }

    /**
     * Accept any pending friend requests if auto friend is enabled
     */
    public void acceptPendingFriendRequests() {
        if (!autoFriend) {
            return;
        }

        try {
            // Get the pending friend requests
            HttpRequest friendRequests = HttpRequest.newBuilder()
                .uri(Constants.FRIEND_REQUESTS)
                .header("Authorization", sessionManager.xboxToken())
                .header("x-xbl-contract-version", "7")
                .header("accept-language", "en-GB")
                .GET()
                .build();

            HttpResponse<String> response = httpClient.send(friendRequests, HttpResponse.BodyHandlers.ofString());
            PeopleResponse friendRequestResponse = Constants.GSON.fromJson(response.body(), PeopleResponse.class);

            // We got no pending friend requests returned
            if (friendRequestResponse == null || friendRequestResponse.people == null) {
                return;
            }

            // Add them through the normal process to handle rate limits
            for (PeopleResponse.Person person : friendRequestResponse.people) {
                // Make sure we are not targeting a subaccount (eg: split screen)
                if (isGuestAccount(person.xuid)) {
                    continue;
                }

                if (!toAdd.containsKey(person.xuid)) {
                    add(person.xuid, person.gamertag);
                }
            }
        } catch (JsonParseException | IOException | InterruptedException e) {
            logger.failure("Failed to accept friend requests, retrying on the next check", e);
        } catch (RuntimeException e) {
            // An exception that escapes would end the periodic check for good
            logger.error("Failed to accept friend requests", e);
        }
    }

    /**
     * Send an invite to a given xuid for the current game session
     *
     * @param xuid The XUID of the user to invite
     */
    public void sendInvite(String xuid) {
        // Only invite if enabled
        if (!initialInvite) {
            return;
        }

        try {
            CreateHandleRequest createHandleContent = new CreateHandleRequest(
                1,
                "invite",
                new SessionRef(
                    Constants.SERVICE_CONFIG_ID,
                    Constants.TEMPLATE_NAME,
                    sessionManager.getSessionId()
                ),
                xuid,
                Map.of("titleId", Constants.TITLE_ID) // Minecraft Windows title Id
            );

            HttpRequest sendInvite = HttpRequest.newBuilder()
                .uri(Constants.CREATE_HANDLE)
                .header("Authorization", sessionManager.xboxToken())
                .header("x-xbl-contract-version", "107")
                .POST(HttpRequest.BodyPublishers.ofString(Constants.GSON.toJson(createHandleContent)))
                .build();

            HttpResponse<String> inviteResponse = httpClient.send(sendInvite, HttpResponse.BodyHandlers.ofString());
            logger.debug(inviteResponse.body());
        } catch (IOException | InterruptedException e) {
            logger.failure("Failed to send an invite to " + xuid, e);
        }
    }
}
