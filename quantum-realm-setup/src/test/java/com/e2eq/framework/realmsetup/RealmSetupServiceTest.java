package com.e2eq.framework.realmsetup;

import com.e2eq.framework.model.persistent.migration.base.MigrationService;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.service.seed.SeedStartupRunner;
import com.e2eq.framework.util.EnvConfigUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** T-3.2 (auth-system-decoupling plan): the application sets a realm up itself, once. */
class RealmSetupServiceTest {

    final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    final InMemoryReceipts receipts = new InMemoryReceipts();

    @AfterEach
    void clearContext() {
        SecurityContext.clear();
    }

    @Test
    void aRealmIsMigratedSeededAndSetUpInOrderThenRecordedOnce() {
        RealmSetupService service = service(List.of(step("records", 20), step("defaults", 10)));

        service.ensureSetUp("acme");
        service.ensureSetUp("acme");

        assertEquals(List.of("migrate:acme", "seed:acme", "defaults:acme", "records:acme"), calls);
        assertEquals(List.of("migrations", "seeds", "defaults", "records"), receipts.steps.get("acme|demo-app|1.2.0"));
        assertTrue(service.isReady("acme"));
    }

    @Test
    void everyStepRunsAsTheSystemIdentityInTheRealmEvenAfterSeedsClearedTheContext() {
        List<String> seen = new ArrayList<>();
        RealmSetupStep step = new RealmSetupStep() {
            @Override public String name() { return "records"; }
            @Override public void setUp(String realm) {
                PrincipalContext principal = SecurityContext.getPrincipalContext().orElseThrow();
                seen.add(principal.getDefaultRealm() + "|" + principal.getUserId() + "|"
                        + String.join(",", principal.getRoles()) + "|" + principal.getDataDomain().getTenantId());
                assertTrue(SecurityContext.getResourceContext().isPresent());
            }
        };
        RealmSetupService service = service(List.of(step));
        service.seedStartupRunner = new SeedStartupRunner() {
            @Override public void applySeeds(String realm) { SecurityContext.clear(); }
        };
        PrincipalContext caller = principal("caller-realm", "caller@example.com");
        SecurityContext.setPrincipalContext(caller);

        service.ensureSetUp("acme");

        assertEquals(List.of("acme|system@system.com|system|system-tenant"), seen);
        assertSame(caller, SecurityContext.getPrincipalContext().orElseThrow(), "the caller's own context is back");
    }

    @Test
    void seedsAreWrittenWithRulesOffAndTheCallerKeepsItsRules() {
        List<Boolean> ignoring = new ArrayList<>();
        RealmSetupService service = service(List.of());
        service.seedStartupRunner = new SeedStartupRunner() {
            @Override public void applySeeds(String realm) {
                ignoring.add(SecurityContext.isIgnoringRules());
                SecurityContext.clear();
            }
        };

        service.ensureSetUp("acme");

        assertEquals(List.of(true), ignoring, "a remote policy provider has no bearer for setup's own writes");
        assertFalse(SecurityContext.isIgnoringRules(), "rules are back on for the caller");
    }

    @Test
    void aReceiptForThisVersionSkipsSetupAndOneForAnotherVersionRunsItAgain() {
        receipts.record("current", "demo-app", "1.2.0", List.of());
        receipts.record("upgraded", "demo-app", "1.1.0", List.of());
        RealmSetupService service = service(List.of());

        service.ensureSetUp("current");
        service.ensureSetUp("upgraded");

        assertEquals(List.of("migrate:upgraded", "seed:upgraded"), calls);
        assertTrue(receipts.has("upgraded", "demo-app", "1.2.0"));
    }

