package com.e2eq.framework.rest.filters;

import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.logging.Log;
import io.quarkus.security.identity.AuthenticationRequestContext;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.identity.SecurityIdentityAugmentor;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.smallrye.mutiny.Uni;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

@ApplicationScoped
public class RolesAugmentor implements SecurityIdentityAugmentor {
    @Inject
    CredentialRepo credentialRepo;

    @Inject
    EnvConfigUtils envConfigUtils;

    @Inject
    HttpHeaders httpHeaders;

    @Inject
    SessionSelectionCoordinator sessionSelection;

    // Application session (see SecurityFilter): when it moves a user token to another application
    // or realm, @RolesAllowed sees the session's roles, not the token's.
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "quantum.security.session.application-id")
    Optional<String> sessionApplicationId = Optional.empty();

    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "quantum.security.session.realm")
    Optional<String> sessionRealm = Optional.empty();

    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "quantum.auth.trust-token-claims", defaultValue = "false")
    boolean trustTokenClaims;

    @Inject
    com.e2eq.framework.model.persistent.morphia.IdentityRoleResolver identityRoleResolver;

    // quantum.auth.principal-source=remote: @RolesAllowed sees the roles Auth resolves, never the
    // token's groups. Absent (unit tests) or unset keeps the paths below.
    @Inject
    com.e2eq.framework.security.principal.RemotePrincipalSettings remotePrincipalSettings;

    @Inject
    com.e2eq.framework.api.system.SystemDirectory systemDirectory;

    @Inject
    com.e2eq.framework.system.membership.RealmMembershipService realmMembershipService;

    @Override
    public Uni<SecurityIdentity> augment(SecurityIdentity identity, AuthenticationRequestContext context) {
        return augment(identity, context, java.util.Map.of());
    }

    @Override
    public Uni<SecurityIdentity> augment(SecurityIdentity identity, AuthenticationRequestContext context,
                                         java.util.Map<String, Object> attributes) {
        if (identity.isAnonymous()) return Uni.createFrom().item(identity);
        var routing = io.quarkus.vertx.http.runtime.security.HttpSecurityUtils.getRoutingContextAttribute(attributes);
        String requestedRealm;
        if (routing != null) {
            requestedRealm = routing.request().getHeader("X-Realm");
        } else {
            try { requestedRealm = httpHeaders.getHeaderString("X-Realm"); }
            catch (ContextNotActiveException unavailable) { requestedRealm = null; }
        }
        final String realm = requestedRealm;
        // Directory calls made while building this identity carry the caller's validated token,
        // taken from the identity itself: an injected JsonWebToken would wait on this identity.
        String callerToken = identity.getPrincipal() instanceof org.eclipse.microprofile.jwt.JsonWebToken token
                ? token.getRawToken() : null;
        // Later directory calls in this request read what DirectoryCallerAugmentor recorded.
        Supplier<SecurityIdentity> work = () -> com.e2eq.framework.system.remote.DirectoryCallerToken
                .callingAs(callerToken, () -> build(identity, realm, routing));
        // Direct non-container callers historically pass null; Quarkus supplies the dispatch context.
        return context == null ? Uni.createFrom().item(work) : context.runBlocking(work);
    }

    @Inject
    com.e2eq.framework.security.principal.RequestRealmAdmission realmAdmission;

    /**
     * True when {@code realm} may reach this service's stores ({@link
     * com.e2eq.framework.security.principal.RequestRealmAdmission}: the configured system or default
     * realm, or a registered refName; never a reserved database name). Without an admission bean
     * (unit tests) only the shape and the reserved names are checked.
     *
     * @throws com.e2eq.framework.security.principal.RemotePrincipalResolutionException 503 when the
     *         directory cannot answer
     */
    boolean admittedRealm(String realm) {
        if (realmAdmission == null) {
            return com.e2eq.framework.security.principal.RealmRefNames.isRefNameShape(realm)
                    && !java.util.Set.of("admin", "local", "config").contains(realm.trim().toLowerCase(java.util.Locale.ROOT));
        }
        return realmAdmission.admitted(realm).isPresent();
    }

    /** Fails closed when the catalog cannot answer: no roles, marked so the request is answered 503. */
    private SecurityIdentity unavailable(SecurityIdentity identity) {
        return withoutTokenRoles(identity)
                .addAttribute(com.e2eq.framework.security.principal.RealmRefNames.REFUSED_REALM_ATTRIBUTE,
                        com.e2eq.framework.security.principal.RealmRefNames.CATALOG_UNAVAILABLE)
                .build();
    }

    private SecurityIdentity build(SecurityIdentity identity, String contextRealm,
                                   io.vertx.ext.web.RoutingContext routing) {
        String originalPrincipal = identity.getPrincipal().getName();

        if (remotePrincipalSettings != null && remotePrincipalSettings.remote()
                && identity.getPrincipal() instanceof org.eclipse.microprofile.jwt.JsonWebToken token) {
            return remoteIdentity(identity, token, routing);
        }
        // X-Realm names a realm; a datastore lookup takes its registered refName, never the
        // header's case (MongoDB refuses a database name differing only in case: a 500).
        try {
            contextRealm = com.e2eq.framework.security.principal.RealmRefNames.canonicalOrSame(systemDirectory, contextRealm);
        } catch (com.e2eq.framework.security.principal.RemotePrincipalResolutionException unavailable) {
            // The catalog cannot answer: the identity keeps no roles (fail closed), and SecurityFilter
            // answers the request with the typed 503 from the same lookup.
            Log.debugf("RolesAugmentor: realm catalog unavailable for %s: %s", originalPrincipal, unavailable.getMessage());
            return unavailable(identity);
        }
        // A requested realm that is not a refName's shape, or that the catalog does not register,
        // names no realm: nothing is looked up in a store for it (a store lookup would open, and
        // index, a database of that name). The identity keeps no roles and is marked, so
        // SecurityFilter refuses the request 403 REALM_NOT_AUTHORIZED.
        boolean admitted;
        try {
            admitted = contextRealm == null || contextRealm.isBlank() || admittedRealm(contextRealm);
        } catch (com.e2eq.framework.security.principal.RemotePrincipalResolutionException unavailable) {
            return unavailable(identity);
        }
        if (!admitted) {
            Log.debugf("RolesAugmentor: requested realm refused for %s (unregistered or not a refName)", originalPrincipal);
            return withoutTokenRoles(identity)
                    .addAttribute(com.e2eq.framework.security.principal.RealmRefNames.REFUSED_REALM_ATTRIBUTE, contextRealm)
                    .build();
        }

        // In an application session whose application or realm differs from the token's, the
        // session's roles replace the token's, derived exactly as SecurityFilter derives them.
        if (identity.getPrincipal() instanceof org.eclipse.microprofile.jwt.JsonWebToken v2Token
                && IdentityOnlyAccessTokens.isAccessToken(v2Token)) {
            return identityOnlyAccessIdentity(identity, v2Token, contextRealm, routing);
        }

        SessionRoles session = sessionRoles(identity, contextRealm, routing);
        java.util.Set<String> sessionRoles = session == null ? null : session.roles();
        if (sessionSelection != null && sessionSelection.enabled()) {
            contextRealm = sessionSelection.realm(routing, identity, contextRealm, configured(sessionRealm));
        }
        QuarkusSecurityIdentity.Builder builder = sessionRoles != null
                ? withoutTokenRoles(identity)
                : QuarkusSecurityIdentity.builder(identity);

        // Fallback to system realm if contextRealm is not set
        if (contextRealm == null) {
            contextRealm = envConfigUtils.getSystemRealm();
        }

        // Derive roles from the validated token's groups claim. A DELEGATED identity (a trusted
        // central-issuer token whose subject has no local credential in this realm — the standard
        // multi-app case) carries its credential's roles in the JWT `groups`, not in a local
        // record. Without this, the coarse @RolesAllowed gate can't see the roles the token grants
        // (only the RuleContext policy engine, which reads the token directly, does), so it 403s.
        // Adding them here keeps both authz layers agreeing on the same role set.
        if (sessionRoles == null
                && identity.getPrincipal() instanceof org.eclipse.microprofile.jwt.JsonWebToken token) {
            java.util.Set<String> groups = token.getGroups();
            if (groups != null && !groups.isEmpty()) {
                builder.addRoles(new HashSet<>(groups));
                Log.debugf("RolesAugmentor: added %d role(s) from token groups for %s: %s",
                        groups.size(), originalPrincipal, groups);
            }
        }

        // A delegated provider owns identity. Never consult a local credential store in this mode.
        Optional<CredentialUserIdPassword> ocred = trustTokenClaims ? Optional.empty()
                : credentialRepo.findBySubject(originalPrincipal, contextRealm, true);
        if (ocred.isPresent()) {
            CredentialUserIdPassword cred = ocred.get();
            // 1) Add roles from credential (session roles already carry the ones that apply)
            if (sessionRoles == null) {
                builder.addRoles(new HashSet<>(List.of(cred.getRoles())));
            }

            // 2) Expose preferred identity (userId) as an attribute without altering the JWT principal
            String userId = cred.getUserId();
            if (userId != null && !userId.isBlank()) {
                builder.addAttribute("userId", userId);
            }

            // 3) Preserve subjectId as an attribute/claim for downstream access
            // Also keep track of the original principal value for diagnostics
            if (cred.getSubject() != null && !cred.getSubject().isBlank()) {
                builder.addAttribute("subjectId", cred.getSubject());
                builder.addAttribute("sub", cred.getSubject());
            }
            builder.addAttribute("originalPrincipal", originalPrincipal);
        } else if (trustTokenClaims && identity.getPrincipal() instanceof org.eclipse.microprofile.jwt.JsonWebToken token) {
            String userId = claim(token, "userId");
            if (userId == null) userId = claim(token, "preferred_username");
            if (userId != null) builder.addAttribute("userId", userId);
            String subject = claim(token, "sub");
            if (subject != null) {
                builder.addAttribute("subjectId", subject);
                builder.addAttribute("sub", subject);
            }
            builder.addAttribute("originalPrincipal", originalPrincipal);
        } else {
            Log.warnf("Could not find user %s in realm %s to augment roles", originalPrincipal, contextRealm);
        }

        if (sessionRoles != null) {
            builder.addRoles(sessionRoles);
        }

        // Add user role by default if not present
        if (sessionRoles != null || !identity.getRoles().contains("user")) {
            builder.addRole("user");
        }

        // The realm these roles describe: the session's realm when it replaced the token's roles,
        // else the realm the token was signed for. Consumers pairing roles with a realm read this.
        if (identity.getPrincipal() instanceof org.eclipse.microprofile.jwt.JsonWebToken token) {
            String rolesRealm = session != null ? session.realm() : signedRealm(token);
            if (rolesRealm != null) {
                builder.addAttribute(com.e2eq.framework.model.securityrules.PrincipalIdentityAttributes.ROLES_REALM,
                        rolesRealm);
            }
        }

        return builder.build();
    }

    /**
     * Remote mode: the identity carries exactly the roles Auth resolved for this application and
     * request (shared with SecurityFilter through the request's state), plus {@code user}. When Auth
     * refuses or cannot answer, the identity keeps no roles at all (fail closed) and SecurityFilter
     * answers the request with Auth's status and code.
     */
    private SecurityIdentity remoteIdentity(SecurityIdentity identity,
                                            org.eclipse.microprofile.jwt.JsonWebToken token,
                                            io.vertx.ext.web.RoutingContext routing) {
        QuarkusSecurityIdentity.Builder builder = withoutTokenRoles(identity);
        com.e2eq.framework.model.securityrules.PrincipalContext principal;
        try {
            // Roles do not depend on the tenant, and the resource (whose tenant rule SecurityFilter
            // applies) is not known yet: ask with tenant selection optional.
            principal = RemotePrincipals.resolve(remotePrincipalSettings, routing, token,
                    name -> header(routing, name), true);
        } catch (RuntimeException refused) {
            // RemotePrincipalRefusalFilter answers this refusal with its status and code.
            Log.debugf("RolesAugmentor: remote principal resolution failed for %s: %s",
                    identity.getPrincipal().getName(), refused.getMessage());
            return builder.build();
        }
        String[] coarseRoles;
        try {
            coarseRoles = coarseRoles(principal, header(routing, com.e2eq.framework.security.principal.RemotePrincipalRequest.TENANT_HEADER),
                    () -> RemotePrincipals.resolve(remotePrincipalSettings, routing, token,
                            name -> header(routing, name), false));
        } catch (RuntimeException unavailable) {
            // coarseRoles answers every failure of the selecting question itself; this is the
            // tenant-optional answer's own failure path, kept fail closed.
            Log.debugf("RolesAugmentor: coarse roles not resolved for %s: %s",
                    identity.getPrincipal().getName(), unavailable.getMessage());
            return builder.build();
        }
        builder.addRoles(roleSet(coarseRoles));
        builder.addRole("user");
        if (principal.getDefaultRealm() != null && !principal.getDefaultRealm().isBlank()) {
            builder.addAttribute(com.e2eq.framework.model.securityrules.PrincipalIdentityAttributes.ROLES_REALM,
                    principal.getDefaultRealm().trim());
        }
        if (principal.getUserId() != null && !principal.getUserId().isBlank()) {
            builder.addAttribute("userId", principal.getUserId());
        }
        if (principal.getSubjectId() != null && !principal.getSubjectId().isBlank()) {
            builder.addAttribute("subjectId", principal.getSubjectId());
            builder.addAttribute("sub", principal.getSubjectId());
        }
        builder.addAttribute("originalPrincipal", identity.getPrincipal().getName());
        return builder.build();
    }

    /**
     * The roles {@code @RolesAllowed} sees. The augmentor runs before the resource is matched, so
     * it cannot tell a platform operation (which SecurityFilter resolves tenant-optional, realm roles
     * on the base data domain) from a resource that needs a tenant. It therefore keeps the
     * tenant-optional answer's roles ({@code optional}, the pre-R6 gate) and adds, from the
     * tenant-selecting answer SecurityFilter uses for a resource that needs a tenant, only the roles
     * that are not reserved ({@link ApplicationBindingValidator#reserved}): an application's own
     * roles, which a binding may grant per tenant. A reserved role ({@code admin}, {@code system},
     * {@code user}, {@code external}, platform and tenant administration) never comes from a
     * selected tenant, so a platform operation's gate is never passed on a tenant's grant.
     *
     * <p>{@code optional} stands alone when the request names a tenant (it already selected that
     * tenant), when it is an outsider's {@code external}-only answer, and when the selecting
     * question cannot be answered: refused (several tenants and no default, no active membership)
     * or unavailable. Unavailable narrows the gate to the pre-R6 roles; it never widens it, and
     * SecurityFilter answers a resource that needs a tenant with the selecting question's own typed
     * refusal. In remote mode the selecting answer is shared with SecurityFilter through the
     * request's state.
     */
    static String[] coarseRoles(com.e2eq.framework.model.securityrules.PrincipalContext optional,
                                String requestedTenant,
                                Supplier<com.e2eq.framework.model.securityrules.PrincipalContext> selecting) {
        String[] roles = optional.getRoles() == null ? new String[0] : optional.getRoles();
        if (requestedTenant != null && !requestedTenant.isBlank()) {
            return roles;
        }
        if (roles.length == 1 && com.e2eq.framework.model.security.UserRealmRole.ROLE_EXTERNAL.equals(roles[0])) {
            return roles;
        }
        com.e2eq.framework.model.securityrules.PrincipalContext selected;
        try {
            selected = selecting.get();
        } catch (RuntimeException unanswered) {
            Log.debugf("RolesAugmentor: tenant-selecting question not answered (%s): tenant-optional roles only",
                    unanswered instanceof com.e2eq.framework.security.principal.RemotePrincipalResolutionException typed
                            ? typed.code() : unanswered.getClass().getName());
            return roles;
        }
        if (selected == null || selected.getRoles() == null
                || !java.util.Objects.equals(selected.getUserId(), optional.getUserId())
                || !java.util.Objects.equals(selected.getDefaultRealm(), optional.getDefaultRealm())) {
            return roles;
        }
        java.util.LinkedHashSet<String> coarse = new java.util.LinkedHashSet<>(List.of(roles));
        for (String role : selected.getRoles()) {
            if (role != null && !role.isBlank()
                    && !com.e2eq.framework.model.security.ApplicationBindingValidator.reserved(role, List.of())) {
                coarse.add(role.trim());
            }
        }
        return coarse.toArray(String[]::new);
    }

    private String header(io.vertx.ext.web.RoutingContext routing, String name) {
        if (routing != null) {
            return routing.request().getHeader(name);
        }
        if (httpHeaders == null) {
            return null;
        }
        try {
            return httpHeaders.getHeaderString(name);
        } catch (ContextNotActiveException unavailable) {
            return null;
        }
    }

    /**
     * Local user roles are resolved from stored authority on every request, including
     * unchanged-origin tokens and receivers without an application session. Delegated
     * trusted-claims sessions retain their realm/application-switch contract; service
     * tokens keep their separate path. Realm selection mirrors SecurityFilter.
     */
    java.util.Set<String> applicationSessionRoles(SecurityIdentity identity, String requestedRealm) {
        SessionRoles session = sessionRoles(identity, requestedRealm, null);
        return session == null ? null : session.roles();
    }

    /** An application session's roles and the realm they were resolved for. */
    private record SessionRoles(java.util.Set<String> roles, String realm) {
    }

    private SessionRoles sessionRoles(SecurityIdentity identity, String requestedRealm,
                                      io.vertx.ext.web.RoutingContext routing) {
        String sessionApplication = configured(sessionApplicationId);
        if (trustTokenClaims && sessionApplication == null && configured(sessionRealm) == null
                && (sessionSelection == null || !sessionSelection.enabled())) {
            return null;
        }
        if (!(identity.getPrincipal() instanceof org.eclipse.microprofile.jwt.JsonWebToken token)
                || serviceToken(token)) {
            return null;
        }
        boolean foreign = foreignApplicationToken(identity);
        String signed = signedRealm(token);
        String selected = sessionSelection != null && sessionSelection.enabled()
                ? sessionSelection.realm(routing, identity, requestedRealm, configured(sessionRealm))
                : requestedRealm != null && !requestedRealm.isBlank()
                    ? requestedRealm.trim() : configured(sessionRealm);

        if (trustTokenClaims) {
            String realm = selected != null ? selected : signed;
            boolean realmChanged = realm != null && !realm.equalsIgnoreCase(signed);
            if (!foreign && !realmChanged) {
                return null;
            }
            return new SessionRoles(roleSet(delegatedSessionRoles(token, realm, routing)), realm);
        }

        String subject = claim(token, "sub");
        Optional<CredentialUserIdPassword> credential = subject == null
                ? Optional.empty()
                : credentialRepo.findBySubject(subject, envConfigUtils.getSystemRealm(), true);
        if (credential.isEmpty()) {
            // No local credential: a foreign token is refused by SecurityFilter, so grant nothing beyond
            // "user" meanwhile. A receiver that keeps no local credential for this subject keeps the
            // token's roles until the v1 token contract is retired (Step 4); where the credential is
            // local (Auth itself, embedded apps) the stored grants below decide on every request.
            return foreign ? new SessionRoles(java.util.Set.of(), null) : null;
        }
        CredentialUserIdPassword cred = credential.get();
        String home = cred.getDomainContext() == null ? null : cred.getDomainContext().getDefaultRealm();
        String authorityRealm = signed != null ? signed : home;
        String realm = selected != null ? selected : authorityRealm;
        if (realm == null) {
            return new SessionRoles(java.util.Set.of(), null);
        }
        // Even an unchanged-origin token must observe current stored grants.
        String applicationId = sessionApplication != null ? sessionApplication : claim(token, "azp");
        // Tenant-owned groups count for the tenant the request selected (X-Tenant-Id), as the policy
        // principal counts them (PrincipalContextResolver.withSessionTenantGroups); else the home tenant.
        String selectedTenant = header(routing, "X-Tenant-Id");
        String[] resolved = selectedTenant == null || selectedTenant.isBlank()
                ? identityRoleResolver.resolveEffectiveRoles(foreign ? null : identity, cred, authorityRealm, realm, applicationId)
                : identityRoleResolver.resolveEffectiveRoles(foreign ? null : identity, cred, authorityRealm, realm,
                        applicationId, selectedTenant.trim());
        return new SessionRoles(roleSet(resolved), realm);
    }

    /**
     * A token contract v2 user access token on a receiver that resolves locally: the identity
     * carries the roles {@link IdentityOnlyAccessTokens} resolves for this application and request
     * (session realm selection, X-Realm, X-Tenant-Id, impersonation), as SecurityFilter resolves the
     * same request, plus {@code user}. The token names no roles. A receiver that cannot resolve it
     * (claims path, no application id) or a refusal leaves no roles at all (fail closed);
     * {@link IdentityOnlyAccessRefusalFilter} answers the request with the typed refusal.
     */
    private SecurityIdentity identityOnlyAccessIdentity(SecurityIdentity identity,
                                                        org.eclipse.microprofile.jwt.JsonWebToken token,
                                                        String requestedRealm,
                                                        io.vertx.ext.web.RoutingContext routing) {
        QuarkusSecurityIdentity.Builder builder = withoutTokenRoles(identity);
        com.e2eq.framework.model.securityrules.PrincipalContext principal;
        String[] coarse;
        try {
            IdentityOnlyAccessTokens.Target target = IdentityOnlyAccessTokens.requireResolvable(trustTokenClaims,
                    configured(sessionApplicationId), identityAuthorityApplicationId(), principalContextResolver);
            String realm = selectedRealm(sessionSelection, routing, identity, requestedRealm, configured(sessionRealm));
            // The resource (whose tenant rule SecurityFilter applies) is not known yet: tenant optional.
            // The operation (and so whether it selects the issuer's tenant) is not known yet: the
            // requested tenant, optional; SecurityFilter resolves again with its own selection.
            principal = IdentityOnlyAccessTokens.resolve(principalContextResolver, token, target, realm,
                    header(routing, "X-Tenant-Id"), name -> header(routing, name), true).context();
            String finalRealm = realm;
            coarse = coarseRoles(principal, header(routing, "X-Tenant-Id"),
                    () -> IdentityOnlyAccessTokens.resolve(principalContextResolver, token, target, finalRealm,
                            header(routing, "X-Tenant-Id"), name -> header(routing, name), false).context());
        } catch (RuntimeException refused) {
            Log.debugf("RolesAugmentor: identity-only token for %s not resolved: %s",
                    identity.getPrincipal().getName(), refused.getMessage());
            if (routing != null) {
                routing.put(IdentityOnlyAccessTokens.REFUSAL_KEY,
                        refused instanceof com.e2eq.framework.security.principal.RemotePrincipalResolutionException typed
                                ? typed
                                : com.e2eq.framework.security.principal.RemotePrincipalResolutionException.unavailable(
                                        "Identity-only token resolution failed: " + refused.getClass().getName()));
            }
            return builder.build();
        }
        builder.addRoles(roleSet(coarse));
        builder.addRole("user");
        if (principal.getDefaultRealm() != null && !principal.getDefaultRealm().isBlank()) {
            builder.addAttribute(com.e2eq.framework.model.securityrules.PrincipalIdentityAttributes.ROLES_REALM,
                    principal.getDefaultRealm().trim());
        }
        if (principal.getUserId() != null && !principal.getUserId().isBlank()) {
            builder.addAttribute("userId", principal.getUserId());
        }
        if (principal.getSubjectId() != null && !principal.getSubjectId().isBlank()) {
            builder.addAttribute("subjectId", principal.getSubjectId());
            builder.addAttribute("sub", principal.getSubjectId());
        }
        builder.addAttribute("originalPrincipal", identity.getPrincipal().getName());
        return builder.build();
    }

    /**
     * The realm a user request selects, as SecurityFilter selects it: the session selection policy
     * when one is installed, else X-Realm, else the configured session realm.
     */
    static String selectedRealm(SessionSelectionCoordinator selection, io.vertx.ext.web.RoutingContext routing,
                                SecurityIdentity identity, String requested, String configuredRealm) {
        return selection != null && selection.enabled()
                ? selection.realm(routing, identity, requested, configuredRealm)
                : SecurityFilter.sessionRealmSelection(requested, configuredRealm, true);
    }

    static String configuredValue(Optional<String> value) {
        return configured(value);
    }

    @Inject
    jakarta.enterprise.inject.Instance<com.e2eq.framework.model.persistent.morphia.ReceivingApplication> receivingApplication;

    /** As {@code SecurityFilter#identityAuthorityApplicationId()}: Auth's own application, else null. */
    String identityAuthorityApplicationId() {
        if (configured(sessionApplicationId) != null || receivingApplication == null || !receivingApplication.isResolvable()) {
            return null;
        }
        var receiving = receivingApplication.get();
        return receiving.applicationId() != null ? null : receiving.identityAuthorityApplicationId();
    }

    // The CDI resolver (with this application's access directory), for token contract v2 tokens.
    @Inject
    com.e2eq.framework.security.principal.PrincipalContextResolver principalContextResolver;

    private String[] delegatedSessionRoles(org.eclipse.microprofile.jwt.JsonWebToken token, String realm,
                                            io.vertx.ext.web.RoutingContext routing) {
        if (realm == null || realmMembershipService == null) {
            return new String[0];
        }
        String subject = claim(token, "sub");
        // The claims SecurityFilter reads first for a delegated userId. Without them the provider's
        // own username mapping decides there, which this layer cannot reproduce: add nothing.
        String userId = claim(token, "userId");
        if (userId == null) userId = claim(token, "preferred_username");
        if (userId == null) {
            return new String[0];
        }
        String resolvedUserId = userId;
        String application = configured(sessionApplicationId) != null ? configured(sessionApplicationId) : claim(token, "azp");
        return RequestRoleResolution.delegated(routing, claim(token, "iss"), subject, userId,
                token.getGroups(), realm, application,
                () -> DelegatedSessionRoles.resolve(systemDirectory, realmMembershipService,
                        subject, resolvedUserId, token.getGroups(), realm));
    }

    private static java.util.Set<String> roleSet(String[] roles) {
        java.util.Set<String> out = new HashSet<>();
        for (String role : roles) {
            if (role != null && !role.isBlank() && !"ANONYMOUS".equals(role)) {
                out.add(role);
            }
        }
        return out;
    }

    private static boolean serviceToken(org.eclipse.microprofile.jwt.JsonWebToken token) {
        Object tokenType = token.getClaim(
                com.e2eq.framework.model.securityrules.DelegatedIdentityHeaders.TOKEN_TYPE_CLAIM);
        return tokenType != null && com.e2eq.framework.model.securityrules.DelegatedIdentityHeaders.SERVICE_TOKEN_TYPE
                .equalsIgnoreCase(tokenType.toString());
    }

    /** The realm the token was signed for (claims path only; step 4 deletes it). */
    private static String signedRealm(org.eclipse.microprofile.jwt.JsonWebToken token) {
        return claim(token, "realm");
    }

    private static String claim(org.eclipse.microprofile.jwt.JsonWebToken token, String name) {
        Object value = token.getClaim(name);
        return value == null || value.toString().isBlank() ? null : value.toString().trim();
    }

    private static String configured(Optional<String> value) {
        return value == null ? null : value.map(String::trim).filter(v -> !v.isEmpty()).orElse(null);
    }

    boolean foreignApplicationToken(SecurityIdentity identity) {
        String configured = configured(sessionApplicationId);
        if (configured == null
                || !(identity.getPrincipal() instanceof org.eclipse.microprofile.jwt.JsonWebToken token)) {
            return false;
        }
        if (serviceToken(token)) {
            return false;
        }
        Object azp = token.getClaim("azp");
        return azp == null || !configured.equalsIgnoreCase(azp.toString().trim());
    }

    /** The identity's principal, credentials and attributes, without the roles it arrived with. */
    static QuarkusSecurityIdentity.Builder withoutTokenRoles(SecurityIdentity identity) {
        QuarkusSecurityIdentity.Builder builder = QuarkusSecurityIdentity.builder()
                .setPrincipal(identity.getPrincipal())
                .addCredentials(identity.getCredentials())
                .addAttributes(identity.getAttributes())
                .setAnonymous(false);
        // Permission checkers derived from the token's roles are dropped with them (fail closed).
        return builder;
    }
}
