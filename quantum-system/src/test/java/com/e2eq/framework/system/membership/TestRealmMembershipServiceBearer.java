package com.e2eq.framework.system.membership;

import com.e2eq.framework.system.config.QuantumModeConfig;
import com.e2eq.framework.system.remote.DirectoryCallerToken;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Optional;

class TestRealmMembershipServiceBearer {

    @Test
    void requestBearerPrefersTheAuthenticatedCaller() {
        RealmMembershipService service = new RealmMembershipService();
        service.quantumModeConfig = withToken(Optional.of("service-token"));

        Assertions.assertEquals(Optional.of("caller-token"),
            DirectoryCallerToken.callingAs("caller-token", service::requestBearerToken));
    }

    @Test
    void requestBearerUsesConfiguredServiceIdentityOutsideARequest() {
        RealmMembershipService service = new RealmMembershipService();
        service.quantumModeConfig = withToken(Optional.of("service-token"));

        Assertions.assertEquals(Optional.of("service-token"), service.requestBearerToken());
    }

    @Test
    void requestBearerRemainsEmptyWithoutCallerOrServiceIdentity() {
        RealmMembershipService service = new RealmMembershipService();
        service.quantumModeConfig = withToken(Optional.empty());

        Assertions.assertEquals(Optional.empty(),
            DirectoryCallerToken.callingAs("  ", service::requestBearerToken));
    }

    private static QuantumModeConfig withToken(Optional<String> token) {
        return QuantumModeConfig.of("remote", Optional.of("http://directory.test"),
            Optional.empty(), Optional.empty(), token);
    }
}
