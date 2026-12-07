package com.e2eq.framework.realmsetup;

import com.e2eq.framework.model.persistent.migration.base.MigrationService;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.service.seed.SeedStartupRunner;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sets a realm up for this application: its migrations, then its seed packs, then every
 * {@link RealmSetupStep}, and records a receipt for the application version. Decision O1 of the
 * auth-system-decoupling plan: the application does this itself, on startup for its declared
 * realms and on the first signed-in request into any other admitted realm, instead of another
 * service calling it back.
 *
 * <p>Once per realm and version in a process. Concurrent first requests for the same realm run it
 * once; the others wait for that run (up to {@code quantum.realm-setup.wait-seconds}) and share
 * its result. A failure records nothing, so the next request runs every step again.</p>
 */
@ApplicationScoped
public class RealmSetupService implements RequestRealmSetup {

    static final String STEP_MIGRATIONS = "migrations";
    static final String STEP_SEEDS = "seeds";
    static final String STEP_RECEIPT = "receipt";
    static final String STEP_WAIT = "wait";

    @Inject
    MigrationService migrationService;

    @Inject
    SeedStartupRunner seedStartupRunner;

    @Inject
    RealmSetupReceipts receipts;

    @Inject
    com.e2eq.framework.util.SecurityUtils securityUtils;

    @Inject
    Instance<RealmSetupStep> stepBeans;

    @ConfigProperty(name = "quantum.application-registration.application-id")
    Optional<String> registrationApplicationId = Optional.empty();

    @ConfigProperty(name = "quarkus.application.name", defaultValue = "application")
    String applicationName = "application";

    @ConfigProperty(name = "quantum.realm-setup.version")
    Optional<String> setupVersion = Optional.empty();

    @ConfigProperty(name = "quarkus.application.version", defaultValue = "0")
    String applicationVersion = "0";

    @ConfigProperty(name = "quantum.realm-setup.wait-seconds", defaultValue = "120")
    long waitSeconds = 120;

    private final Set<String> ready = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, CompletableFuture<Void>> running = new ConcurrentHashMap<>();

    @Override
    public void ensureSetUp(String realm) {
        if (ready.contains(realm)) {
            return;
        }
        CompletableFuture<Void> mine = new CompletableFuture<>();
        CompletableFuture<Void> theirs = running.putIfAbsent(realm, mine);
        if (theirs != null) {
            await(realm, theirs);
            return;
        }
        try {
            String applicationId = applicationId();
            String version = version();
            if (!receipts.has(realm, applicationId, version)) {
                setUp(realm, applicationId, version);
            }
            ready.add(realm);
            mine.complete(null);
        } catch (RealmSetupFailedException e) {
            mine.completeExceptionally(e);
            throw e;
        } catch (RuntimeException e) {
            RealmSetupFailedException failure = new RealmSetupFailedException(realm, STEP_RECEIPT, e.getMessage(), e);
            mine.completeExceptionally(failure);
            throw failure;
        } finally {
            running.remove(realm, mine);
        }
    }

    /** Whether this process has set {@code realm} up (or found its receipt) for the current version. */
    public boolean isReady(String realm) {
        return ready.contains(realm);
    }

