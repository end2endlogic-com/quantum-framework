package com.e2eq.framework.model.security;


import java.util.Date;
import java.util.List;
import java.util.Map;

import com.e2eq.framework.util.EncryptionUtils;
import com.e2eq.ontology.annotations.OntologyClass;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mongodb.client.model.CollationStrength;
import com.e2eq.framework.model.persistent.base.EntityReference;
import dev.morphia.annotations.*;
import io.quarkus.runtime.annotations.RegisterForReflection;
import com.e2eq.framework.model.persistent.base.BaseModel;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.*;
import lombok.experimental.SuperBuilder;


@Entity()
@Data
@EqualsAndHashCode(callSuper = true)
@RegisterForReflection
@SuperBuilder
@NoArgsConstructor
@OntologyClass(id = "Credential")
public class CredentialUserIdPassword extends BaseModel {

   @Data
   @EqualsAndHashCode
   @NoArgsConstructor
   @ToString
   static public class RealmEntry {
      String realmRefName;
      String realmDisplayName;
   }

   @Data
   @EqualsAndHashCode
   @NoArgsConstructor
   @ToString
   static public class ImpersonateEntry {
      String userId;
      String subject;
      String userDisplayName;
   }

   @Indexed(options = @IndexOptions(unique = true, collation = @Collation(locale = "en", strength =
                                                                                            CollationStrength.SECONDARY)))
   @NotNull(message = "userId must be provided for userIdPassword credential")
   @NonNull
   @Size(min = 3, max = 254, message = "userId length must be less than or equal to 254 and greater than or equal to 3 " +
                                         "characters")
   protected String userId;

   @Indexed(options = @IndexOptions(unique = true, collation = @Collation(locale = "en", strength =
                                                                                            CollationStrength.SECONDARY)))
   @NonNull
   @NotNull(message = "subject must be non null")
   @NotEmpty
   protected String subject;

   /** optional field to provide a description of the credential */
   protected String description;

   /** optional field to provide an email of the responsible party */
   protected String emailOfResponsibleParty;

   @NonNull
   @NotNull(message = "domain context is required")
   @Valid
   protected DomainContext domainContext;

   // Optional data domain policy attached to this credential (overrides global)
   protected DataDomainPolicy dataDomainPolicy;

   // ignored for rest api's for security reasons we don't expose this field to the rest api.
   @JsonIgnore
   @ToString.Exclude
   protected String passwordHash;
   Boolean forceChangePassword;
   /**
    * When the password hash last changed; server-owned (never read from or written by REST).
    * A session that started at or before it no longer refreshes, so a password change ends
    * every earlier session once its access token expires.
    */
   @JsonIgnore
   @ToString.Exclude
   protected Date passwordChangedAt;
   /**
    * Counts password-hash changes; server-owned like {@link #passwordChangedAt}. A session
    * remembers the revision its sign-in read and stops refreshing once it moves, which holds
    * even when a sign-in races a reset (no wall-clock ordering involved). null reads as 0.
    */
   @JsonIgnore
   @ToString.Exclude
   protected Long passwordRevision;
   protected String[] roles; // can be set by identity provider or explictly here, code should union token roles and
   // this.

   protected String issuer;

   @ToString.Exclude
   @Builder.Default
   @NonNull
   @JsonIgnore
   protected String hashingAlgorithm = EncryptionUtils.hashAlgorithm();

   @NonNull
   protected Date lastUpdate;

   @ToString.Exclude
   protected Map<String, String> area2RealmOverrides;

   @com.fasterxml.jackson.annotation.JsonAlias("superuser")
   protected Boolean superUser;

   // this is really a script.
   @ToString.Exclude
   protected String impersonateFilterScript;
   @ToString.Exclude
   protected List<String> impersonateFilterScriptParams;

   protected List<ImpersonateEntry> authorizedImpersonateIds;

