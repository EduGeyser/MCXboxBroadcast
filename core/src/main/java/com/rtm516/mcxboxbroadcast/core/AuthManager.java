package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.rtm516.mcxboxbroadcast.core.exceptions.AgeVerificationException;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import net.lenni0451.commons.httpclient.HttpClient;
import net.raphimc.minecraftauth.MinecraftAuth;
import net.raphimc.minecraftauth.bedrock.BedrockAuthManager;
import net.raphimc.minecraftauth.msa.model.MsaDeviceCode;
import net.raphimc.minecraftauth.msa.service.impl.DeviceCodeMsaAuthService;
import net.raphimc.minecraftauth.util.MinecraftAuth4To5Migrator;
import net.raphimc.minecraftauth.util.http.exception.InformativeHttpRequestException;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * The sign-in of one account
 */
public class AuthManager {
    // How long to wait after an abandoned sign-in before asking again with a new code
    private static final Duration SIGN_IN_COOLDOWN = Duration.ofMinutes(5);

    private final NotificationManager notificationManager;
    private final StorageManager storageManager;
    private final Logger logger;

    private volatile BedrockAuthManager authManager;
    private Runnable onDeviceTokenRefreshCallback;
    private Instant lastAbandonedSignIn = Instant.MIN;

    /**
     * Create an instance of AuthManager
     *
     * @param notificationManager The notification manager to use for sending messages
     * @param storageManager      The storage manager to use for storing data
     * @param logger              The logger to use for outputting messages
     */
    public AuthManager(NotificationManager notificationManager, StorageManager storageManager, Logger logger) {
        this.notificationManager = notificationManager;
        this.storageManager = storageManager;
        this.logger = logger;
    }

    /**
     * Sign in with the saved sign-in if there is one. Otherwise ask the user to enter a code
     * and wait until they did, which blocks until the code expires.
     *
     * @return True if the account is signed in, false if the sign-in was abandoned or cancelled
     * @throws IOException If the sign-in failed for a reason that can pass, so trying again later can work
     * @throws AgeVerificationException If Xbox wants an age verification for the account
     */
    public synchronized boolean signIn() throws IOException {
        HttpClient httpClient = MinecraftAuth.createHttpClient();

        // A saved sign-in that can't be read or refreshed right now is not gone, so those
        // failures go to the caller, which tries again later
        BedrockAuthManager manager = loadSavedSignIn(httpClient);
        if (manager != null) {
            try {
                refreshTokens(manager);
                use(manager);
                return true;
            } catch (IOException e) {
                if (Logger.isInterrupt(e)) {
                    logger.info("Sign-in cancelled");
                    return false;
                }
                if (!isExpiredGrant(e)) {
                    throw e;
                }

                logger.warn("The saved sign-in is no longer valid, a new sign-in is needed");
                manager = null;
            }
        }

        // A failure of the code sign-in ends the attempt. Trying again on its own would ask for
        // a new code every time
        try {
            manager = signInWithCode(httpClient);
        } catch (InterruptedException e) {
            // The account was stopped or removed while it waited for the code
            Thread.currentThread().interrupt();
            logger.info("Sign-in cancelled");
        } catch (TimeoutException e) {
            logger.error("The sign-in code expired before anyone used it");
        } catch (IOException e) {
            if (Logger.isInterrupt(e)) {
                // The HTTP client reports an interrupt as a failed request
                logger.info("Sign-in cancelled");
            } else if (isExpiredGrant(e)) {
                logger.error("Xbox rejected the new sign-in as well. Sign in with username and password, not a passwordless method");
            } else {
                logger.failure("Failed to sign in with a code", e);
            }
        }

        if (manager == null) {
            lastAbandonedSignIn = Instant.now();
            return false;
        }

        // The sign-in worked and is saved. A failure of the first token requests can pass, so
        // it goes to the caller like a failed refresh of a saved sign-in
        refreshTokens(manager);
        use(manager);
        return true;
    }

    /**
     * @return The saved sign-in, or null if there is none or it can't be used
     * @throws IOException If the file could not be read
     */
    private BedrockAuthManager loadSavedSignIn(HttpClient httpClient) throws IOException {
        String cacheData = storageManager.cache();
        if (cacheData.isBlank()) {
            return null;
        }

        try {
            JsonObject json = JsonParser.parseString(cacheData).getAsJsonObject();

            // v4
            if (!json.has("_saveVersion")) {
                logger.info("Migrating auth data from v4 to v5...");
                json = MinecraftAuth4To5Migrator.migrateBedrockSave(json);
            }

            return BedrockAuthManager.fromJson(httpClient, Constants.BEDROCK_VERSION, json);
        } catch (Throwable e) {
            logger.error("Failed to load the saved sign-in from cache.json, a new sign-in is needed", e);
            return null;
        }
    }

