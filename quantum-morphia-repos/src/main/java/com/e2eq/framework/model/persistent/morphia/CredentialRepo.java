package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.exceptions.ReferentialIntegrityViolationException;
import com.e2eq.framework.model.persistent.InvalidStateTransitionException;
import com.e2eq.framework.model.persistent.base.ActiveStatus;
import com.e2eq.framework.model.persistent.base.CloseableIterator;
import com.e2eq.framework.model.persistent.base.EntityReference;
import com.e2eq.framework.model.persistent.base.ProjectionField;
import com.e2eq.framework.model.persistent.base.SortField;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.Realm;
import com.e2eq.framework.util.EnvConfigUtils;
import dev.morphia.Datastore;
import dev.morphia.transactions.MorphiaSession;
import dev.morphia.query.Query;
import dev.morphia.query.filters.Filter;
import dev.morphia.query.filters.Filters;
import io.quarkus.logging.Log;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.validation.constraints.NotNull;
import org.apache.commons.lang3.tuple.Pair;
import org.bson.types.ObjectId;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@ApplicationScoped
public class CredentialRepo extends MorphiaRepo<CredentialUserIdPassword> {
   @Inject
   EnvConfigUtils envConfigUtils;

   @Inject
   RealmRepo realmRepo;

   @Inject
   com.e2eq.framework.util.SecurityUtils securityUtils;

   @Override
   protected void setDefaultValues(CredentialUserIdPassword credential) {
      super.setDefaultValues(credential);
      if (credential.getActiveStatus() == null) {
         credential.setActiveStatus(ActiveStatus.ACTIVE);
      }
   }

   @Override
   public String getDatabaseName () {
      //return morphiaDataStore.getDataStore(securityUtils.getSystemRealm()).getDatabase().getName();
      return envConfigUtils.getSystemRealm();
   }

   /**
    * Returns the list of realm IDs (database names) that match the current user's realmRegEx
    * or are explicitly listed in the authorizedRealms list.
    * Each entry carries the realm's {@code refName} and {@code tenantId}.
    * The current user is resolved from SecurityContext's PrincipalContext. The set of candidate
    * realms is obtained from the realm catalog stored in the system realm.
    *
    * @return matching realms as lightweight {@link com.e2eq.framework.rest.models.RealmInfo} projections;
    *         empty list when the user cannot be resolved or no credential is found.
    */
   public List<com.e2eq.framework.rest.models.RealmInfo> getMatchingRealmsForCurrentUser() {
      var pctxOpt = com.e2eq.framework.model.securityrules.SecurityContext.getPrincipalContext();
      if (pctxOpt.isEmpty()) {
         return java.util.Collections.emptyList();
      }
      var pctx = pctxOpt.get();
      String userId = pctx.getUserId();

      Optional<CredentialUserIdPassword> ocred = findByUserId(userId, envConfigUtils.getSystemRealm(), true);
      if (ocred.isEmpty()) {
         return java.util.Collections.emptyList();
      }

      CredentialUserIdPassword credential = ocred.get();

      List<Realm> realms = realmRepo.getAllListWithIgnoreRules(envConfigUtils.getSystemRealm());
      List<String> candidateRefNames = realms.stream().map(Realm::getRefName).collect(Collectors.toList());

      List<String> allowedRefNames = securityUtils.computeAllowedRealmRefNames(credential, candidateRefNames);

      Map<String, Realm> realmByRefName = realms.stream()
              .collect(Collectors.toMap(
                      r -> r.getRefName().toLowerCase(),
                      r -> r,
                      (a, b) -> a
              ));

      return allowedRefNames.stream()
              .map(refName -> {
                 Realm r = realmByRefName.get(refName.toLowerCase());
                 String tenantId = (r != null && r.getDomainContext() != null)
                         ? r.getDomainContext().getTenantId()
                         : null;
                 return new com.e2eq.framework.rest.models.RealmInfo(refName, tenantId);
              })
              .collect(Collectors.toList());
   }

   /**
    * Find all credentials that have the given subject as their parent.
    * Used to retrieve all SERVICE_TOKEN credentials created by a PASSWORD credential owner.
    */
   public List<CredentialUserIdPassword> findByParentSubject(@NotNull String parentSubject) {
      return findByParentSubject(parentSubject, envConfigUtils.getSystemRealm());
   }

