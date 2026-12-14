package com.e2eq.framework.service.access;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.security.Realm;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Selects policy ownership from the realm catalog, never from the calling application. */
@ApplicationScoped
public class RealmPolicyApplicationResolver {
    @Inject SystemDirectory directory;

    public String resolve(String realm) {
        return applicationOf(directory.findRealmByRefName(realm).orElse(null));
    }

    /** A bounded policy context: retain identity, resolved realm roles and every constraint. */
    public static com.e2eq.framework.model.securityrules.PrincipalContext forPolicy(
            com.e2eq.framework.model.securityrules.PrincipalContext caller, String application) {
        return new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
            .withDefaultRealm(caller.getDefaultRealm()).withApplicationId(application)
            .withDataDomain(caller.getDataDomain()).withDomainContext(caller.getDomainContext())
            .withUserId(caller.getUserId()).withSubjectId(caller.getSubjectId())
            .withRoles(caller.getRoles()).withScope(caller.getScope())
            .withImpersonatedBySubject(caller.getImpersonatedBySubject()).withImpersonatedByUserId(caller.getImpersonatedByUserId())
            .withActingOnBehalfOfSubject(caller.getActingOnBehalfOfSubject()).withActingOnBehalfOfUserId(caller.getActingOnBehalfOfUserId())
            .withArea2RealmOverrides(caller.getArea2RealmOverrides()).withDataDomainPolicy(caller.getDataDomainPolicy())
            .withRealmOverrideActive(caller.isRealmOverrideActive()).withOriginalDataDomain(caller.getOriginalDataDomain())
            .withCustomProperties(caller.getCustomProperties()).build();
    }

    public static String applicationOf(Realm realm) {
        String application = realm == null || realm.getApplicationRef() == null
            ? null : realm.getApplicationRef().getEntityRefName();
        if (application == null || application.isBlank() || "*".equals(application.trim())) {
            // Shared/system realms have no application owner. Select only global policies
            // (including the built-ins), never the request application.
            return "*";
        }
        return application.trim();
    }
}