    private BedrockAuthManager signInWithCode(HttpClient httpClient) throws IOException, InterruptedException, TimeoutException {
        // Explicitly define the callback to assist type inference for the generic T
        Consumer<MsaDeviceCode> deviceCodeCallback = msaDeviceCode -> {
            logger.info("To sign in, use a web browser to open the page " + msaDeviceCode.getVerificationUri() + " and enter the code " + msaDeviceCode.getUserCode() + " to authenticate.");
            notificationManager.sendSessionExpiredNotification(msaDeviceCode.getVerificationUri(), msaDeviceCode.getUserCode());
        };

        BedrockAuthManager manager = BedrockAuthManager.create(httpClient, Constants.BEDROCK_VERSION)
            .login(DeviceCodeMsaAuthService::new, deviceCodeCallback);

        // Save it before anything else can fail, the code can't be used a second time
        try {
            storageManager.cache(BedrockAuthManager.toJson(manager).toString());
        } catch (Exception e) {
            logger.failure("Failed to save the sign-in to cache.json", e);
        }
        return manager;
    }

    /**
     * Make a signed-in manager the current one and keep its tokens saved
     */
    private void use(BedrockAuthManager manager) {
        this.authManager = manager;

        manager.getChangeListeners().add(this::saveToCache);
        saveToCache();

        if (onDeviceTokenRefreshCallback != null) {
            manager.getXblDeviceToken().getChangeListeners().add(onDeviceTokenRefreshCallback::run);
        }
    }

    private void refreshTokens(BedrockAuthManager manager) throws IOException, AgeVerificationException {
        try {
            // Requesting up-to-date tokens will automatically refresh them if expired
            manager.getXboxLiveXstsToken().getUpToDate();
            manager.getPlayFabToken().getUpToDate();
            manager.getXboxUserProfile().getUpToDate();
        } catch (InformativeHttpRequestException e) {
            if (e.getMessage() != null && e.getMessage().contains("agecheck")) {
                throw new AgeVerificationException("Authentication failed due to age verification requirement", e);
            } else {
                throw e; // Rethrow if it's a different error
            }
        }
    }

    /**
     * @return True if Xbox no longer accepts the saved sign-in, so only a new sign-in helps
     */
    private static boolean isExpiredGrant(IOException e) {
        return e.getMessage() != null && e.getMessage().contains("invalid_grant");
    }

    private void saveToCache() {
        try {
            storageManager.cache(BedrockAuthManager.toJson(authManager).toString());
        } catch (Exception e) {
            logger.failure("Failed to save the sign-in to cache.json", e);
        }
    }

    /**
     * @return True once the account is signed in
     */
    public boolean isSignedIn() {
        return authManager != null;
    }

    /**
     * Get the manager with tokens that are valid now. If Xbox no longer accepts the saved
     * sign-in, this asks for a new one like {@link #signIn()} and blocks until it is done.
     *
     * @return The BedrockAuthManager
     * @throws IOException If the account is not signed in or the tokens could not be refreshed
     */
    public BedrockAuthManager getManager() throws IOException {
        BedrockAuthManager manager = authManager;
        if (manager == null) {
            throw new IOException("The account is not signed in");
        }

        try {
            refreshTokens(manager);
            return manager;
        } catch (AgeVerificationException e) {
            throw new IOException("Xbox requires an age verification for this account", e);
        } catch (IOException e) {
            if (!isExpiredGrant(e)) {
                throw e;
            }
        }

        return signInAgain(manager);
    }

    /**
     * @param expired The manager whose sign-in Xbox no longer accepts
     */
    private synchronized BedrockAuthManager signInAgain(BedrockAuthManager expired) throws IOException {
        // Another thread signed in again while this one waited
        if (authManager != expired) {
            return authManager;
        }

        // Every caller would otherwise ask for a sign-in of its own, one code after the other
        if (Instant.now().isBefore(lastAbandonedSignIn.plus(SIGN_IN_COOLDOWN))) {
            throw new IOException("The saved sign-in is no longer valid and nobody has signed in again yet");
        }

        logger.warn("The saved sign-in is no longer valid, a new sign-in is needed");

        // Without the saved sign-in the next attempt asks for a code
        try {
            storageManager.cache("");
        } catch (IOException ignored) {
        }

        try {
            if (!signIn()) {
                throw new IOException("The saved sign-in is no longer valid and the new sign-in did not finish");
            }
        } catch (AgeVerificationException e) {
            throw new IOException("Xbox requires an age verification for this account", e);
        }
        return authManager;
    }

    /**
     * Set a callback to be executed when the device token has been refreshed.
     *
     * @param onDeviceTokenRefreshCallback The callback to execute on device token refresh
     */
    public void setOnDeviceTokenRefreshCallback(Runnable onDeviceTokenRefreshCallback) {
        this.onDeviceTokenRefreshCallback = onDeviceTokenRefreshCallback;
        if (authManager != null) {
            authManager.getXblDeviceToken().getChangeListeners().add(onDeviceTokenRefreshCallback::run);
        }
    }

    /**
     * Get the Gamertag of the current user
     *
     * @return The Gamertag of the current user
     */
    public String getGamertag() {
        return authManager.getXboxUserProfile().getCached().getSettings().get("Gamertag");
    }

    /**
     * Get the XUID of the current user
     *
     * @return The XUID of the current user
     */
    public String getXuid() {
        return authManager.getXboxUserProfile().getCached().getId();
    }
}
