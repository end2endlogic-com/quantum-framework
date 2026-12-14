package com.e2eq.framework.model.persistent.morphia.changesets;

import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.auth.UserManagement;
import com.e2eq.framework.model.persistent.migration.base.ChangeSetBase;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.util.EncryptionUtils;
import com.mongodb.client.MongoClient;
import dev.morphia.transactions.MorphiaSession;
import io.quarkus.logging.Log;
import io.quarkus.runtime.Startup;
import io.smallrye.mutiny.subscription.MultiEmitter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Optional;
import java.util.Set;
import java.util.Collections;

/**
 * Ensures the configured system user (quantum.realmConfig.systemUserId) exists in the
 * credential collection of the system realm so login with the default system user works.
 * Uses the configured auth provider (e.g. custom JWT) to create the user; only creates
 * when the user does not already exist (otherwise confirms database is valid and skips).
 */
@Startup
@ApplicationScoped
public class AddSystemUserCredential extends ChangeSetBase {
    private static final String SYSTEM_REALM_REGEX = "*";


    @Inject
    AuthProviderFactory authProviderFactory;

    @Inject
    CredentialRepo credentialRepo;

    @ConfigProperty(name = "quantum.realmConfig.systemUserId", defaultValue = "system@system.com")
    String systemUserId;

    @ConfigProperty(name = "quantum.realmConfig.systemRealm", defaultValue = "system-com")
    String systemRealm;

    @ConfigProperty(name = "quantum.realmConfig.systemTenantId", defaultValue = "system.com")
    String systemTenantId;

    @ConfigProperty(name = "quantum.realmConfig.systemOrgRefName", defaultValue = "system.com")
    String systemOrgRefName;

    @ConfigProperty(name = "quantum.realmConfig.systemAccountNumber", defaultValue = "0000000000")
    String systemAccountNumber;

    /** Initial password for the system user when created by this migration. Set via application.properties. */
    @ConfigProperty(name = "quantum.defaultSystemPassword", defaultValue = "test123456")
    String defaultSystemPassword;

    /** Startup repair of the platform classification only; never resets passwords or creates profiles. */
    public void repairSystemAccountType() {
        if (!authProviderFactory.supportsUserManagement()) return;
        credentialRepo.findByUserId(systemUserId, systemRealm, true).ifPresent(credential -> {
            if (credential.getAccountType() != com.e2eq.framework.model.security.AccountType.SYSTEM) {
                credential.setAccountType(com.e2eq.framework.model.security.AccountType.SYSTEM);
                credentialRepo.save(systemRealm, credential);
                Log.infof("Repaired SYSTEM account type for configured system user in realm %s", systemRealm);
            }
        });
    }

    @Override
    public String getId() {
        return "00005";
    }

    @Override
    public String getDbFromVersion() {
        return "1.0.3";
    }

    @Override
    public int getDbFromVersionInt() {
        return 103;
    }

    @Override
    public String getDbToVersion() {
        return "1.0.4";
    }

    @Override
    public int getDbToVersionInt() {
        return 104;
    }

    @Override
    public int getPriority() {
        return 100;
    }

    @Override
    public String getAuthor() {
        return "Quantum Framework";
    }

    @Override
    public String getName() {
        return "Add System User Credential";
    }

    @Override
    public String getDescription() {
        return "Create system user credential in credentials collection for configured systemUserId so login works.";
    }

    @Override
    public String getScope() {
        return "ALL";
    }

    @Override
    public int getChangeSetVersion() {
        return 3;
    }

    /**
     * System user credential belongs only in the system realm. Running this change set
     * for other realms would attempt to create the same user in the system realm again,
     * causing E11000 duplicate key on userId.
     */
    @Override
    public Set<String> getApplicableDatabases() {
        return Collections.singleton(systemRealm);
    }

