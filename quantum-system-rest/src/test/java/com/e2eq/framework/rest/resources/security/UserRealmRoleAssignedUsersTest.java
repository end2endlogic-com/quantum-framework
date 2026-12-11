package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.security.UserRealmRole;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UserRealmRoleAssignedUsersTest {

    @Test
    void keepsActiveAssignmentsTheAdmissionRuleAdmitsInOrder() {
        UserRealmRole granted = assignment("mingardia", "helixor-code-P1", UserRealmRole.STATUS_ACTIVE);
        UserRealmRole refused = assignment("pat", "helixor-code-P1", UserRealmRole.STATUS_ACTIVE);
        UserRealmRole legacy = assignment("sam", "helixor-code-P1", null);
        Set<String> admitted = Set.of("mingardia", "sam");

        List<UserRealmRole> listed = UserRealmRoleResource.assignmentsAdmittedTo(
                List.of(granted, refused, legacy), assignment -> admitted.contains(assignment.getUserId()));

        assertEquals(List.of("mingardia", "sam"), listed.stream().map(UserRealmRole::getUserId).toList());
    }

    @Test
    void invitedOrSuspendedAssignmentsAreNeverAskedAbout() {
        List<String> asked = new ArrayList<>();
        UserRealmRole invited = assignment("lee", "helixor-code-P1", "INVITED");
        UserRealmRole suspended = assignment("kim", "helixor-code-P1", UserRealmRole.STATUS_SUSPENDED);

        List<UserRealmRole> listed = UserRealmRoleResource.assignmentsAdmittedTo(
                List.of(invited, suspended), assignment -> asked.add(assignment.getUserId()));

        assertTrue(listed.isEmpty());
        assertTrue(asked.isEmpty());
    }

    @Test
    void anAssignmentWithoutUserOrRealmIsSkipped() {
        assertTrue(UserRealmRoleResource.assignmentsAdmittedTo(
                List.of(assignment(null, "helixor-code-P1", UserRealmRole.STATUS_ACTIVE),
                        assignment("pat", null, UserRealmRole.STATUS_ACTIVE)),
                assignment -> true).isEmpty());
    }

    private static UserRealmRole assignment(String userId, String realm, String status) {
        UserRealmRole role = new UserRealmRole();
        role.setUserId(userId);
        role.setRealmRefName(realm);
        role.setStatus(status);
        return role;
    }
}
