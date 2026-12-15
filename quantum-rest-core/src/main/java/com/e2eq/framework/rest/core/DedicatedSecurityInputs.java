package com.e2eq.framework.rest.core;

import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.persistent.base.UnversionedBaseModel;
import com.e2eq.framework.model.persistent.morphia.BaseMorphiaRepo;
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

/** REST security-input validation against stored grants; repository policy still governs the write. */
public final class DedicatedSecurityInputs {
    private DedicatedSecurityInputs() {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ACCESS = Set.of("realmRegEx", "authorizedRealms", "superUser", "superuser",
            "impersonateFilterScript", "impersonateFilterScriptParams", "authorizedImpersonateIds", "area2RealmOverrides");

    public static void validate(Object model) {
        validate(model, null);
    }

    public static <T extends UnversionedBaseModel> void validate(BaseMorphiaRepo<T> repo, String realm, T model) {
        validate(model, stored(repo, realm, model));
    }

    /** Use the same governed repository and realm as the write; an id always takes precedence. */
    public static <T extends UnversionedBaseModel> T stored(BaseMorphiaRepo<T> repo, String realm, T model) {
        if (model == null || !grantType(model.getClass())) return null;
        if (model.getId() != null)
            return (realm == null ? repo.findById(model.getId()) : repo.findById(model.getId(), realm)).orElse(null);
        // An invite without an id is always new.
        if (model instanceof AccessInvite) return null;
        if (model.getRefName() != null && !model.getRefName().isBlank()) {
            T found = (realm == null ? repo.findByRefName(model.getRefName()) : repo.findByRefName(model.getRefName(), realm)).orElse(null);
            // A row found by refName is the compared row only when it is the same grant; the write then
            // updates that row (its id carries over) instead of inserting a second one beside it.
            if (found == null || !sameGrant(model, found)) return null;
            // Carry the id over only when the body names the grant in full; a partial row (a CSV
            // column subset) is compared but left as the caller sent it.
            if (namesGrant(model)) model.setId(found.getId());
            return found;
        }
        return null;
    }

    private static boolean sameGrant(Object model, Object found) {
        if (model instanceof UserRealmRole m && found instanceof UserRealmRole f)
            return same(m.getUserId(), f.getUserId()) && same(m.getRealmRefName(), f.getRealmRefName());
        if (model instanceof UserAppRole m && found instanceof UserAppRole f)
            return same(m.getUserId(), f.getUserId()) && same(m.getApplicationId(), f.getApplicationId())
                    && same(m.getRealmRefName(), f.getRealmRefName());
        if (model instanceof CredentialUserIdPassword m && found instanceof CredentialUserIdPassword f)
            return same(m.getUserId(), f.getUserId());
        if (model instanceof UserGroup m && found instanceof UserGroup f)
            return same(m.getRefName(), f.getRefName()) && same(m.getApplicationId(), f.getApplicationId());
        return false;
    }

    /** A field the body leaves out cannot point the write at another grant; a different value can. */
    private static boolean same(String proposed, String stored) {
        return proposed == null || proposed.isBlank() || proposed.equalsIgnoreCase(stored);
    }

    private static boolean namesGrant(Object model) {
        if (model instanceof UserRealmRole m) return present(m.getUserId()) && present(m.getRealmRefName());
        if (model instanceof UserAppRole m) return present(m.getUserId());
        if (model instanceof CredentialUserIdPassword m) return present(m.getUserId());
        return model instanceof UserGroup;
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }

    public static void validate(Object model, Object stored) {
        roles(roleValues(model), roleValues(stored), model instanceof UserGroup);
        if (model instanceof UserRealmRole value) {
            tenantScope(stored instanceof UserRealmRole row ? row : null,
                    value.getAuthorizedTenantIds(), value.getAuthorizedTenantRegEx());
        }
        if (model instanceof CredentialUserIdPassword value) {
            access(value.getRealmRegEx()); access(value.getAuthorizedRealms()); access(value.getSuperUser());
            access(value.getImpersonateFilterScript()); access(value.getImpersonateFilterScriptParams());
            access(value.getAuthorizedImpersonateIds()); access(value.getArea2RealmOverrides());
        }
    }

    /** Compare before mutation; unchanged legacy scope may round-trip through a general write. */
    public static void tenantScope(UserRealmRole stored, Collection<String> tenants, String regex) {
        var previous = stored == null ? null : stored.getAuthorizedTenantIds();
        String previousRegex = stored == null ? null : stored.getAuthorizedTenantRegEx();
        var requested = tenants == null ? java.util.Set.<String>of() : new java.util.HashSet<>(tenants);
        var old = previous == null ? java.util.Set.<String>of() : new java.util.HashSet<>(previous);
        if (old.equals(requested) && java.util.Objects.equals(previousRegex, regex)) return;
        var caller = com.e2eq.framework.model.securityrules.SecurityContext.getPrincipalContext().orElse(null);
        if (caller != null && caller.getRoles() != null
                && java.util.Arrays.stream(caller.getRoles()).anyMatch("system"::equalsIgnoreCase)) return;
        String tenant = caller == null || caller.getDataDomain() == null ? null : caller.getDataDomain().getTenantId();
        if (tenant == null || tenant.isBlank() || "*".equals(tenant)
                || (stored != null && (stored.getDataDomain() == null
                    || !tenant.equals(stored.getDataDomain().getTenantId())))
                || (!java.util.Objects.equals(previousRegex, regex) && regex != null && !regex.isBlank())
                || (!old.equals(requested) && requested.stream().anyMatch(value -> !tenant.equals(value)))) {
            fail("TENANT_SCOPE_DEDICATED_ENDPOINT", "Use the system /control path to assign cross-tenant membership scope.");
        }
    }

    private static Object roleValues(Object model) {
        if (model instanceof UserRealmRole value) return value.getRoles();
        if (model instanceof UserAppRole value) return value.getRoles();
        if (model instanceof UserGroup value) return value.getRoles();
        if (model instanceof AccessInvite value) return value.getGrantedRoles();
        if (model instanceof CredentialUserIdPassword value) return value.getRoles();
        return null;
    }

    private static boolean grantType(Class<?> type) {
        return UserRealmRole.class.isAssignableFrom(type) || UserAppRole.class.isAssignableFrom(type)
                || UserGroup.class.isAssignableFrom(type) || CredentialUserIdPassword.class.isAssignableFrom(type)
                || AccessInvite.class.isAssignableFrom(type);
    }

    public static void roles(Object value) { roles(value, null, false); }

    private static void roles(Object value, Object stored, boolean group) {
        var proposed = roleList(value);
        var previous = roleList(stored);
        for (String role : group ? java.util.List.of("system", "superuser") : java.util.List.of("system", "admin", "superuser")) {
            if (proposed.contains(role) != previous.contains(role))
                fail("PROTECTED_ROLE_DEDICATED_ENDPOINT", "Use PUT /security/" + role
                        + "-role to grant or revoke " + role + " on a membership.");
        }
    }

    private static java.util.List<String> roleList(Object value) {
        var result = new java.util.ArrayList<String>();
        if (value == null) return result;
        if (value instanceof Collection<?> values) values.forEach(v -> result.addAll(roleList(v)));
        else if (value.getClass().isArray()) {
            for (int i = 0; i < Array.getLength(value); i++) result.addAll(roleList(Array.get(value, i)));
        } else if (value instanceof JsonNode node) {
            if (node.isArray()) node.forEach(v -> result.addAll(roleList(v)));
            else if (node.isTextual()) result.addAll(roleList(node.asText()));
        } else if (value instanceof String role) {
            if (role.trim().startsWith("[")) {
                try { result.addAll(roleList(JSON.readTree(role))); }
                catch (java.io.IOException invalid) { throw new BadRequestException("Invalid roles array", invalid); }
            } else result.add(role.trim().toLowerCase(java.util.Locale.ROOT));
        }
        return result;
    }

    @SafeVarargs
    public static boolean needsStoredPairs(Class<?> type, Pair<String, Object>... pairs) {
        if (type == null || !grantType(type) || pairs == null) return false;
        for (var pair : pairs) {
            if (pair != null && pair.getKey() != null) {
                String root = pair.getKey().split("[.\\[]", 2)[0];
                if (UserRealmRole.class.isAssignableFrom(type) && (root.equals("authorizedTenantIds") || root.equals("authorizedTenantRegEx"))) return true;
                if (root.equals(AccessInvite.class.isAssignableFrom(type) ? "grantedRoles" : "roles")) return true;
            }
        }
        return false;
    }

    @SafeVarargs
    public static void pairs(Class<?> type, Pair<String, Object>... pairs) {
        pairs(type, null, pairs);
    }

    @SafeVarargs
    public static void pairs(Class<?> type, Object stored, Pair<String, Object>... pairs) {
        if (pairs == null || type == null) return;
        var proposed = roleList(roleValues(stored));
        boolean rolesChanged = false;
        UserRealmRole membership = stored instanceof UserRealmRole row ? row : null;
        java.util.List<String> tenants = new java.util.ArrayList<>(membership == null || membership.getAuthorizedTenantIds() == null
                ? java.util.List.of() : membership.getAuthorizedTenantIds());
        String regex = membership == null ? null : membership.getAuthorizedTenantRegEx();
        boolean scopeChanged = false;
        for (Pair<String, Object> pair : pairs) {
            if (pair == null || pair.getKey() == null) continue;
            String root = pair.getKey().split("[.\\[]", 2)[0];
            if (grantType(type) && root.equals(AccessInvite.class.isAssignableFrom(type) ? "grantedRoles" : "roles")) {
                rolesChanged = true;
                if (root.equals(pair.getKey())) proposed = roleList(pair.getValue());
                else {
                    String index = pair.getKey().substring(root.length()).replace("[", "").replace("]", "").replaceFirst("^\\.", "");
                    int position;
                    try { position = Integer.parseInt(index); }
                    catch (NumberFormatException invalid) { throw new BadRequestException("Invalid roles index", invalid); }
                    var replacement = roleList(pair.getValue());
                    if (position < 0 || position > proposed.size() || replacement.size() != 1)
                        throw new BadRequestException("Invalid roles index or value");
                    if (position == proposed.size()) proposed.add(replacement.get(0));
                    else proposed.set(position, replacement.get(0));
                }
            }
            if (UserRealmRole.class.isAssignableFrom(type) && root.equals("authorizedTenantRegEx")) {
                if (!root.equals(pair.getKey())) throw new BadRequestException("Invalid tenant regex field");
                regex = pair.getValue() == null ? null : pair.getValue().toString();
                scopeChanged = true;
            }
            if (UserRealmRole.class.isAssignableFrom(type) && root.equals("authorizedTenantIds")) {
                scopeChanged = true;
                // Preserve tenant spelling: unlike roles, tenant ids are exact values.
                if (root.equals(pair.getKey())) {
                    try {
                        JsonNode values = pair.getValue() instanceof String text ? JSON.readTree(text) : JSON.valueToTree(pair.getValue());
                        tenants.clear();
                        if (values != null && !values.isNull()) {
                            if (!values.isArray()) throw new BadRequestException("Invalid tenant ids");
                            for (JsonNode value : values) {
                                if (!value.isTextual()) throw new BadRequestException("Invalid tenant id");
                                tenants.add(value.asText());
                            }
                        }
                    } catch (java.io.IOException invalid) { throw new BadRequestException("Invalid tenant ids", invalid); }
                } else {
                    String index = pair.getKey().substring(root.length()).replace("[", "").replace("]", "").replaceFirst("^\\.", "");
                    try {
                        int position = Integer.parseInt(index);
                        if (!(pair.getValue() instanceof String value) || position < 0 || position > tenants.size())
                            throw new BadRequestException("Invalid tenant index or value");
                        if (position == tenants.size()) tenants.add(value); else tenants.set(position, value);
                    } catch (NumberFormatException invalid) { throw new BadRequestException("Invalid tenant index", invalid); }
                }
            }
            if (CredentialUserIdPassword.class.isAssignableFrom(type) && ACCESS.contains(root)) {
                Object value = pair.getValue();
                if (("superUser".equals(root) || "superuser".equals(root)) && "false".equals(value)) value = false;
                access(value);
            }
        }
        if (rolesChanged) roles(proposed, roleValues(stored), UserGroup.class.isAssignableFrom(type));
        if (scopeChanged) tenantScope(membership, tenants, regex);
    }

    private static void access(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) return;
        if (value instanceof String s && s.isBlank()) return;
        if (value instanceof Collection<?> c && c.isEmpty()) return;
        if (value instanceof Map<?, ?> m && m.isEmpty()) return;
        fail("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT", "Use PUT /security/credential-access to set or clear cross-realm credential access.");
    }

    /** Distinguishes the public security-input error envelope from generic malformed requests. */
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