    @Override
    public void execute(MorphiaSession session, MongoClient mongoClient, MultiEmitter<? super String> emitter) throws Exception {
        String realmName = session.getDatabase().getName();
        Log.infof("AddSystemUserCredential: ensuring system user %s exists in realm %s", systemUserId, realmName);
        emitter.emit(String.format("AddSystemUserCredential: realm=%s, systemUserId=%s", realmName, systemUserId));

        // Where identity is delegated, this service does not own users and must not mint
        // credentials of its own. The delegating provider deliberately does not implement
        // UserManagement, so asking the factory for one throws and takes startup down with
        // it -- a service failing to boot because it tried to do something it is correctly
        // forbidden from doing.
        //
        // The system credential is contributed to the issuer instead, as an identity
        // contribution admitted into quantum-auth-service. See
        // quantum-auth-service/contracts/identity-contributions/README.md.
        if (!authProviderFactory.supportsUserManagement()) {
            String providerName = authProviderFactory.getAuthProvider().getName();
            Log.infof("AddSystemUserCredential: auth provider '%s' delegates identity and does not manage "
                + "users; skipping local credential creation for %s in realm %s. The system credential is "
                + "expected from the issuer's identity contribution.", providerName, systemUserId, realmName);
            emitter.emit(String.format(
                "AddSystemUserCredential: skipped -- identity delegated to '%s'; the system credential comes "
                    + "from the issuer, not from this realm.", providerName));
            return;
        }

        UserManagement userManagement = authProviderFactory.getUserManager();
        if (userManagement.userIdExists(systemUserId)) {
            Log.infof("System user %s already exists in %s; checking password hash", systemUserId, realmName);
            emitter.emit("System user already exists; checking password hash");

            // Reset password hash to match the configured defaultSystemPassword
            Optional<CredentialUserIdPassword> ocred = credentialRepo.findByUserId(systemUserId, systemRealm, true);
            if (ocred.isPresent()) {
                CredentialUserIdPassword cred = ocred.get();
                boolean updated = false;
                if (!EncryptionUtils.checkPassword(defaultSystemPassword, cred.getPasswordHash())) {
                    cred.setPasswordHash(EncryptionUtils.hashPassword(defaultSystemPassword));
                    updated = true;
                    Log.infof("Password hash updated for system user %s in realm %s", systemUserId, realmName);
                    emitter.emit("Password hash updated for system user");
                } else {
                    Log.infof("Password hash already matches for system user %s", systemUserId);
                    emitter.emit("Password hash already matches; no update needed");
                }

                if (!SYSTEM_REALM_REGEX.equals(cred.getRealmRegEx())) {
                    cred.setRealmRegEx(SYSTEM_REALM_REGEX);
                    updated = true;
                    Log.infof("Realm regex updated for system user %s in realm %s", systemUserId, realmName);
                    emitter.emit("Realm regex updated for system user");
                }

                if (cred.getAccountType() != com.e2eq.framework.model.security.AccountType.SYSTEM) {
                    // A platform principal: login refuses a USER account without a directory profile.
                    cred.setAccountType(com.e2eq.framework.model.security.AccountType.SYSTEM);
                    updated = true;
                    Log.infof("Account type set to SYSTEM for system user %s in realm %s", systemUserId, realmName);
                    emitter.emit("Account type set to SYSTEM for system user");
                }

                if (updated) {
                    credentialRepo.save(systemRealm, cred);
                }
            }
            return;
        }

        DomainContext domainContext = DomainContext.builder()
                .tenantId(systemTenantId)
                .orgRefName(systemOrgRefName)
                .defaultRealm(systemRealm)
                .accountId(systemAccountNumber)
                .build();

        userManagement.createUser(
                systemUserId,
                defaultSystemPassword,
                false,
                Set.of("system", "admin", "user"),
                domainContext);

        Optional<CredentialUserIdPassword> createdCredential = credentialRepo.findByUserId(systemUserId, systemRealm, true);
        if (createdCredential.isPresent()) {
            CredentialUserIdPassword cred = createdCredential.get();
            cred.setRealmRegEx(SYSTEM_REALM_REGEX);
            // The seeded system id is a platform principal, not a person: SYSTEM needs no directory
            // profile, where USER (the provider's default) is refused at login without one.
            cred.setAccountType(com.e2eq.framework.model.security.AccountType.SYSTEM);
            credentialRepo.save(systemRealm, cred);
            Log.infof("Configured realm regex for system user %s in realm %s", systemUserId, realmName);
            emitter.emit("Configured realm regex for system user");
        }

        Log.infof("Created system user %s in realm %s via configured auth provider", systemUserId, realmName);
        emitter.emit(String.format("Created system user %s in realm %s via configured auth provider", systemUserId, realmName));
    }
}
