package com.e2eq.framework.realmsetup;

/**
 * An application's own work to set a realm up, after the realm's migrations and seed packs
 * (for example the records the application used to write when another service called its
 * {@code POST /internal/realms}). Discovered through CDI and run in ascending {@link #order()}.
 *
 * <p>A step must be idempotent: it runs once per realm and application version in a process,
 * but two instances of the application may both run it for the same realm, and a failure part
 * way through runs every step again on the next request.</p>
 */
public interface RealmSetupStep {

    /** A short name, reported as the failed step when {@link #setUp} throws. */
    String name();

    /** Ordering among steps; lower runs first. */
    default int order() {
        return 0;
    }

    /** Sets {@code realm} up for this application. Throw to fail setup; nothing is recorded. */
    void setUp(String realm) throws Exception;
}