   public List<CredentialUserIdPassword> findByParentSubject(@NotNull String parentSubject, @NotNull String realmId) {
      Datastore ds = morphiaDataStoreWrapper.getDataStore(realmId);
      Query<CredentialUserIdPassword> query = ds.find(CredentialUserIdPassword.class)
              .filter(Filters.eq("parentCredentialSubject", parentSubject));
      return query.stream().toList();
   }

   public Optional<CredentialUserIdPassword> findBySubject(@NotNull String subject) {
      return findBySubject(subject, envConfigUtils.getSystemRealm(), false);
   }

   public Optional<CredentialUserIdPassword> findBySubject(@NotNull String subject, @NotNull String realmId) {
      return findBySubject(subject, realmId, false);
   }

   public Optional<CredentialUserIdPassword> findBySubject(@NotNull String subject, @NotNull String realmId, boolean ignoreRules) {
      Datastore ds = morphiaDataStoreWrapper.getDataStore(realmId);
      if (Log.isDebugEnabled()) {
         Log.debug("DataStore: dataBaseName:" + ds.getDatabase().getName() + " retrieved via realmId:" + realmId);
      }

      List<Filter> filters = new ArrayList<>();
      filters.add(Filters.eq("subject", subject));
      // Add filters based upon rule and resourceContext;
      Filter[] qfilters = new Filter[1];
      if (!ignoreRules) {
         qfilters = getFilterArray(filters, getPersistentClass());
      } else {
         qfilters = filters.toArray(qfilters);
      }

      Query<CredentialUserIdPassword> query = ds.find(CredentialUserIdPassword.class).filter(qfilters);
      //Query<CredentialUserIdPassword> query = dataStore.getDataStore(getRealmId()).find(getPersistentClass()).filter(qfilters);
      CredentialUserIdPassword obj = query.first();
      return Optional.ofNullable(obj);
   }

   public CredentialUserIdPassword saveApplicationRegExBySubject(
           @NotNull String subject,
           String applicationRegEx) {
      if (subject.isBlank()) {
         throw new IllegalArgumentException("Subject cannot be blank");
      }
      String normalizedPattern = applicationRegEx == null ? null : applicationRegEx.trim();
      if (normalizedPattern != null && normalizedPattern.isEmpty()) {
         throw new IllegalArgumentException("ApplicationRegEx cannot be blank");
      }
      if (normalizedPattern != null && !"*".equals(normalizedPattern)) {
         try {
            java.util.regex.Pattern.compile(normalizedPattern);
         } catch (java.util.regex.PatternSyntaxException invalidPattern) {
            throw new IllegalArgumentException(
                    "ApplicationRegEx is invalid: " + invalidPattern.getDescription(),
                    invalidPattern);
         }
      }
      CredentialUserIdPassword credential = findBySubject(subject)
              .orElseThrow(() -> new jakarta.ws.rs.NotFoundException(
                      String.format("User with subject %s not found", subject)));
      credential.setApplicationRegEx(normalizedPattern);
      credential.setLastUpdate(new java.util.Date());
      return save(credential);
   }


   public Optional<CredentialUserIdPassword> findByUserId(@NotNull String userId)
   {
      return findByUserId( userId, envConfigUtils.getSystemRealm());
   }

   public Optional<CredentialUserIdPassword> findByUserId( @NotNull String userId,  @NotNull String realmId) {
      return findByUserId( userId, realmId,false);
   }

   /**
    * Finds a credential by userId using the same case-insensitive collation as the unique
    * {@code userId} index (locale en, strength SECONDARY), bypassing security rules. Use this
    * wherever an identity must be matched the way uniqueness is enforced, e.g. before deciding
    * whether to create a new account for an identity.
    */
   public Optional<CredentialUserIdPassword> findByUserIdIgnoreCaseIgnoreRules(@NotNull String userId, @NotNull String realmId) {
      if (userId == null || realmId == null) {
         throw new IllegalArgumentException("userId and realmId are required");
      }
      return Optional.ofNullable(morphiaDataStoreWrapper.getDataStore(realmId)
         .find(CredentialUserIdPassword.class)
         .filter(Filters.eq("userId", userId))
         .first(new dev.morphia.query.FindOptions().collation(com.mongodb.client.model.Collation.builder()
            .locale("en")
            .collationStrength(com.mongodb.client.model.CollationStrength.SECONDARY)
            .build())));
   }

