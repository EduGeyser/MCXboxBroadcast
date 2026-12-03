package com.rtm516.mcxboxbroadcast.core.models.session;

import com.rtm516.mcxboxbroadcast.core.ExpandedSessionInfo;

import java.util.Collections;
import java.util.Map;

public class CreateSessionRequest extends JoinSessionRequest {
    public final SessionProperties properties;

    public CreateSessionRequest(ExpandedSessionInfo sessionInfo, Map<String, String> nonces) {
        this(sessionInfo, nonces, false, false);
    }

    /**
     * @param sessionInfo The values to advertise
     * @param nonces The nonces of the session members
     * @param closed If the session refuses new members
     * @param hidden If the session is invite only, so friends of its members don't see it
     */
    public CreateSessionRequest(ExpandedSessionInfo sessionInfo, Map<String, String> nonces, boolean closed, boolean hidden) {
        super(sessionInfo);
        this.properties = new SessionProperties(new SessionSystemProperties(closed), new SessionCustomProperties(
            hidden ? 1 : 3,
            false,
            hidden ? "invite_only" : "joinable_by_friends",
            false,
            sessionInfo.getMaxPlayers(),
            sessionInfo.getPlayers(),
            true,
            Collections.singletonList(new Connection(sessionInfo.getNetherNetId(), sessionInfo.getPmsgId())),
            0,
            2,
            "level",
            sessionInfo.getHostName(),
            sessionInfo.getXuid(),
            "",
            sessionInfo.getWorldName(),
            "Adventure",
            sessionInfo.getProtocol(),
            sessionInfo.getVersion(),
            false,
            true,
            nonces
        ));
    }
}
