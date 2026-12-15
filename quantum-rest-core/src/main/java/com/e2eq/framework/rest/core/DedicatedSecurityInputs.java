package com.e2eq.framework.rest.core;

import com.e2eq.framework.model.security.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.commons.lang3.tuple.Pair;
import java.lang.reflect.Array;
import java.util.Collection;
import java.util.Map;
import java.util.Set;

/** Fixed-value REST input validation, never an authorization decision or repository invariant. */
public final class DedicatedSecurityInputs {
    private DedicatedSecurityInputs() {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ACCESS = Set.of("realmRegEx", "authorizedRealms", "superUser", "superuser",
            "impersonateFilterScript", "impersonateFilterScriptParams", "authorizedImpersonateIds", "area2RealmOverrides");

    public static void validate(Object model) {
        if (model instanceof UserRealmRole value) roles(value.getRoles());
        if (model instanceof UserAppRole value) roles(value.getRoles());
        if (model instanceof UserGroup value) roles(value.getRoles(), true);
        if (model instanceof AccessInvite value) roles(value.getGrantedRoles());
        if (model instanceof CredentialUserIdPassword value) {
            roles(value.getRoles());
            access(value.getRealmRegEx()); access(value.getAuthorizedRealms()); access(value.getSuperUser());
            access(value.getImpersonateFilterScript()); access(value.getImpersonateFilterScriptParams());
            access(value.getAuthorizedImpersonateIds()); access(value.getArea2RealmOverrides());
        }
    }

    public static void roles(Object value) {
        roles(value, false);
    }

    private static void roles(Object value, boolean group) {
        if (value == null) return;
        if (value instanceof Collection<?> values) { values.forEach(role -> roles(role, group)); return; }
        if (value.getClass().isArray()) {
            for (int i = 0; i < Array.getLength(value); i++) roles(Array.get(value, i), group);
            return;
        }
        if (value instanceof JsonNode node) {
            if (node.isArray()) node.forEach(role -> roles(role, group));
            else if (node.isTextual()) roles(node.asText(), group);
            return;
        }
        if (value instanceof String role) {
            if ("system".equalsIgnoreCase(role.trim()) || (!group && "admin".equalsIgnoreCase(role.trim()))) {
                String protectedRole = role.trim().toLowerCase(java.util.Locale.ROOT);
                fail("PROTECTED_ROLE_DEDICATED_ENDPOINT", "Use PUT /security/" + protectedRole
                    + "-role to grant or revoke " + protectedRole + " on a membership.");
            }
            // Field-pair values are strings; structured arrays must receive the same check as JSON bodies.
            if (role.trim().startsWith("[")) {
                JsonNode node;
                try { node = JSON.readTree(role); }
                catch (java.io.IOException invalid) { throw new BadRequestException("Invalid roles array", invalid); }
                roles(node, group);
            }
        }
    }

    @SafeVarargs
    public static void pairs(Class<?> type, Pair<String, Object>... pairs) {
        if (pairs == null || type == null) return;
        boolean grant = UserRealmRole.class.isAssignableFrom(type) || UserAppRole.class.isAssignableFrom(type)
                || UserGroup.class.isAssignableFrom(type) || CredentialUserIdPassword.class.isAssignableFrom(type);
        for (Pair<String, Object> pair : pairs) {
            if (pair == null || pair.getKey() == null) continue;
            String root = pair.getKey().split("[.\\[]", 2)[0];
            if ((grant && "roles".equals(root)) || (AccessInvite.class.isAssignableFrom(type) && "grantedRoles".equals(root)))
                roles(pair.getValue(), UserGroup.class.isAssignableFrom(type));
            if (CredentialUserIdPassword.class.isAssignableFrom(type) && ACCESS.contains(root)) {
                Object value = pair.getValue();
                if (("superUser".equals(root) || "superuser".equals(root)) && "false".equals(value)) value = false;
                access(value);
            }
        }
    }

    private static void access(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) return;
        if (value instanceof String s && s.isBlank()) return;
        if (value instanceof Collection<?> c && c.isEmpty()) return;
        if (value instanceof Map<?, ?> m && m.isEmpty()) return;
        fail("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT", "Use PUT /security/credential-access to set or clear cross-realm credential access.");
    }

    /** Distinguishes the public fixed-input error envelope from generic malformed requests. */
    public static final class Rejected extends BadRequestException {
        private Rejected(String code, String message) {
            super(message, Response.status(400).type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("code", code, "status", 400, "statusMessage", code, "message", message)).build());
        }
    }

    private static void fail(String code, String message) {
        throw new Rejected(code, message);
    }
}
