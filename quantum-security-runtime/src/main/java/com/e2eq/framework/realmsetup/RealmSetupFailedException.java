package com.e2eq.framework.realmsetup;

/**
 * Setting a realm up failed. Nothing was recorded for the realm, so the next request retries.
 * The message is logged, never returned to the caller.
 */
public class RealmSetupFailedException extends RuntimeException {

    private final String realm;
    private final String step;

    public RealmSetupFailedException(String realm, String step, String message, Throwable cause) {
        super(message, cause);
        this.realm = realm;
        this.step = step;
    }

    public String getRealm() {
        return realm;
    }

    /** The setup step that failed (for example {@code migrations}, {@code seeds}, or an application step's name). */
    public String getStep() {
        return step;
    }
}
