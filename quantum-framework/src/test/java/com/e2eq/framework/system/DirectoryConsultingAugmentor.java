package com.e2eq.framework.system;

import com.e2eq.framework.api.system.SystemDirectory;
import io.quarkus.security.identity.AuthenticationRequestContext;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.identity.SecurityIdentityAugmentor;
import io.smallrye.mutiny.Uni;
import jakarta.enterprise.context.ApplicationScoped;
import io.quarkus.arc.properties.IfBuildProperty;
import jakarta.inject.Inject;

/**
 * Test-only: an application augmentor that runs before RolesAugmentor and consults the directory
 * while the caller's identity is being built. Enabled only by
 * {@link RemoteDirectoryEarlyAugmentorRequestTest}.
 */
@IfBuildProperty(name = DirectoryConsultingAugmentor.ENABLED, stringValue = "true")
@ApplicationScoped
public class DirectoryConsultingAugmentor implements SecurityIdentityAugmentor {

    static final String ENABLED = "quantum.test.directory-consulting-augmentor";
    static final String REALM = "early-augmentor-directory-check";

    @Inject SystemDirectory systemDirectory;

    @Override
    public int priority() {
        return 1_000;
    }

    @Override
    public Uni<SecurityIdentity> augment(SecurityIdentity identity, AuthenticationRequestContext context) {
        if (identity.isAnonymous()) {
            return Uni.createFrom().item(identity);
        }
        return context.runBlocking(() -> {
            systemDirectory.findRealmByRefName(REALM);
            return identity;
        });
    }
}
