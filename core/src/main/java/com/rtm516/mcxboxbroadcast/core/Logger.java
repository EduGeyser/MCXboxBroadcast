package com.rtm516.mcxboxbroadcast.core;

import com.rtm516.mcxboxbroadcast.core.exceptions.BroadcastException;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * A basic logger interface to allow for custom logger implementations and wrappers
 */
public interface Logger {
    void info(String message);

    void warn(String message);

    void error(String message);

    void error(String message, Throwable ex);

    void debug(String message);

    Logger prefixed(String prefixString);

    /**
     * Log a failure as one warning line when the exception explains itself, which is the case
     * for network errors, timeouts and the extension's own exceptions. Their stack trace only
     * shows where the request was sent, so it goes to the debug log. Anything else is
     * unexpected and keeps its stack trace.
     *
     * @param message What failed, and what happens next if it is retried
     * @param ex The exception that caused the failure
     */
    default void failure(String message, Throwable ex) {
        Throwable cause = ex;
        while ((cause instanceof ExecutionException || cause instanceof CompletionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }

        if (isInterrupt(cause)) {
            // Only happens when the account is stopped
            debug(message + ": interrupted");
        } else if (cause instanceof IOException || cause instanceof TimeoutException || cause instanceof BroadcastException) {
            // Some exceptions have no message of their own, so take the first one down the chain
            String reason = null;
            for (Throwable t = cause; t != null && (reason == null || reason.isBlank()); t = t.getCause()) {
                reason = t.getMessage();
            }
            warn(message + ": " + (reason == null || reason.isBlank() ? cause.getClass().getSimpleName() : reason));
            debug(getStackTrace(ex));
        } else {
            error(message, ex);
        }
    }

    /**
     * @return True if the exception is an interrupt, or wraps one as some HTTP clients do
     */
    static boolean isInterrupt(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof InterruptedException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Helper to get the stack trace as a string
     *
     * @param ex the exception
     * @return the stack trace as a string
     */
    default String getStackTrace(Throwable ex) {
        // Create a PrintWriter to write the stack trace to
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);

        // Write the stack trace to the PrintWriter
        ex.printStackTrace(pw);

        // Close the PrintWriter
        pw.close();

        // Return the stack trace as a string
        return sw.toString();
    }
}
