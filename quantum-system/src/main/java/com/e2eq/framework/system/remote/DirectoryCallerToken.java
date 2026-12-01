package com.e2eq.framework.system.remote;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * The caller's bearer for directory calls made while that caller's SecurityIdentity is being
 * built. The identity augmentor holds the already-validated token and names it here for the
 * duration of its work; a remote directory call on the same thread forwards it.
 *
 * <p>Reading the token through an injected {@code JsonWebToken} at that point would wait, without
 * a timeout, for the very identity being built.</p>
 */
public final class DirectoryCallerToken {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private DirectoryCallerToken() {
    }

    /** Runs {@code work} with {@code token} as the caller's bearer; a blank token names none. */
    public static <T> T callingAs(String token, Supplier<T> work) {
        if (token == null || token.isBlank()) {
            return work.get();
        }
        String previous = CURRENT.get();
        CURRENT.set(token.trim());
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

    public static Optional<String> current() {
        return Optional.ofNullable(CURRENT.get());
    }
}
