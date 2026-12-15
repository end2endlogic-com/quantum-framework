package com.e2eq.framework.model.persistent.morphia.changesets;

import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.persistent.morphia.*;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.persistent.BaseRepoTest;
import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.mutiny.Multi;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class SystemCredentialStartupLifecycleTest extends BaseRepoTest {
    @Inject AuthProviderFactory providers;
    @Inject CredentialRepo credentials;
    @Inject UserProfileRepo profiles;
    @Inject MorphiaDataStoreWrapper stores;
    @Inject EnvConfigUtils env;

    @Test
    void freshSystemSignsInWithoutProfileAndLegacyClassificationRepairIsIdempotent() throws Exception {
        var seed = new AddSystemUserCredential();
        seed.authProviderFactory = providers; seed.credentialRepo = credentials;
        seed.systemRealm = env.getSystemRealm(); seed.systemTenantId = env.getSystemTenantId();
        seed.systemOrgRefName = env.getSystemOrgRefName(); seed.systemAccountNumber = env.getSystemAccountNumber();
        seed.systemUserId = "system-seed-" + java.util.UUID.randomUUID() + "@fixture.test";
        seed.defaultSystemPassword = "Fixture-System-123!";
        try (var system = asSystem(); var session = stores.getDataStore(env.getSystemRealm()).startSession()) {
            try {
                Multi.createFrom().emitter(emitter -> {
                    try { seed.execute(session, null, emitter); emitter.complete(); }
                    catch (Exception failure) { emitter.fail(failure); }
                }).collect().asList().await().indefinitely();
                var credential = credentials.findByUserId(seed.systemUserId, seed.systemRealm, true).orElseThrow();
                assertEquals(AccountType.SYSTEM, credential.getAccountType());
                assertTrue(profiles.getByUserIdWithIgnoreRules(seed.systemRealm, seed.systemUserId).isEmpty());
                var login = providers.getAuthProvider().login(seed.systemUserId, seed.defaultSystemPassword, "quantum-system");
                assertTrue(login.authenticated(), () -> String.valueOf(login.negativeResponse()));
                credential.setAccountType(AccountType.USER);
                credentials.save(seed.systemRealm, credential);
                seed.repairSystemAccountType();
                var repaired = credentials.findByUserId(seed.systemUserId, seed.systemRealm, true).orElseThrow();
                assertEquals(AccountType.SYSTEM, repaired.getAccountType());
                seed.repairSystemAccountType();
                var unchanged = credentials.findByUserId(seed.systemUserId, seed.systemRealm, true).orElseThrow();
                assertEquals(repaired.getVersion(), unchanged.getVersion());
                assertEquals(repaired.getPasswordHash(), unchanged.getPasswordHash());
                assertTrue(profiles.getByUserIdWithIgnoreRules(seed.systemRealm, seed.systemUserId).isEmpty());
                var repairedLogin = providers.getAuthProvider().login(
                    seed.systemUserId, seed.defaultSystemPassword, "quantum-system");
                assertTrue(repairedLogin.authenticated(), () -> String.valueOf(repairedLogin.negativeResponse()));
            } finally {
                credentials.findByUserId(seed.systemUserId, seed.systemRealm, true).ifPresent(row -> {
                    try { credentials.delete(seed.systemRealm, row); }
                    catch (Exception failure) { throw new RuntimeException(failure); }
                });
            }
        }
    }
}
