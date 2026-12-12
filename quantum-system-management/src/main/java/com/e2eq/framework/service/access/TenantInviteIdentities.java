package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.AccountType;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.model.security.ServiceKind;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.util.SecurityUtils;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Date;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The invite identity of a tenant: the principal a tenant's new users are created AS.
 *
 * <p>A user record leaves its data domain blank and takes it from the acting principal. An invite is
 * to a tenant, so the account it creates must be made acting in that tenant's scope, not as the
 * system principal (which would file the user under the system domain, where the tenant's
 * administrators cannot see or manage them). The acting identity is not an administrator: it is a
 * service identity of the tenant whose only grant is the built-in rule
 * {@link RuleContext#TENANT_INVITE_ROLE} (create credentials in its own tenant).
 *
 * <p>One exists per tenant, keyed {@code tenant-invite.<tenantId>}. Tenant provisioning creates it;
 * a tenant that predates it gets it the first time an invite into it is accepted ({@link #ensure}).
 * It has no password and no email credential, so it can never sign in; it is only ever acted as.
 */
@ApplicationScoped
public class TenantInviteIdentities {

    static final String USER_ID_PREFIX = "tenant-invite.";

    @Inject
    CredentialRepo credentialRepo;

    @Inject
    SecurityUtils securityUtils;

    /** The user id of a tenant's invite identity. */
    public static String userIdFor(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("A tenant invite identity needs a tenantId");
        }
        return USER_ID_PREFIX + tenantId.trim().toLowerCase(Locale.ROOT);
    }

    /** The tenant's invite identity, if it exists. */
    public Optional<CredentialUserIdPassword> find(String tenantId) {
        return credentialRepo.findByUserIdIgnoreCaseIgnoreRules(userIdFor(tenantId), systemRealm());
    }

    /**
     * Returns the tenant's invite identity, creating it if the tenant has none. The caller acts with
     * authority to write credentials in that tenant (the system principal, or tenant provisioning's
     * tenant principal). An existing record under the reserved user id that is not this tenant's
     * service identity is refused, never adopted.
     */
    public CredentialUserIdPassword ensure(DomainContext tenant) {
        Objects.requireNonNull(tenant, "A tenant invite identity needs the tenant's domain context");
        String userId = userIdFor(tenant.getTenantId());
        Optional<CredentialUserIdPassword> existing = find(tenant.getTenantId());
        if (existing.isPresent()) {
            CredentialUserIdPassword credential = existing.get();
            requireInviteIdentityOf(credential, tenant.getTenantId());
            return credential;
        }
        String subject = UUID.randomUUID().toString();
        CredentialUserIdPassword credential = new CredentialUserIdPassword();
        credential.setUserId(userId);
        credential.setSubject(subject);
        credential.setRefName(subject);
        credential.setDescription("Invite identity of tenant " + tenant.getTenantId()
            + ": new users of the tenant are created acting as it. It cannot sign in.");
        credential.setAccountType(AccountType.SERVICE);
        credential.setServiceKind(ServiceKind.APPLICATION);
        credential.setRoles(new String[] { RuleContext.TENANT_INVITE_ROLE });
        credential.setDomainContext(copy(tenant));
        // The identity that defines the tenant's scope names that scope explicitly.
        credential.setDataDomain(tenant.toDataDomain(userId));
        credential.setForceChangePassword(Boolean.FALSE);
        credential.setPasswordHash(null);
        credential.setLastUpdate(new Date());
        CredentialUserIdPassword saved;
        try {
            saved = credentialRepo.save(systemRealm(), credential);
        } catch (RuntimeException e) {
            // Two first acceptances into the same tenant race to create it; the unique userId index
            // admits one. The loser reuses the winner's identity (still shape-checked), and any
            // other failure propagates.
            Optional<CredentialUserIdPassword> winner = find(tenant.getTenantId());
            if (winner.isEmpty()) {
                throw e;
            }
            requireInviteIdentityOf(winner.get(), tenant.getTenantId());
            Log.infof("tenant-invite-identity.reused-concurrent tenant=%s userId=%s", tenant.getTenantId(), userId);
            return winner.get();
        }
        Log.infof("tenant-invite-identity.created tenant=%s userId=%s", tenant.getTenantId(), userId);
        return saved;
    }

    /**
     * Runs {@code action} acting as the tenant's invite identity: its user id, its tenant data domain,
     * its one role, service scope. A record written with a blank data domain inside it is filed under
     * the tenant, and the write is checked by the {@link RuleContext#TENANT_INVITE_ROLE} rule.
     */
    public <T> T actAs(CredentialUserIdPassword inviteIdentity, String applicationId, Supplier<T> action) {
        requireInviteIdentityOf(inviteIdentity, inviteIdentity.getDomainContext() == null
            ? null : inviteIdentity.getDomainContext().getTenantId());
        String realm = systemRealm();
        DataDomain tenantDomain = inviteIdentity.getDataDomain();
        PrincipalContext principal = new PrincipalContext.Builder()
            .withDefaultRealm(realm)
            .withApplicationId(applicationId)
            .withDomainContext(inviteIdentity.getDomainContext())
            .withDataDomain(tenantDomain)
            .withUserId(inviteIdentity.getUserId())
            .withSubjectId(inviteIdentity.getSubject())
            .withRoles(inviteIdentity.getRoles())
            .withScope(PrincipalContext.SCOPE_SERVICE)
            .build();
        ResourceContext resource = new ResourceContext.Builder()
            .withRealm(realm)
            .withApplicationId(applicationId)
            .withArea(RuleContext.TENANT_INVITE_AREA)
            .withFunctionalDomain(RuleContext.TENANT_INVITE_FUNCTIONAL_DOMAIN)
            .withAction(RuleContext.TENANT_INVITE_ACTION)
            .build();
        return SecurityCallScope.runWithContexts(principal, resource, action);
    }

    private static void requireInviteIdentityOf(CredentialUserIdPassword credential, String tenantId) {
        boolean shaped = credential != null
            && credential.getAccountType() == AccountType.SERVICE
            && credential.getRoles() != null
            && credential.getRoles().length == 1
            && RuleContext.TENANT_INVITE_ROLE.equals(credential.getRoles()[0])
            && (credential.getPasswordHash() == null || credential.getPasswordHash().isBlank())
            && credential.getDomainContext() != null
            && credential.getDataDomain() != null
            && tenantId != null
            && tenantId.equalsIgnoreCase(credential.getDomainContext().getTenantId())
            && tenantId.equalsIgnoreCase(credential.getDataDomain().getTenantId())
            && userIdFor(tenantId).equalsIgnoreCase(credential.getUserId());
        if (!shaped) {
            throw new IllegalStateException("The record under " + (tenantId == null ? "the tenant invite id"
                : userIdFor(tenantId)) + " is not that tenant's invite identity; refusing to act as it");
        }
    }

    private static DomainContext copy(DomainContext tenant) {
        DomainContext copy = new DomainContext();
        copy.setTenantId(tenant.getTenantId());
        copy.setOrgRefName(tenant.getOrgRefName());
        copy.setAccountId(tenant.getAccountId());
        copy.setDataSegment(tenant.getDataSegment());
        copy.setDefaultRealm(tenant.getDefaultRealm());
        return copy;
    }

    private String systemRealm() {
        return securityUtils.getSystemPrincipalContext().getDefaultRealm();
    }
}
