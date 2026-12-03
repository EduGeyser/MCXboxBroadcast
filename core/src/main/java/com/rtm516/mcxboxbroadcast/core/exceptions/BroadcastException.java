package com.rtm516.mcxboxbroadcast.core.exceptions;

/**
 * A failure that the message describes in full, so the log needs no stack trace for it
 */
public class BroadcastException extends Exception {
    public BroadcastException(String message) {
        super(message);
    }

    public BroadcastException(String message, Throwable cause) {
        super(message, cause);
    }
}
