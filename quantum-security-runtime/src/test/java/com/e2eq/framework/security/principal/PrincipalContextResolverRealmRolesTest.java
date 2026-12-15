package com.e2eq.framework.security.principal;

import com.e2eq.framework.model.security.UserRealmRole;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PrincipalContextResolverRealmRolesTest {
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void activeTargetMembershipReplacesHomeRoles(boolean delegated) {
        PrincipalFixture world = new PrincipalFixture();
        var resolver = world.resolver();
        var before = resolver.resolve(world.identity("alice@acme").build()).context();
        var after = resolver.applyRealmOverride(before, "acme-D2", delegated);
        assertEquals(delegated ? Set.of("d2-user") : Set.of("user", "d2-user"), Set.of(after.getRoles()));
        assertEquals(before.getDataDomain(), after.getOriginalDataDomain());
        assertEquals("acme-two", after.getDataDomain().getTenantId());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void absentAndInactiveMembershipPreserveIncomingRoles(boolean delegated) {
        PrincipalFixture world = new PrincipalFixture();
        var resolver = world.resolver();
        var before = resolver.resolve(world.identity("alice@acme").build()).context();
        var assignment = world.assignments.get("alice@acme|acme-D2");
        for (String status : List.of(UserRealmRole.STATUS_INVITED, UserRealmRole.STATUS_SUSPENDED)) {
            assignment.setStatus(status);
            assertArrayEquals(before.getRoles(), resolver.applyRealmOverride(before, "acme-D2", delegated).getRoles());
        }
        world.assignments.remove("alice@acme|acme-D2");
        assertArrayEquals(before.getRoles(), resolver.applyRealmOverride(before, "acme-D2", delegated).getRoles());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void emptyActiveMembershipCannotRetainHomeAuthority(boolean delegated) {
        PrincipalFixture world = new PrincipalFixture();
        var resolver = world.resolver();
        var before = resolver.resolve(world.identity("alice@acme").build()).context();
        world.assignments.get("alice@acme|acme-D2").setRoles(List.of());
        var after = resolver.applyRealmOverride(before, "acme-D2", delegated);
        assertFalse(List.of(after.getRoles()).contains("d1-user"));
        if (delegated) assertArrayEquals(new String[]{"ANONYMOUS"}, after.getRoles());
    }
}
