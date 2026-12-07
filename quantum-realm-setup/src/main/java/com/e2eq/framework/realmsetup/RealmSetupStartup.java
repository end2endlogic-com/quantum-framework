package com.e2eq.framework.realmsetup;

import com.e2eq.framework.service.startup.FrameworkStartupHook;
import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.List;
import java.util.Optional;

/**
 * At startup, sets up the realms the application declares ({@code quantum.realm-setup.realms},
 * else {@code quantum.application-registration.realms}), after the framework's own migrations and
 * seeds. A realm that fails is logged and left without a receipt: the application still starts,
 * and the first request into that realm retries setup (or answers {@code REALM_SETUP_FAILED}).
 */
@ApplicationScoped
public class RealmSetupStartup implements FrameworkStartupHook {

    @Inject
    RealmSetupService realmSetup;

    @Inject
    EnvConfigUtils envConfigUtils;

    @ConfigProperty(name = "quantum.realm-setup.realms")
    Optional<List<String>> realms = Optional.empty();

    @ConfigProperty(name = "quantum.application-registration.realms")
    Optional<List<String>> registrationRealms = Optional.empty();

    @Override
    public int order() {
        return 1000;
    }

    @Override
    public void afterStartupReport(boolean embedded) {
        for (String realm : declaredRealms()) {
            try {
                realmSetup.ensureSetUp(realm);
            } catch (RealmSetupFailedException e) {
                Log.warnf(e, "Realm setup: realm %s failed at step %s at startup; its first request retries",
                        realm, e.getStep());
            }
        }
    }

    List<String> declaredRealms() {
        String system = envConfigUtils == null ? null : envConfigUtils.getSystemRealm();
        return realms.or(() -> registrationRealms).orElse(List.of()).stream()
                .map(String::trim)
                .filter(r -> !r.isEmpty() && !r.contains("*") && !r.equals(system))
                .distinct()
                .toList();
    }
}