   /** The credentials of many people in one query, ignoring rules (for a caller that already authorized the read). */
   public List<CredentialUserIdPassword> findByUserIdsIgnoreRules(@NotNull java.util.Collection<String> userIds, @NotNull String realmId) {
      if (userIds == null || realmId == null) {
         throw new IllegalArgumentException("userIds and realmId are required");
      }
      if (userIds.isEmpty()) {
         return List.of();
      }
      try (dev.morphia.query.MorphiaCursor<CredentialUserIdPassword> cursor = morphiaDataStoreWrapper.getDataStore(realmId)
              .find(CredentialUserIdPassword.class)
              .filter(Filters.in("userId", userIds))
              .iterator()) {
         return cursor.toList();
      }
   }

   public Optional<CredentialUserIdPassword> findByUserId( @NotNull String userId, @NotNull String realmId, boolean ignoreRules) {
      if (userId == null) {
         throw new IllegalArgumentException("parameter refId can not be null");
      }
      if (realmId == null) {
         throw new IllegalArgumentException("parameter realmId can not be null");
      }

      Datastore ds = morphiaDataStoreWrapper.getDataStore(realmId);
      if (Log.isDebugEnabled()) {
         Log.debug("DataStore: dataBaseName:" + ds.getDatabase().getName() + " retrieved via realmId:" + realmId);
      }

      List<Filter> filters = new ArrayList<>();
      filters.add(Filters.eq("userId", userId));
      // Add filters based upon rule and resourceContext;
      Filter[] qfilters = new Filter[1];
      if (!ignoreRules) {
         qfilters = getFilterArray(filters, getPersistentClass());
      } else {
         qfilters = filters.toArray(qfilters);
      }

      Query<CredentialUserIdPassword> query = ds.find(CredentialUserIdPassword.class).filter(qfilters);
      //Query<CredentialUserIdPassword> query = dataStore.getDataStore(getRealmId()).find(getPersistentClass()).filter(qfilters);
      CredentialUserIdPassword obj = query.first();

      /**
       This is what the query should look like:

       $and:[ {"userId": "mingardia@end2endlogic.com"},
              {$or:[
                    {"dataDomain.ownerId": "system@b2bintegrator.com"},
                    {"dataDomain.ownerId": "mingardia@end2endlogic.com"}
                   ]
              }
            ],
       "_t":{"$in": ["CredentialUserIdPassword"]}}
       */


      return Optional.ofNullable(obj);
   }

   /***
    * by default save to the configured system realm not the users realm.
    * @param value
    * @return
    */
   @Override
   public CredentialUserIdPassword save (CredentialUserIdPassword value) {
      return this.save(envConfigUtils.getSystemRealm(), value);
   }

   /** The hash changes only through the credential's setter, which records the change. */
   @Override
   protected java.util.Set<String> serverOwnedFields () {
      return java.util.Set.of("passwordHash", "hashingAlgorithm", "passwordChangedAt", "passwordRevision");
   }

   /**
    * The stored credential is the authority for the server-owned password state on every save
    * and merge: an incoming copy's revision and stamp are never trusted (they never travel over
    * REST, and a copy could otherwise clear or roll them back and revive ended sessions).
    * An omitted hash preserves the stored hash, revision and stamp on both replace and merge.
    * Credential reads intentionally omit secrets; a metadata round trip is not a password reset.
    * A non-null changed hash still advances the stored revision and stamp.
    */
   @Override
   protected void reconcileServerOwnedState (Datastore datastore, CredentialUserIdPassword value, RefNameContract.WriteMode mode) {
      if (value != null) {
         com.e2eq.framework.model.security.UserRealmRole.requireNoExternalRole(value.getRoles(), "CredentialUserIdPassword");
      }
      if (value == null || value.getId() == null) {
         return;
      }
      CredentialUserIdPassword stored = datastore.find(CredentialUserIdPassword.class)
         .filter(Filters.eq("_id", value.getId()))
         .first();
      if (stored == null) {
         return;
      }
      if (value.getPasswordHash() == null) {
         value.setPasswordHash(stored.getPasswordHash());
      }
      boolean unchanged = java.util.Objects.equals(stored.getPasswordHash(), value.getPasswordHash());
      if (unchanged) {
         value.setHashingAlgorithm(stored.getHashingAlgorithm());
         value.setPasswordRevision(stored.getPasswordRevision());
         value.setPasswordChangedAt(stored.getPasswordChangedAt());
      } else {
         value.setPasswordRevision(stored.currentPasswordRevision() + 1);
         value.setPasswordChangedAt(new java.util.Date());
      }
   }

