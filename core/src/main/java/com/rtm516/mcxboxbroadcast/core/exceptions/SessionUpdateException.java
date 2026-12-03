package com.rtm516.mcxboxbroadcast.core.exceptions;

public class SessionUpdateException extends BroadcastException {
    public SessionUpdateException(String message) {
        super(message);
    }

    public SessionUpdateException(String message, Throwable cause) {
        super(message, cause);
    }
}