    @Test
    void aFailedStepNamesItselfRecordsNothingAndTheNextRequestRetries() {
        AtomicInteger attempts = new AtomicInteger();
        RealmSetupStep flaky = new RealmSetupStep() {
            @Override public String name() { return "records"; }
            @Override public void setUp(String realm) {
                if (attempts.incrementAndGet() == 1) throw new IllegalStateException("store down");
                calls.add("records:" + realm);
            }
        };
        RealmSetupService service = service(List.of(flaky));

        RealmSetupFailedException failed = assertThrows(RealmSetupFailedException.class, () -> service.ensureSetUp("acme"));
        assertEquals("records", failed.getStep());
        assertEquals("acme", failed.getRealm());
        assertFalse(receipts.has("acme", "demo-app", "1.2.0"));
        assertFalse(service.isReady("acme"));

        service.ensureSetUp("acme");

        assertTrue(receipts.has("acme", "demo-app", "1.2.0"));
        assertEquals(List.of("migrate:acme", "seed:acme", "migrate:acme", "seed:acme", "records:acme"), calls);
    }

    @Test
    void aMigrationFailureIsTheMigrationsStep() {
        RealmSetupService service = service(List.of());
        service.migrationService = new MigrationService() {
            @Override public void ensureRealmMigrated(String realm) { throw new IllegalStateException("lock held"); }
        };

        assertEquals("migrations", assertThrows(RealmSetupFailedException.class, () -> service.ensureSetUp("acme")).getStep());
    }