   protected List<RealmEntry> authorizedRealms;
   //@Regex
    protected String realmRegEx; // if the authorizedRealms is not found or null, then this is used if defined
    /**
     * Credential-wide application entitlement pattern. Per-realm application grants
     * remain authoritative when present; otherwise this pattern is evaluated against
     * the requested application. The value {@code "*"} authorizes any named application.
     */
    protected String applicationRegEx;
   /**
    * Informational provenance naming the provider that resolved the credential/token.
    * This value is not an authentication routing or authorization binding.
    */
   protected String authProviderName;

   /**
    * Utility method to set the password hash from a plain text password.
    * Uses the configured EncryptionUtils to hash the password.
    * @param password the plain text password to hash and store
    */
   public void setPassword(String password) {
      if (password != null) {
         setPasswordHash(EncryptionUtils.hashPassword(password));
         this.hashingAlgorithm = EncryptionUtils.hashAlgorithm();
      }
   }


   /**
    * Every change of the hash, by any caller, records {@link #passwordChangedAt}, so no
    * password write can leave earlier sessions refreshable.
    */
   public void setPasswordHash(String passwordHash) {
      if (!java.util.Objects.equals(this.passwordHash, passwordHash)) {
         this.passwordChangedAt = new Date();
         this.passwordRevision = currentPasswordRevision() + 1;
      }
      this.passwordHash = passwordHash;
   }

   /** The password revision, with an unset (legacy) revision reading as 0. */
   public long currentPasswordRevision() {
      return passwordRevision == null ? 0L : passwordRevision;
   }

   /** Distinguishes PASSWORD credentials from SERVICE_TOKEN, API_KEY, etc. */
   @Builder.Default
   protected CredentialType credentialType = CredentialType.PASSWORD;

   /**
    * The NATURE of the account (orthogonal to the mechanism above): USER
    * requires a directory UserProfile (enforced at login), SERVICE/SYSTEM do
    * not. null = legacy/unclassified (flagged, not locked out).
    */
   protected AccountType accountType;

   /** For SERVICE_TOKEN credentials: the subject of the owning PASSWORD credential. */
   protected String parentCredentialSubject;

   /**
    * For service credentials: whether the identity runs only as itself
    * ({@link ServiceKind#APPLICATION}) or may resolve an acted-for identity
    * ({@link ServiceKind#DELEGATING}). null = neither; delegation is refused.
    */
   protected ServiceKind serviceKind;

   /** Server-side, exact delegation boundary. No client-writable wire representation. */
   @JsonIgnore
   protected CaseDelegation caseDelegation;

   @Entity
   @Data
   @NoArgsConstructor
   @AllArgsConstructor
   @RegisterForReflection
   public static class CaseDelegation {
      private String subject;
      private String application;
      private String realm;
      private String tenant;
   }

   @Override
   public void validate () {
      super.validate();
      if (roles != null) {
         // check that roles array does not include null or empty strings
         for (String role : roles) {
            if (role == null || role.isEmpty()) {
               throw new IllegalArgumentException("roles array must not contain null or empty strings");
            }
         }
         UserRealmRole.requireNoExternalRole(roles, "CredentialUserIdPassword");
      }
   }

   @Override
   public String bmFunctionalArea () {
      return "SECURITY";
   }

   @Override
   public String bmFunctionalDomain () {
      return "CREDENTIAL_USERID_PASSWORD";
   }

   @Override
   public EntityReference createEntityReference() {
      return EntityReference.builder()
              .entityId(this.getId())
              .entityType(this.getClass().getSimpleName())
              .entityRefName(this.getSubject())
              .entityDisplayName(this.getDisplayName() != null ? this.getDisplayName() : this.getUserId())
              .build();
   }

   @Override
   public EntityReference createEntityReference(String realmOverride) {
      return EntityReference.builder()
              .entityId(this.getId())
              .entityType(this.getClass().getSimpleName())
              .entityRefName(this.getSubject())
              .entityDisplayName(this.getDisplayName() != null ? this.getDisplayName() : this.getUserId())
              .realm(realmOverride)
              .build();
   }

}
