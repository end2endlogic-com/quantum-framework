package com.e2eq.framework.service.startup;

import com.e2eq.framework.model.persistent.migration.base.MigrationService;
import com.e2eq.framework.service.seed.PendingSeedsStartupLogger;
import com.e2eq.framework.service.seed.SeedStartupRunner;
import com.e2eq.framework.system.config.QuantumModeConfig;
import com.e2eq.framework.system.realm.RealmApplicationGuard;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Configured with another application's realm, startup migrates, seeds and sets up nothing: no hook runs. */
class FrameworkStartupCoordinatorRealmGuardTest {

    @SuppressWarnings("unchecked")
    private static FrameworkStartupCoordinator coordinator(boolean refuses, FrameworkStartupHook hook) {
        FrameworkStartupCoordinator c = new FrameworkStartupCoordinator();
        c.quantumModeConfig = mock(QuantumModeConfig.class);
        when(c.quantumModeConfig.isEmbedded()).thenReturn(true);
        c.migrationService = mock(MigrationService.class);
        c.seedStartupRunner = mock(SeedStartupRunner.class);
        c.pendingSeedsStartupLogger = mock(PendingSeedsStartupLogger.class);
        c.hooks = mock(Instance.class);
        when(c.hooks.stream()).thenReturn(Stream.of(hook));
        RealmApplicationGuard guard = mock(RealmApplicationGuard.class);
        when(guard.refuses()).thenReturn(refuses);
        when(guard.verdict()).thenReturn(new RealmApplicationGuard.Verdict(RealmApplicationGuard.State.MISMATCH,
                "helixor-code-D1", "doc-audit", "helixor-code", null));
        c.realmApplicationGuard = mock(Instance.class);
        when(c.realmApplicationGuard.isResolvable()).thenReturn(true);
        when(c.realmApplicationGuard.get()).thenReturn(guard);
        return c;
    }

    @Test
    void aForeignRealmIsNeitherMigratedNorSeeded() {
        FrameworkStartupHook hook = mock(FrameworkStartupHook.class);
        FrameworkStartupCoordinator c = coordinator(true, hook);
        c.onStart(null);
        verify(c.migrationService, never()).initializeStartupRealms(anyBoolean());
        verify(c.seedStartupRunner, never()).onStart();
        verify(hook, never()).afterMigration(anyBoolean());
        verify(hook, never()).afterSeeds(anyBoolean());
        verify(hook, never()).afterStartupReport(anyBoolean());
        verify(c.pendingSeedsStartupLogger, never()).onStart();
    }

    @Test
    void anOwnedRealmStartsAsBefore() {
        FrameworkStartupHook hook = mock(FrameworkStartupHook.class);
        FrameworkStartupCoordinator c = coordinator(false, hook);
        c.onStart(null);
        verify(c.migrationService).initializeStartupRealms(true);
        verify(c.seedStartupRunner).onStart();
        verify(hook).afterMigration(true);
        verify(hook).afterSeeds(true);
        verify(hook).afterStartupReport(true);
        verify(c.pendingSeedsStartupLogger).onStart();
    }
}