    private void setUp(String realm, String applicationId, String version) {
        Log.infof("Realm setup: setting realm %s up for %s %s", realm, applicationId, version);
        // Migrations and seeds set (and clear) their own security contexts; the request that
        // triggered setup keeps its own.
        Optional<PrincipalContext> principal = SecurityContext.getPrincipalContext();
        Optional<ResourceContext> resource = SecurityContext.getResourceContext();
        List<String> done = new ArrayList<>();
        try {
            run(realm, STEP_MIGRATIONS, () -> migrationService.ensureRealmMigrated(realm));
            done.add(STEP_MIGRATIONS);
            // Seeds are the application's own packaged records, written with rules off like migrations and the
            // steps below. With rules on, every seeded write asks the policy provider about field policy; a
            // remote provider (Quantum Auth) needs a caller's bearer for that, which startup does not have and
            // a request carries only for its caller, who need not be allowed to write the realm's seeds.
            run(realm, STEP_SEEDS, () -> {
                try (com.e2eq.framework.model.securityrules.SecurityCallScope.Scope privileged =
                             com.e2eq.framework.model.securityrules.SecurityCallScope.openIgnoringRules()) {
                    seedStartupRunner.applySeeds(realm);
                }
            });
            done.add(STEP_SEEDS);
            for (RealmSetupStep step : orderedSteps()) {
                // Seeds clear the security context they set; every step runs in its own, scoped to the realm.
                run(realm, step.name(), () -> {
                    try (com.e2eq.framework.model.securityrules.SecurityCallScope.Scope context =
                                 com.e2eq.framework.model.securityrules.SecurityCallScope.open(
                                         stepPrincipal(realm), securityUtils.getSystemSecurityResourceContext());
                         com.e2eq.framework.model.securityrules.SecurityCallScope.Scope privileged =
                                 com.e2eq.framework.model.securityrules.SecurityCallScope.openIgnoringRules()) {
                        step.setUp(realm);
                    }
                });
                done.add(step.name());
            }
            run(realm, STEP_RECEIPT, () -> receipts.record(realm, applicationId, version, List.copyOf(done)));
            Log.infof("Realm setup: realm %s is set up for %s %s (%s)", realm, applicationId, version, done);
        } finally {
            SecurityContext.clear();
            principal.ifPresent(SecurityContext::setPrincipalContext);
            resource.ifPresent(SecurityContext::setResourceContext);
        }
    }

    /**
     * Who an application's {@link RealmSetupStep} runs as: this service's system identity (its user, roles and
     * data domain), in {@code realm}, the same at startup and on a request, whoever's request triggered setup.
     * Governed repositories therefore read and write {@code realm}, stamped with that identity. A step that
     * writes records for one tenant opens its own narrower context.
     *
     * <p>Steps run with rules off, as {@link MigrationService} runs a realm's migrations: a realm being set up
     * holds no policies yet, and setup is the application's own privileged work, not a caller's request. It is
     * started only by this service's startup configuration or, on a request, after SecurityFilter authorized the
     * caller for the realm ({@code RealmSetupRequestFilter}); no caller input reaches a step but the realm name.</p>
     */
    PrincipalContext stepPrincipal(String realm) {
        PrincipalContext system = securityUtils.getSystemPrincipalContext();
        return new PrincipalContext.Builder()
                .withDefaultRealm(realm)
                .withDataDomain(system.getDataDomain())
                .withUserId(system.getUserId())
                .withRoles(system.getRoles())
                .withScope("systemGenerated")
                .build();
    }

    List<RealmSetupStep> orderedSteps() {
        if (stepBeans == null) {
            return List.of();
        }
        return stepBeans.stream().sorted(Comparator.comparingInt(RealmSetupStep::order)).toList();
    }

    private static void run(String realm, String step, Work work) {
        try {
            work.run();
        } catch (RealmSetupFailedException e) {
            throw e;
        } catch (Exception e) {
            throw new RealmSetupFailedException(realm, step, step + " failed: " + e.getMessage(), e);
        }
    }

    private void await(String realm, CompletableFuture<Void> theirs) {
        try {
            theirs.get(waitSeconds, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RealmSetupFailedException failure) {
                throw new RealmSetupFailedException(realm, failure.getStep(), failure.getMessage(), failure);
            }
            throw new RealmSetupFailedException(realm, STEP_WAIT, String.valueOf(e.getCause()), e.getCause());
        } catch (TimeoutException e) {
            throw new RealmSetupFailedException(realm, STEP_WAIT,
                    "setup still running after " + waitSeconds + "s", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RealmSetupFailedException(realm, STEP_WAIT, "interrupted waiting for setup", e);
        }
    }

    String applicationId() {
        return registrationApplicationId.map(String::trim).filter(v -> !v.isEmpty()).orElse(applicationName);
    }

    String version() {
        return setupVersion.map(String::trim).filter(v -> !v.isEmpty()).orElse(applicationVersion);
    }

    @FunctionalInterface
    private interface Work {
        void run() throws Exception;
    }
}