   @Override
   protected void validateFieldUpdate (String requestedPath, Object value) {
      if (requestedPath != null && (requestedPath.equals("roles") || requestedPath.startsWith("roles."))) {
         com.e2eq.framework.model.security.UserRealmRole.requireNoExternalRoleValue(value, "CredentialUserIdPassword");
      }
   }

   @Override
   public CloseableIterator<CredentialUserIdPassword> getStreamByQuery (int skip, int limit, @Nullable String query, @Nullable List<SortField> sortFields, @Nullable List<ProjectionField> projectionFields) {
      return  super.getStreamByQuery(morphiaDataStoreWrapper.getDataStore(envConfigUtils.getSystemRealm()), skip, limit, query, sortFields, projectionFields);
   }

   @Override
   public long delete (CredentialUserIdPassword obj) throws ReferentialIntegrityViolationException {
      return  super.delete(envConfigUtils.getSystemRealm(), obj);
   }

   @Override
   public long delete (@org.jetbrains.annotations.NotNull(value = "ObjectId is required to be non null") ObjectId id) throws ReferentialIntegrityViolationException {
      return delete(envConfigUtils.getSystemRealm(), id);
   }

   @Override
   public long updateActiveStatus (ObjectId id, ActiveStatus activeStatus) {
      return super.updateActiveStatus(morphiaDataStoreWrapper.getDataStore(envConfigUtils.getSystemRealm()), id, activeStatus);
   }

   @Override
   public long updateActiveStatus(String realmId, String id, ActiveStatus activeStatus) {
      return super.updateActiveStatus(realmId, id, activeStatus);
   }

   @Override
   public long update (@org.jetbrains.annotations.NotNull ObjectId id, @org.jetbrains.annotations.NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
      return super.update(morphiaDataStoreWrapper.getDataStore(envConfigUtils.getSystemRealm()), id, pairs);
   }

   @Override
   public CredentialUserIdPassword merge (@org.jetbrains.annotations.NotNull CredentialUserIdPassword entity) {
      return super.merge(morphiaDataStoreWrapper.getDataStore(envConfigUtils.getSystemRealm()), entity);
   }

   /**
    * by default save to the configured system realm not the users realm.
    * @param entities
    * @return
    */
   @Override
   public List<CredentialUserIdPassword> save(List<CredentialUserIdPassword> entities) {
      return this.save(morphiaDataStoreWrapper.getDataStore(envConfigUtils.getSystemRealm()),entities);
   }

   @Override
   public Optional<CredentialUserIdPassword> findById (@org.jetbrains.annotations.NotNull ObjectId id) {
      return super.findById(id, envConfigUtils.getSystemRealm());
   }

   @Override
   public Optional<CredentialUserIdPassword> findByRefName (@org.jetbrains.annotations.NotNull String refName) {
      return super.findByRefName(refName, envConfigUtils.getSystemRealm());
   }

   @Override
   public List<CredentialUserIdPassword> getAllList () {
      return this.getAllList(morphiaDataStoreWrapper.getDataStore(envConfigUtils.getSystemRealm()));
   }

   @Override
   public List<CredentialUserIdPassword> getListByQuery(int skip, int limit, @Nullable String query, List<SortField> sortFields, @Nullable List<ProjectionField> projectionFields) {
      return getListByQuery(morphiaDataStoreWrapper.getDataStore(envConfigUtils.getSystemRealm()), skip, limit, query, sortFields, projectionFields);
   }
   @Override
   public List<CredentialUserIdPassword> getListFromReferences(List<EntityReference> references) {
      return getListFromReferences(morphiaDataStoreWrapper.getDataStore(envConfigUtils.getSystemRealm()), references);
   }
}
