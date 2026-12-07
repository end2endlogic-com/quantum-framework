package com.e2eq.framework.realmsetup;

/**
 * Sets a realm up for this application on the first signed-in request into it.
 *
 * <p>The request filters call it with the realm a request runs in, after that realm was admitted
 * and before its migration check, so a realm an operator installed the application in is migrated,
 * seeded and prepared by the application itself instead of by a callback from another service.
 * There is no implementation in the framework: a deployment opts in by carrying
 * {@code quantum-realm-setup}. Without one, an unmigrated realm is refused as before
 * ({@code REALM_NOT_MIGRATED}).</p>
 *
 * <p>Implementations are idempotent and cheap once a realm is set up: they are called on every
 * signed-in request outside the system realm.</p>
 */
public interface RequestRealmSetup {

    /**
     * Ensures {@code realm} is set up for this application, running setup once when it is not.
     *
     * @throws RealmSetupFailedException when setup ran and failed; nothing is recorded, so the
     *         next request retries it
     */
    void ensureSetUp(String realm);
}
