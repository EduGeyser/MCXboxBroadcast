package com.rtm516.mcxboxbroadcast.core;

import com.github.mizosoft.methanol.Methanol;
import com.google.gson.JsonParseException;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.exceptions.AgeVerificationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionCreationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.models.privacy.PrivacySettingsResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateHandleRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateSessionRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateSessionResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.SessionRef;
import com.rtm516.mcxboxbroadcast.core.models.session.SocialSummaryResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.member.SessionMember;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import org.java_websocket.util.NamedThreadFactory;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One Xbox account that broadcasts the server. It signs in, hosts its own Xbox session and
 * looks after its own friends. Accounts don't know about each other: each one reads what to
 * advertise from the {@link BroadcastSource} and runs on its own threads.
 */
public class SessionManager {
    private static final SecureRandom NONCE_RANDOM = new SecureRandom();

    private static final long FIRST_RETRY_SECONDS = 30;
    private static final long MAX_RETRY_SECONDS = 120;

    private final AuthManager authManager;
    private final FriendManager friendManager;
    private final GalleryManager galleryManager;
    private final HttpClient httpClient;
    private final Logger logger;
    private final StorageManager storageManager;
    private final NotificationManager notificationManager;
    private final CoreConfig config;
    private final BroadcastSource source;
    private final ScheduledExecutorService executor;

    // Guards the session state below. The websocket thread and the account's own threads both
    // change the session
    private final Object sessionLock = new Object();
    private final Map<String, String> nonces = new ConcurrentHashMap<>();
    // Volatile so stop() can close it without waiting for the lock
    private volatile RtaWebsocketClient rtaWebsocket;
    private ExpandedSessionInfo sessionInfo;
    private String lastSessionResponse;
    // Replaced sessions that still have to be closed and left
    private final List<RetiringSession> retiringSessions = new ArrayList<>();

    private volatile boolean stopped;

    /**
     * @param name The name of the account in the log and in thread names
     * @param storageManager The storage of this account
     * @param notificationManager The notification manager to use for sending messages
     * @param logger The logger to use for outputting messages
     * @param config The config to use
     * @param source The server to broadcast
     */
    public SessionManager(String name, StorageManager storageManager, NotificationManager notificationManager, Logger logger, CoreConfig config, BroadcastSource source) {
        this.httpClient = Methanol.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .requestTimeout(Duration.ofMillis(Integer.getInteger("http.request.timeout", 5000)))
            .build();

        this.logger = logger.prefixed(name);
        this.storageManager = storageManager;
        this.notificationManager = notificationManager;
        this.config = config;
        this.source = source;

        // Two threads, so slow friend list work can't hold up the session updates
        this.executor = Executors.newScheduledThreadPool(2, new NamedThreadFactory("MCXboxBroadcast " + name));

        this.authManager = new AuthManager(notificationManager, storageManager, this.logger);
        this.friendManager = new FriendManager(httpClient, this.logger, this);
        this.galleryManager = new GalleryManager(httpClient, this.logger, this);
    }

