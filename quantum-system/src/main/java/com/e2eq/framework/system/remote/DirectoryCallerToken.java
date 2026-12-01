package com.e2eq.framework.system.remote;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Marks that a caller's SecurityIdentity is being built on this thread, and names that caller's
 * already-validated bearer (if it has one) for directory calls made meanwhile. The identity
 * augmentor holds the token and names it here for the duration of its work.
 *
 * <p>While the identity is being built, nothing may wait for it: an injected {@code JsonWebToken}
 * or the request's deferred identity would wait, without a timeout, for the very identity being
 * built. {@link DirectoryBearer} therefore never waits while {@link #augmenting()}.</p>
 */
public final class DirectoryCallerToken {

    /**
     * The request attribute under which the augmentor records the caller's validated token, so
     * directory calls later in the same request carry the same caller, wherever its token came
     * from (an Authorization header or a cookie).
     */
    public static final String REQUEST_ATTRIBUTE = "quantum.directory.caller-token";

    /**
     * Recorded under {@link #REQUEST_ATTRIBUTE} for a caller with no bearer of its own (anonymous,
     * or not authenticated by a JWT): its directory calls carry the configured directory token.
     */
    public static final String NO_CALLER_BEARER = "";

    private record Caller(String token) {
    }

    private static final ThreadLocal<Caller> CURRENT = new ThreadLocal<>();

    private DirectoryCallerToken() {
    }

    /**
     * Runs {@code work} as the building of a caller's identity, with {@code token} as that
     * caller's bearer; a blank token names none (the caller has no bearer of its own).
     */
    public static <T> T callingAs(String token, Supplier<T> work) {
        Caller previous = CURRENT.get();
        CURRENT.set(new Caller(token == null || token.isBlank() ? null : token.trim()));
        try {
            return work.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** True while a caller's identity is being built on this thread. */
    public static boolean augmenting() {
        return CURRENT.get() != null;
    }

    /** The bearer of the caller whose identity is being built, if it has one. */
    public static Optional<String> current() {
        Caller caller = CURRENT.get();
        return caller == null ? Optional.empty() : Optional.ofNullable(caller.token());
    }
}