    @Test
    void concurrentFirstRequestsRunSetupOnceAndTheOthersWaitForIt() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        RealmSetupStep slow = new RealmSetupStep() {
            @Override public String name() { return "slow"; }
            @Override public void setUp(String realm) throws Exception {
                runs.incrementAndGet();
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
        };
        RealmSetupService service = service(List.of(slow));
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Future<?> first = pool.submit(() -> service.ensureSetUp("acme"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            List<Future<?>> waiting = new ArrayList<>();
            for (int i = 0; i < 3; i++) waiting.add(pool.submit(() -> service.ensureSetUp("acme")));
            Thread.sleep(100);
            for (Future<?> f : waiting) assertFalse(f.isDone(), "the others wait for the running setup");
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            for (Future<?> f : waiting) f.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, runs.get());
    }

    @Test
    void requestsWaitingOnAFailedSetupFailWithIt() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RealmSetupStep failing = new RealmSetupStep() {
            @Override public String name() { return "records"; }
            @Override public void setUp(String realm) throws Exception {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                throw new IllegalStateException("no");
            }
        };
        RealmSetupService service = service(List.of(failing));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> service.ensureSetUp("acme"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Future<?> waiter = pool.submit(() -> service.ensureSetUp("acme"));
            Thread.sleep(100);
            release.countDown();
            var e1 = assertThrows(java.util.concurrent.ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
            var e2 = assertThrows(java.util.concurrent.ExecutionException.class, () -> waiter.get(5, TimeUnit.SECONDS));
            assertEquals("records", ((RealmSetupFailedException) e1.getCause()).getStep());
            assertEquals("records", ((RealmSetupFailedException) e2.getCause()).getStep());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theTriggeringRequestKeepsItsSecurityContext() {
        PrincipalContext caller = new PrincipalContext.Builder().withDefaultRealm("acme").withUserId("someone@acme.com")
                .withRoles(new String[]{"user"}).withScope("AUTHENTICATED").withDataDomain(
                        new com.e2eq.framework.model.persistent.base.DataDomain("acme.com", "0", "acme", 0, "someone@acme.com"))
                .build();
        SecurityContext.setPrincipalContext(caller);
        RealmSetupService service = service(List.of(new RealmSetupStep() {
            @Override public String name() { return "clears"; }
            @Override public void setUp(String realm) { SecurityContext.clear(); }
        }));

        service.ensureSetUp("acme");

        assertSame(caller, SecurityContext.getPrincipalContext().orElseThrow());
    }

    @Test
    void startupSetsUpDeclaredRealmsButNeverTheSystemRealmOrAPatternAndAFailureDoesNotStopIt() {
        RealmSetupService service = service(List.of(new RealmSetupStep() {
            @Override public String name() { return "records"; }
            @Override public void setUp(String realm) {
                if (realm.equals("broken")) throw new IllegalStateException("no");
            }
        }));
        RealmSetupStartup startup = new RealmSetupStartup();
        startup.realmSetup = service;
        startup.envConfigUtils = new EnvConfigUtils() {
            @Override public String getSystemRealm() { return "system-com"; }
        };
        startup.registrationRealms = Optional.of(List.of("broken", "acme", "system-com", "demo-*", " acme "));

        startup.afterStartupReport(true);

        assertTrue(service.isReady("acme"));
        assertFalse(service.isReady("broken"));
        assertFalse(calls.contains("migrate:system-com"));
        assertFalse(calls.stream().anyMatch(c -> c.contains("*")));
    }

    @Test
    void theRealmSetupListWinsOverTheRegistrationRealms() {
        RealmSetupStartup startup = new RealmSetupStartup();
        startup.realms = Optional.of(List.of("only-this"));
        startup.registrationRealms = Optional.of(List.of("not-this"));

        assertEquals(List.of("only-this"), startup.declaredRealms());
    }

    // ------------------------------------------------------------------ fixtures

    private RealmSetupService service(List<RealmSetupStep> steps) {
        RealmSetupService service = new RealmSetupService() {
            @Override List<RealmSetupStep> orderedSteps() {
                return steps.stream().sorted(java.util.Comparator.comparingInt(RealmSetupStep::order)).toList();
            }
        };
        service.migrationService = new MigrationService() {
            @Override public void ensureRealmMigrated(String realm) { calls.add("migrate:" + realm); }
        };
        service.seedStartupRunner = new SeedStartupRunner() {
            @Override public void applySeeds(String realm) { calls.add("seed:" + realm); }
        };
        service.receipts = receipts;
        service.securityUtils = new com.e2eq.framework.util.SecurityUtils() {
            @Override public PrincipalContext getSystemPrincipalContext() { return principal("system-com", "system@system.com"); }
            @Override public com.e2eq.framework.model.securityrules.ResourceContext getSystemSecurityResourceContext() {
                return new com.e2eq.framework.model.securityrules.ResourceContext.Builder()
                        .withArea("security").withFunctionalDomain("*").withAction("*").build();
            }
        };
        service.registrationApplicationId = Optional.of("demo-app");
        service.applicationVersion = "1.2.0";
        service.waitSeconds = 5;
        return service;
    }

    private static PrincipalContext principal(String realm, String userId) {
        boolean system = userId.startsWith("system@");
        com.e2eq.framework.model.persistent.base.DataDomain domain = new com.e2eq.framework.model.persistent.base.DataDomain();
        domain.setOrgRefName("org");
        domain.setAccountNum("acct");
        domain.setTenantId(system ? "system-tenant" : realm);
        domain.setOwnerId(userId);
        return new PrincipalContext.Builder().withDefaultRealm(realm).withDataDomain(domain).withUserId(userId)
                .withRoles(new String[]{system ? "system" : "user"}).withScope("AUTHENTICATED").build();
    }

    private RealmSetupStep step(String name, int order) {
        return new RealmSetupStep() {
            @Override public String name() { return name; }
            @Override public int order() { return order; }
            @Override public void setUp(String realm) { calls.add(name + ":" + realm); }
        };
    }

    static final class InMemoryReceipts implements RealmSetupReceipts {
        final Map<String, List<String>> steps = new HashMap<>();
        final Map<String, String> versions = new HashMap<>();

        @Override public synchronized boolean has(String realm, String applicationId, String version) {
            return version.equals(versions.get(realm + "|" + applicationId));
        }

        @Override public synchronized void record(String realm, String applicationId, String version, List<String> done) {
            versions.put(realm + "|" + applicationId, version);
            steps.put(realm + "|" + applicationId + "|" + version, done);
        }
    }
}
