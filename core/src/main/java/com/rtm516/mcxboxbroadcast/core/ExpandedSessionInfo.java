package com.rtm516.mcxboxbroadcast.core;

import java.math.BigInteger;
import java.util.UUID;

/**
 * Everything one account's session advertises: the shared server values plus the account's
 * own identity in the session
 */
public class ExpandedSessionInfo extends SessionInfo {
    private String connectionId = "";
    private String xuid = "";
    private String sessionId = UUID.randomUUID().toString();

    private BigInteger netherNetId;
    private String pmsgId;

    /**
     * @param sessionInfo The server values to advertise
     * @param fallbackHostName The host name to show when the server has none
     */
    ExpandedSessionInfo(SessionInfo sessionInfo, String fallbackHostName) {
        updateSessionInfo(sessionInfo, fallbackHostName);
    }

    public void updateSessionInfo(SessionInfo sessionInfo, String fallbackHostName) {
        setHostName(sessionInfo.getHostName().isEmpty() ? fallbackHostName : sessionInfo.getHostName());
        setWorldName(sessionInfo.getWorldName().isEmpty() ? getHostName() : sessionInfo.getWorldName());
        setPlayers(sessionInfo.getPlayers());
        setMaxPlayers(sessionInfo.getMaxPlayers());
    }

    public void setEndpoint(Endpoint endpoint) {
        this.netherNetId = endpoint.netherNetId();
        this.pmsgId = endpoint.pmsgId();
    }

    public String getConnectionId() {
        return connectionId;
    }

    public void setConnectionId(String connectionId) {
        this.connectionId = connectionId;
    }

    public String getXuid() {
        return xuid;
    }

    public void setXuid(String xuid) {
        this.xuid = xuid;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public BigInteger getNetherNetId() {
        return netherNetId;
    }

    public String getPmsgId() {
        return pmsgId;
    }
}