    /**
     * Sign in and start broadcasting. This returns at once and the work happens on the account's
     * own thread, because a first sign-in waits for the user to enter a code.
     *
     * @return A future that completes with true once the account is signed in, or with false if
     *         the sign-in failed or was cancelled by {@link #stop()}
     */
    public CompletableFuture<Boolean> start() {
        CompletableFuture<Boolean> signedIn = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                boolean success = false;
                try {
                    success = signIn();
                } catch (RuntimeException e) {
                    logger.error("Failed to sign in", e);
                } finally {
                    signedIn.complete(success);
                }

                if (success) {
                    createFirstSession(FIRST_RETRY_SECONDS);
                }
            });
        } catch (RejectedExecutionException e) {
            signedIn.complete(false);
        }
        return signedIn;
    }

    /**
     * Stop broadcasting and release the account's threads and connections
     */
    public void stop() {
        stopped = true;
        executor.shutdownNow();

        RtaWebsocketClient websocket = rtaWebsocket;
        if (websocket != null) {
            websocket.close();
        }

        storageManager.close();
    }

    private boolean signIn() {
        try {
            if (!authManager.signIn()) {
                // The auth manager logged why
                return false;
            }
        } catch (AgeVerificationException e) {
            logger.error("Xbox requires an age verification for this account. Sign in at xbox.com and complete it, then restart.");
            logger.error("You can skip the verification there and keep using the account, but some features may not work correctly.");
            return false;
        }

        logger.info("Signed in as " + getGamertag() + " (" + getXuid() + ") with " + socialSummary().targetFriendCount() + "/" + Constants.MAX_FRIENDS + " friends");

        checkPrivacySettings();
        return true;
    }

    /**
     * Create the session, and keep trying until it works. A stalled websocket handshake must
     * not leave the account without a session until the next restart.
     *
     * @param retrySeconds How long to wait before the next attempt if this one fails
     */
    private void createFirstSession(long retrySeconds) {
        if (stopped) {
            return;
        }

        try {
            // Read the server values after the sign-in. At extension start Geyser is still inside
            // its own startup and answers with the config values. The sign-in takes several round
            // trips, so after it Geyser answers with the values clients see. Clients cache the
            // session card until they restart, so the first values must already be correct.
            SessionInfo serverInfo = source.sessionInfo();

            synchronized (sessionLock) {
                if (sessionInfo == null) {
                    sessionInfo = new ExpandedSessionInfo(serverInfo, getGamertag());
                } else {
                    sessionInfo.updateSessionInfo(serverInfo, getGamertag());
                }

                createSession();
            }
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            if (stopped) {
                return;
            }

            logger.failure("Failed to create the Xbox session, retrying in " + retrySeconds + " seconds", e);
            schedule(() -> createFirstSession(Math.min(retrySeconds * 2, MAX_RETRY_SECONDS)), retrySeconds);
            return;
        }

        logger.info("Created the Xbox session");

        // A new device token makes Xbox forget the websocket connection the session is bound to
        authManager.setOnDeviceTokenRefreshCallback(() -> {
            try {
                logger.debug("Device token refreshed, recreating session...");
                synchronized (sessionLock) {
                    createSession();
                }
            } catch (SessionCreationException | SessionUpdateException e) {
                logger.failure("Failed to recreate the session after a device token refresh, retrying on the next update", e);
            }
        });

        try {
            int interval = config.session().updateInterval();
            executor.scheduleWithFixedDelay(this::update, interval, interval, TimeUnit.SECONDS);

            setShowcaseImage();
            updatePresence();
            friendManager.init(config.friendSync());
        } catch (RejectedExecutionException e) {
            // The account was stopped
        } catch (RuntimeException e) {
            logger.error("Failed to finish starting the account", e);
        }
    }

    /**
     * Connect the websocket and publish the session on it. Callers hold the session lock.
     */
    private void createSession() throws SessionCreationException, SessionUpdateException {
        sessionInfo.setXuid(getXuid());

        if (rtaWebsocket != null) {
            rtaWebsocket.close();
        }
        try {
            rtaWebsocket = new RtaWebsocketClient(this);
        } catch (IOException e) {
            throw new SessionCreationException(e.getMessage(), e);
        }
        rtaWebsocket.connect();

        // stop() may have run before the new websocket was in place
        if (stopped) {
            rtaWebsocket.close();
            throw new SessionCreationException("The account was stopped");
        }

        try {
            sessionInfo.setConnectionId(rtaWebsocket.getConnectionIdFuture().get(Constants.WEBSOCKET_CONNECTION_TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            // The connect is asynchronous, so the socket can still open after this
            // timeout. Close it, otherwise the next connection check sees an open
            // socket without a registered connection as healthy and never retries.
            rtaWebsocket.close();

            String reason = switch (e) {
                case TimeoutException _ -> "Xbox did not answer on the websocket within " + Constants.WEBSOCKET_CONNECTION_TIMEOUT.toSeconds() + " seconds";
                case ExecutionException _ -> "The websocket to Xbox closed before it was ready";
                default -> "Interrupted while connecting the websocket to Xbox";
            };
            throw new SessionCreationException(reason, e);
        }

        publishSession();
    }

    /**
     * Write the session to Xbox and point the account's activity at it, which is what makes
     * friends see it. Callers hold the session lock.
     */
    private void publishSession() throws SessionCreationException, SessionUpdateException {
        pushSession();

        CreateHandleRequest createHandleContent = new CreateHandleRequest(
            1,
            "activity",
            new SessionRef(
                Constants.SERVICE_CONFIG_ID,
                Constants.TEMPLATE_NAME,
                sessionInfo.getSessionId()
            )
        );

        HttpResponse<String> createHandleResponse;
        try {
            HttpRequest createHandleRequest = HttpRequest.newBuilder()
                .uri(Constants.CREATE_HANDLE)
                .header("Content-Type", "application/json")
                .header("Authorization", xboxToken())
                .header("x-xbl-contract-version", "107")
                .POST(HttpRequest.BodyPublishers.ofString(Constants.GSON.toJson(createHandleContent)))
                .build();

            createHandleResponse = httpClient.send(createHandleRequest, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            throw new SessionCreationException("Failed to create the activity handle: " + e.getMessage(), e);
        }

        lastSessionResponse = createHandleResponse.body();

        if (createHandleResponse.statusCode() != 200 && createHandleResponse.statusCode() != 201) {
            throw new SessionCreationException("Xbox rejected the activity handle with status " + createHandleResponse.statusCode() + ": " + createHandleResponse.body());
        }
    }

    /**
     * Write the current session values to Xbox. Callers hold the session lock.
     *
     * @return The session as Xbox has it after the write
     */
    private CreateSessionResponse pushSession() throws SessionUpdateException {
        Endpoint endpoint = source.endpoint();
        if (endpoint == null) {
            throw new SessionUpdateException("The server has no NetherNet endpoint yet");
        }
        sessionInfo.setEndpoint(endpoint);

        return parseSession(putSession(sessionInfo.getSessionId(), Constants.GSON.toJson(new CreateSessionRequest(sessionInfo, nonces))));
    }

    private CreateSessionResponse parseSession(String body) throws SessionUpdateException {
        try {
            CreateSessionResponse session = Constants.GSON.fromJson(body, CreateSessionResponse.class);
            if (session == null || session.members() == null) {
                throw new SessionUpdateException("Xbox answered without a session");
            }
            return session;
        } catch (JsonParseException e) {
            throw new SessionUpdateException("Failed to parse the session response: " + e.getMessage(), e);
        }
    }

    /**
     * @param sessionId The session to write to
     * @param body The JSON to merge into the session
     * @return The response body
     */
    private String putSession(String sessionId, String body) throws SessionUpdateException {
        HttpResponse<String> response;
        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(Constants.CREATE_SESSION.formatted(sessionId)))
                .header("Content-Type", "application/json")
                .header("Authorization", xboxToken())
                .header("x-xbl-contract-version", "107")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build();

            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            throw new SessionUpdateException(e.getMessage(), e);
        }

        if (response.statusCode() != 200 && response.statusCode() != 201 && response.statusCode() != 204) {
            throw new SessionUpdateException("Xbox rejected the session update with status " + response.statusCode() + ": " + response.body());
        }

        return response.body();
    }

    /**
     * The periodic update: bring the session in line with the server
     */
    private void update() {
        try {
            SessionInfo serverInfo = source.sessionInfo();

            synchronized (sessionLock) {
                sessionInfo.updateSessionInfo(serverInfo, getGamertag());

                if (reconnectIfNeeded()) {
                    return;
                }

                replaceSessionIfFull(pushSession());
                retireSessions();
            }
        } catch (SessionUpdateException e) {
            if (!stopped) {
                logger.failure("Failed to update the session, retrying on the next update", e);
            }
        } catch (RuntimeException e) {
            // An exception that escapes would end the periodic updates for good
            logger.error("Failed to update the session", e);
        }
    }

    /**
     * Reopen the websocket and publish the session again if the connection was lost. Callers
     * hold the session lock.
     *
     * @return True if the session was just published again
     */
    private boolean reconnectIfNeeded() throws SessionUpdateException {
        if (rtaWebsocket != null && rtaWebsocket.isOpen() && hasRegisteredConnection()) {
            return false;
        }

        logger.debug("Lost the websocket connection to Xbox, reconnecting");
        try {
            createSession();
        } catch (SessionCreationException e) {
            throw new SessionUpdateException("Lost the connection to Xbox and could not reconnect: " + e.getMessage(), e);
        }
        logger.debug("Reconnected to Xbox");
        return true;
    }

    /**
     * An open socket alone does not prove a working connection. A socket that never
     * received its connection ID, or received one that the session is not bound to,
     * is unknown to RTA: it never gets recycled, so it would pass an open check forever.
     *
     * @return True if the websocket holds the connection ID the session is bound to
     */
    private boolean hasRegisteredConnection() {
        CompletableFuture<String> future = rtaWebsocket.getConnectionIdFuture();
        if (!future.isDone() || future.isCompletedExceptionally()) {
            return false;
        }
        String connectionId = future.getNow(null);
        return connectionId != null && connectionId.equals(sessionInfo.getConnectionId());
    }

    /**
     * Move to a new session when this one is nearly full. Players stay members of a session
     * for as long as they play, so it can't be emptied. Callers hold the session lock.
     *
     * @param session The session as Xbox has it
     */
    private void replaceSessionIfFull(CreateSessionResponse session) throws SessionUpdateException {
        int members = session.members().size();
        if (members < Constants.SESSION_REPLACE_MEMBER_COUNT) {
            return;
        }

        String oldSessionId = sessionInfo.getSessionId();
        Map<String, String> oldNonces = new HashMap<>(nonces);

        sessionInfo.setSessionId(UUID.randomUUID().toString());
        nonces.clear();

        try {
            publishSession();
        } catch (SessionCreationException | SessionUpdateException e) {
            // Keep serving the old session, the next update tries again
            sessionInfo.setSessionId(oldSessionId);
            nonces.putAll(oldNonces);
            throw new SessionUpdateException("The session has " + members + "/30 members and creating a new one failed: " + e.getMessage(), e);
        }

        logger.info("Moved to a new session because the old one had " + members + "/30 members. Players in the old session keep playing");

        retiringSessions.add(new RetiringSession(oldSessionId, oldNonces));
        retireSessions();
    }

    /**
     * A replaced session on its way out
     *
     * @param sessionId The ID of the session
     * @param nonces The nonces of its members
     */
    private record RetiringSession(String sessionId, Map<String, String> nonces) {
    }

    /**
     * Close the replaced sessions and leave them. Nobody answers joins in a session without
     * this account, so it must not stay joinable. A session that could not be reached stays
     * queued for the next update. Callers hold the session lock.
     */
    private void retireSessions() {
        Iterator<RetiringSession> iterator = retiringSessions.iterator();
        while (iterator.hasNext()) {
            RetiringSession retiring = iterator.next();
            try {
                // Closing stops new members. Only a member can write to a session, so this
                // has to happen before leaving
                boolean hidden = config.session().hideOldSessions();
                CreateSessionResponse session = parseSession(putSession(retiring.sessionId(), Constants.GSON.toJson(new CreateSessionRequest(sessionInfo, retiring.nonces(), true, hidden))));

                // A player that got in just before the close still waits for a nonce
                if (syncNonces(session, retiring.nonces())) {
                    putSession(retiring.sessionId(), Constants.GSON.toJson(new CreateSessionRequest(sessionInfo, retiring.nonces(), true, hidden)));
                }

                // A member leaves by setting itself to null. Gson would drop the null, so the
                // body is written by hand
                putSession(retiring.sessionId(), "{\"members\":{\"me\":null}}");

                logger.debug("Closed and left the old session " + retiring.sessionId());
                iterator.remove();
            } catch (SessionUpdateException e) {
                if (e.getCause() instanceof IOException) {
                    logger.failure("Failed to close the old session " + retiring.sessionId() + ", retrying on the next update", e);
                } else {
                    // Xbox rejected the write, so trying again would not help
                    logger.failure("Failed to close the old session " + retiring.sessionId(), e);
                    iterator.remove();
                }
            }
        }
    }

    /**
     * Give every new session member a nonce, which their client waits for before it connects.
     * Called by the websocket when the session changed.
     *
     * @throws SessionUpdateException If the update fails
     */
    public void updateNonces() throws SessionUpdateException {
        synchronized (sessionLock) {
            if (sessionInfo == null || stopped) {
                return;
            }

            CreateSessionResponse session;
            try {
                HttpRequest getSessionRequest = HttpRequest.newBuilder()
                    .uri(URI.create(Constants.CREATE_SESSION.formatted(sessionInfo.getSessionId())))
                    .header("Content-Type", "application/json")
                    .header("Authorization", xboxToken())
                    .header("x-xbl-contract-version", "107")
                    .GET()
                    .build();

                session = parseSession(httpClient.send(getSessionRequest, HttpResponse.BodyHandlers.ofString()).body());
            } catch (IOException | InterruptedException e) {
                throw new SessionUpdateException(e.getMessage(), e);
            }

            // Only update the session properties if something changed
            if (syncNonces(session, nonces)) {
                replaceSessionIfFull(pushSession());
            }
        }
    }

    /**
     * Bring the nonces in line with the members of a session
     *
     * @param session The session as Xbox has it
     * @param nonces The nonces of that session, which this changes
     * @return True if the nonces changed
     */
    private boolean syncNonces(CreateSessionResponse session, Map<String, String> nonces) {
        // Collect active XUIDs from the session
        Set<String> activeXuids = new HashSet<>();
        for (SessionMember member : session.members().values()) {
            activeXuids.add(member.constants().get("system").xuid());
        }

        // Remove our own xuid
        activeXuids.remove(sessionInfo.getXuid());

        // Remove stale nonces
        boolean hasChanges = nonces.keySet().retainAll(activeXuids);

        for (String xuid : activeXuids) {
            if (!nonces.containsKey(xuid)) {
                byte[] bytes = new byte[8];
                NONCE_RANDOM.nextBytes(bytes);
                StringBuilder hex = new StringBuilder(16);
                for (byte b : bytes) {
                    hex.append(String.format("%02x", b));
                }

                nonces.put(xuid, hex.toString());

                logger.debug("Generated nonce for XUID " + xuid + ": " + hex);

                // A new nonce means a player joined through the Xbox session, the only
                // join path the friend expiry tracks
                recordJoin(xuid);

                hasChanges = true;
            }
        }

        return hasChanges;
    }

    /**
     * Record that a player joined through the Xbox session, so the friend expiry
     * counts them as active. Joins through other paths (direct IP, join codes,
     * the server list) are deliberately not tracked.
     *
     * @param xuid The XUID of the player that joined
     */
    private void recordJoin(String xuid) {
        try {
            StorageManager.PlayerHistoryStorage playerHistory = storageManager.playerHistory();
            Instant previous = playerHistory.lastSeen(xuid);
            Instant now = Instant.now();
            playerHistory.lastSeen(xuid, now);
            logger.debug("Recorded a join through the Xbox session for XUID " + xuid + " at " + now + " (previous record: " + (previous == null ? "none" : previous) + ")");
        } catch (IOException e) {
            logger.failure("Failed to record the join of XUID " + xuid, e);
        }
    }

    /**
     * Set the showcase image to the current screenshot
     */
    private void setShowcaseImage() {
        File imageFile = storageManager.screenshot();
        if (imageFile.exists()) {
            logger.info("Setting showcase image");
            if (galleryManager.setShowcase(imageFile)) {
                logger.info("Successfully set showcase image");
            }
        }
    }

    /**
     * Update the presence of the current user on Xbox LIVE
     */
    private void updatePresence() {
        if (stopped) {
            return;
        }

        int heartbeatAfter = 300;
        try {
            HttpRequest updatePresenceRequest = HttpRequest.newBuilder()
                .uri(URI.create(Constants.USER_PRESENCE.formatted(getXuid())))
                .header("Content-Type", "application/json")
                .header("Authorization", xboxToken())
                .header("x-xbl-contract-version", "3")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\": \"active\"}"))
                .build();

            HttpResponse<Void> updatePresenceResponse = httpClient.send(updatePresenceRequest, HttpResponse.BodyHandlers.discarding());

            if (updatePresenceResponse.statusCode() != 200) {
                logger.warn("Failed to update the presence, Xbox answered with status " + updatePresenceResponse.statusCode() + ". Retrying in " + heartbeatAfter + " seconds");
            } else {
                // Read X-Heartbeat-After header to get the next time we should update presence
                try {
                    heartbeatAfter = Integer.parseInt(updatePresenceResponse.headers().firstValue("X-Heartbeat-After").orElse("300"));
                } catch (NumberFormatException e) {
                    logger.debug("Failed to parse heartbeat after header, using default of 300");
                }
            }
        } catch (IOException | InterruptedException e) {
            logger.failure("Failed to update the presence, retrying in " + heartbeatAfter + " seconds", e);
        } catch (RuntimeException e) {
            // An exception that escapes would end the presence updates for good
            logger.error("Failed to update the presence", e);
        }

        logger.debug("Scheduling presence update in " + heartbeatAfter + " seconds");
        schedule(this::updatePresence, heartbeatAfter);
    }

    /**
     * Run a task later on the account's thread, unless the account stopped in the meantime
     */
    private void schedule(Runnable task, long delaySeconds) {
        try {
            executor.schedule(task, delaySeconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            // The account was stopped
        }
    }

    /**
     * Write the last handle response and the current session to the account's storage
     */
    public void dumpSession() {
        String sessionId;
        synchronized (sessionLock) {
            if (sessionInfo == null) {
                logger.warn("There is no session to dump yet");
                return;
            }
            sessionId = sessionInfo.getSessionId();
        }

        try {
            storageManager.lastSessionResponse(lastSessionResponse);

            HttpRequest getSessionRequest = HttpRequest.newBuilder()
                .uri(URI.create(Constants.CREATE_SESSION.formatted(sessionId)))
                .header("Content-Type", "application/json")
                .header("Authorization", xboxToken())
                .header("x-xbl-contract-version", "107")
                .GET()
                .build();

            storageManager.currentSessionResponse(httpClient.send(getSessionRequest, HttpResponse.BodyHandlers.ofString()).body());
        } catch (IOException | InterruptedException e) {
            logger.failure("Failed to dump the session", e);
        }
    }

    /**
     * Get the social summary for the current user
     *
     * @return The current social summary
     */
    public SocialSummaryResponse socialSummary() {
        try {
            HttpRequest socialSummaryRequest = HttpRequest.newBuilder()
                .uri(Constants.SOCIAL_SUMMARY)
                .header("Authorization", xboxToken())
                .header("x-xbl-contract-version", "3")
                .GET()
                .build();

            SocialSummaryResponse summary = Constants.GSON.fromJson(httpClient.send(socialSummaryRequest, HttpResponse.BodyHandlers.ofString()).body(), SocialSummaryResponse.class);
            if (summary != null) {
                return summary;
            }
        } catch (JsonParseException | IOException | InterruptedException e) {
            logger.failure("Failed to get the friend count", e);
        }

        return new SocialSummaryResponse(-1, -1, -1, false, false, false, false, "", -1, false, -1, -1, -1, "");
    }

    /**
     * Warn if the account's online status is hidden, as that hides the session from friends
     */
    private void checkPrivacySettings() {
        try {
            HttpRequest privacySettingsRequest = HttpRequest.newBuilder()
                .uri(Constants.PRIVACY_SETTINGS)
                .header("Authorization", xboxToken())
                .header("x-xbl-contract-version", "2")
                .GET()
                .build();

            HttpResponse<String> response = httpClient.send(privacySettingsRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                logger.debug("Unable to check privacy settings, got status " + response.statusCode() + ": " + response.body());
                return;
            }

            PrivacySettingsResponse settings = Constants.GSON.fromJson(response.body(), PrivacySettingsResponse.class);
            if (settings == null || settings.settings() == null) {
                logger.debug("Unable to check privacy settings, unexpected response: " + response.body());
                return;
            }

            for (PrivacySettingsResponse.Setting setting : settings.settings()) {
                if ("SharePresence".equals(setting.setting()) && "Blocked".equals(setting.value())) {
                    logger.warn("The privacy setting 'Others can see if you're online' is set to 'Only Me' for " + getGamertag() + ", friends will not see the session in their friends list");
                    logger.warn("Change it to 'Everyone' or 'Friends' at https://www.xbox.com/user/settings/privacy-and-safety");
                }
            }
        } catch (JsonParseException | IOException | InterruptedException e) {
            logger.debug("Unable to check privacy settings: " + e.getMessage());
        }
    }

    /**
     * @return True once the account is signed in
     */
    public boolean isSignedIn() {
        return authManager.isSignedIn();
    }

    /**
     * @return The Xbox authorization header (XBL3.0) for requests of this account
     * @throws IOException If the account has no valid sign-in
     */
    public String xboxToken() throws IOException {
        return authManager.getManager().getXboxLiveXstsToken().getUpToDate().getAuthorizationHeader();
    }

    /**
     * @return The Minecraft authorization header (MCToken) for requests of this account
     * @throws IOException If the account has no valid sign-in
     */
    public String minecraftToken() throws IOException {
        return authManager.getManager().getMinecraftSession().getUpToDate().getAuthorizationHeader();
    }

    /**
     * @return The ID of the session friends currently join
     */
    public String getSessionId() {
        return sessionInfo.getSessionId();
    }

    /**
     * Get the XUID of the current user
     *
     * @return The XUID of the current user
     */
    public String getXuid() {
        return authManager.getXuid();
    }

    /**
     * Get the Gamertag of the current user
     *
     * @return The Gamertag of the current user
     */
    public String getGamertag() {
        return authManager.getGamertag();
    }

    /**
     * Get the Xbox LIVE friend manager for this account
     *
     * @return The friend manager
     */
    public FriendManager friendManager() {
        return friendManager;
    }

    /**
     * Get the notification manager for this account
     *
     * @return The notification manager
     */
    public NotificationManager notificationManager() {
        return notificationManager;
    }

    /**
     * Get the storage manager for this account
     *
     * @return The storage manager
     */
    public StorageManager storageManager() {
        return storageManager;
    }

    /**
     * Get the threads this account runs its scheduled work on
     *
     * @return The scheduled thread pool
     */
    public ScheduledExecutorService scheduledThread() {
        return executor;
    }

    /**
     * Get the logger for this account
     *
     * @return The logger
     */
    public Logger logger() {
        return logger;
    }
}
