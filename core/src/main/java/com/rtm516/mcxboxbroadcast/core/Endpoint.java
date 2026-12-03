package com.rtm516.mcxboxbroadcast.core;

import java.math.BigInteger;

/**
 * The signaling address of a NetherNet server, as a session advertises it
 *
 * @param netherNetId The network ID of the server
 * @param pmsgId The PlayFab messaging ID that the server's signaling connection uses
 */
public record Endpoint(BigInteger netherNetId, String pmsgId) {
}
