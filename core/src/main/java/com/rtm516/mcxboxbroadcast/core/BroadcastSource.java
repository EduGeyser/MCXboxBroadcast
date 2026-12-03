package com.rtm516.mcxboxbroadcast.core;

/**
 * The server that the accounts broadcast. Every account reads it on its own, each time it
 * creates or updates its session.
 */
public interface BroadcastSource {
    /**
     * @return The values to show on the session card
     */
    SessionInfo sessionInfo();

    /**
     * @return The NetherNet endpoint players connect to, or null while the server has none
     */
    Endpoint endpoint();
}
