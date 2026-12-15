package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.security.runtime.RuleFilterComposition;
import com.e2eq.framework.security.runtime.SecuredQuery;
import com.e2eq.framework.annotations.StateGraph;
import com.e2eq.framework.annotations.Stateful;
import com.e2eq.framework.annotations.TrackReferences;
import com.e2eq.framework.model.persistent.InvalidStateTransitionException;
import com.e2eq.framework.exceptions.ReferentialIntegrityViolationException;
import com.e2eq.framework.model.persistent.StateNode;
import com.e2eq.framework.model.persistent.base.*;
import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler;
import com.e2eq.framework.model.persistent.morphia.metadata.DefaultMetadataRegistry;
import com.e2eq.framework.model.persistent.morphia.metadata.JoinSpec;
import com.e2eq.framework.model.persistent.morphia.planner.LogicalPlan;
import com.e2eq.framework.model.persistent.morphia.planner.PlannedQuery;
import com.e2eq.framework.model.persistent.morphia.planner.PlannerResult;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.rest.models.UIAction;
import com.e2eq.framework.rest.models.UIActionList;
import com.e2eq.framework.rest.models.Collection;
import com.e2eq.framework.security.runtime.RuleContext;
import com.fasterxml.jackson.module.jsonSchema.jakarta.JsonSchema;
import com.google.common.reflect.TypeToken;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.CollationStrength;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import dev.morphia.Datastore;
import dev.morphia.MorphiaDatastore;
import dev.morphia.UpdateOptions;
import dev.morphia.annotations.Reference;
import dev.morphia.mapping.Mapper;
import dev.morphia.mapping.codec.pojo.EntityModel;
import dev.morphia.mapping.codec.pojo.PropertyModel;
import dev.morphia.query.*;
import dev.morphia.query.filters.Filter;
import dev.morphia.query.filters.Filters;
import dev.morphia.query.updates.UpdateOperator;
import dev.morphia.query.updates.UpdateOperators;
import dev.morphia.transactions.MorphiaSession;
import io.quarkus.logging.Log;
import io.quarkus.qute.i18n.MessageTemplateLocator;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.ws.rs.NotSupportedException;
import jakarta.ws.rs.PathParam;
import org.apache.commons.lang3.NotImplementedException;
import org.apache.commons.lang3.tuple.Pair;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import jakarta.enterprise.inject.Instance;

import java.lang.reflect.Field;
import java.util.*;
import java.util.stream.Collectors;

import static dev.morphia.query.Sort.ascending;
import static dev.morphia.query.Sort.descending;

/**
 * This is a base class that implements base functionality using Morphia as
 * the library to store classes in Mongodb
 *
 * @param <T> The model class this repo will use.
 */
public  abstract class MorphiaRepo<T extends UnversionedBaseModel> implements BaseMorphiaRepo<T> {

    @Inject
    protected Instance<PostPersistHook> postPersistHooks;

    @Inject
    protected Instance<PreDeleteHook> preDeleteHooks;

    @Inject
    protected Instance<PostDeleteHook> postDeleteHooks;

    @ConfigProperty(name = "ontology.auto-materialize", defaultValue = "true")
    protected boolean autoMaterialize;

    // Opt-in MongoDB collation applied to server-side list/aggregation sorts.
    // Empty locale disables collation and preserves upstream binary-order behavior.
    // Downstreams (e.g. Movista, MOV-12188) set locale=en, strength=2 (SECONDARY)
    // to get case-insensitive text sorting for AG Grid list grids.
    @ConfigProperty(name = "quantum.sort.collation.locale")
    protected Optional<String> sortCollationLocale = Optional.empty();

    @ConfigProperty(name = "quantum.sort.collation.strength", defaultValue = "2")
    protected int sortCollationStrength;

    private volatile Collation cachedSortCollation;
    private volatile boolean sortCollationResolved;

    private void callPostPersistHooks(String realmId, Object entity) {
        lifecycleHooks().callPostPersistHooks(realmId, entity);
    }

    private void callPreDeleteHooks(String realmId, Object entity) {
        lifecycleHooks().callPreDeleteHooks(realmId, entity);
    }

    private void callPostDeleteHooks(String realmId, Class<?> entityClass, String idAsString) {
        lifecycleHooks().callPostDeleteHooks(realmId, entityClass, idAsString);
    }

    /**
     * Check if a field has the OntologyProperty annotation without requiring
     * the ontology module as a compile-time dependency.
     */
    private static boolean hasOntologyPropertyAnnotation(java.lang.reflect.Field field) {
        for (java.lang.annotation.Annotation ann : field.getAnnotations()) {
            if (ann.annotationType().getName().equals("com.e2eq.ontology.annotations.OntologyProperty")) {
                return true;
            }
        }
        return false;
    }

    @Inject
    protected MorphiaDataStoreWrapper morphiaDataStoreWrapper;

    @Inject
    protected RuleContext ruleContext;

    @Inject
    protected SecurityIdentity securityIdentity;

    @Inject
    protected CredentialRepo credentialRepo;

    @Inject
    protected com.e2eq.framework.util.EnvConfigUtils envConfigUtils;

    @Inject
    protected com.e2eq.framework.util.SecurityUtils securityUtils;

   @ConfigProperty(name = "quantum.realmConfig.defaultRealm"  )
   protected String defaultRealm;

   @Inject
   protected ReceivingApplication receivingApplication;

   private TypeToken<T> paramClazz = new TypeToken<>(getClass()) {};
   private transient volatile RepoLifecycleHooks cachedLifecycleHooks;
   private transient volatile RepoSecurityContextResolver cachedSecurityContextResolver;
   private transient volatile RepoSecurityFilterBuilder cachedSecurityFilterBuilder;

    @Inject
    protected MessageTemplateLocator messageTemplateLocator;

    @Inject
    protected StateGraphManager stateGraphManager;

    private void ensureSecurityContextFromIdentity() {
        securityContextResolver().ensureSecurityContextFromIdentity();
    }

    public String getSecurityContextRealmId() {
        return securityContextResolver().getSecurityContextRealmId();
    }

    /** Storage routing only: does not alter the principal or resource used for rule filters. */
    protected String resolveStorageRealm(String requestedRealm) {
        return requestedRealm;
    }

    protected MorphiaDatastore repositoryDataStore(String requestedRealm) {
        return morphiaDataStoreWrapper.getDataStore(resolveStorageRealm(requestedRealm));
    }

    @Override
    public MorphiaDataStoreWrapper getMorphiaDataStoreWrapper () {
       return morphiaDataStoreWrapper;
    }

    @Override
    public MorphiaDatastore getMorphiaDataStore() {
       return repositoryDataStore(getSecurityContextRealmId());
    }

    @Override
    public String getDatabaseName () {
       return repositoryDataStore(getSecurityContextRealmId()).getDatabase().getName();
    }

    /**
     * Returns the security rule filters for {@code modelClass} conjoined with {@code filters} as ONE
     * explicit {@code $and} (see {@link RuleFilterComposition}).
     *
     * <p>Contract: every caller filter must be in {@code filters}. Apply the result with a single
     * {@code Query.filter(...)} call and do not chain further {@code .filter(...)} calls onto that
     * query: how Morphia merges a later filter that shares a top-level key with the secured
     * {@code $and} is a Morphia implementation detail, not a security guarantee. To add filters
     * after the query is opened, use {@link #securedQuery(Datastore, List)}, whose
     * {@code filter(...)} always conjoins with the secured clause.</p>
     */
    public Filter[] getFilterArray(@NotNull List<Filter> filters, Class<? extends UnversionedBaseModel> modelClass) {
        return securityFilterBuilder().getFilterArray(filters, modelClass);
    }

    /**
     * Opens a query on this repository's entity that applies the security rule filters and
     * {@code callerFilters} as one {@code $and}. Filters chained onto the returned query with
     * {@code .filter(...)} are added as further clauses of that same {@code $and}, so neither a
     * caller {@code $and}, an {@code $or} nor a filter on a rule's own field can replace or merge
     * into the rule filters.
     *
     * @param datastore     the realm's datastore
     * @param callerFilters caller filters; may be empty, never modified
     * @return the secured query; rule evaluation happens now, against the current security context
     */
    public SecuredQuery<T> securedQuery(@NotNull Datastore datastore, @NotNull List<Filter> callerFilters) {
        Filter[] secured = getFilterArray(new ArrayList<>(callerFilters), getPersistentClass());
        return new SecuredQuery<>(() -> datastore.find(getPersistentClass()), secured);
    }

    /** {@link #securedQuery(Datastore, List)} on the datastore of {@code realm}. */
    public SecuredQuery<T> securedQuery(@NotNull String realm, @NotNull List<Filter> callerFilters) {
        return securedQuery(repositoryDataStore(realm), callerFilters);
    }

    private RepoLifecycleHooks lifecycleHooks() {
        RepoLifecycleHooks hooks = cachedLifecycleHooks;
        if (hooks == null) {
            hooks = new RepoLifecycleHooks(autoMaterialize, postPersistHooks, preDeleteHooks, postDeleteHooks);
            cachedLifecycleHooks = hooks;
        }
        return hooks;
    }

    private RepoSecurityContextResolver securityContextResolver() {
        RepoSecurityContextResolver resolver = cachedSecurityContextResolver;
        if (resolver == null) {
            resolver = new RepoSecurityContextResolver(securityIdentity, credentialRepo, envConfigUtils, ruleContext,
                    defaultRealm, receivingApplication == null ? null : receivingApplication.applicationId(),
                    receivingApplication == null ? null : receivingApplication.identityAuthorityApplicationId());
            cachedSecurityContextResolver = resolver;
        }
        return resolver;
    }

    private RepoSecurityFilterBuilder securityFilterBuilder() {
        RepoSecurityFilterBuilder builder = cachedSecurityFilterBuilder;
        if (builder == null) {
            builder = new RepoSecurityFilterBuilder(securityContextResolver(), ruleContext);
            cachedSecurityFilterBuilder = builder;
        }
        return builder;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Class<T> getPersistentClass() {
        return (Class<T>) paramClazz.getRawType();
    }

    @Override
    public void ensureIndexes (String realmId, String collection) {
      Objects.requireNonNull(realmId, "RealmId cannot be null");
      Objects.requireNonNull(collection, "Collection cannot be null");
      repositoryDataStore(realmId).ensureIndexes(getPersistentClass());
   }





    @Override
    public Optional<T> findById(@NotNull String id) {
        ObjectId oid = new ObjectId(id);
        return findById(oid);
    }

   @Override
   public Optional<T> findById (@NotNull String id, boolean ignoreRules) {
       ObjectId oid = new ObjectId(id);
      return this.findById(repositoryDataStore(getSecurityContextRealmId()), oid, ignoreRules);
   }

   @Override
   public Optional<T> findById(@NotNull String id, @NotNull String realmId) {
      ObjectId oid = new ObjectId(id);
      return findById(oid, realmId);
   }


    @Override
    public Optional<T> findById(@NotNull ObjectId id) {
        return findById(repositoryDataStore(getSecurityContextRealmId()), id);
    }

   @Override
   public Optional<T> findById (@NotNull ObjectId id, String realmId) {
      return findById(repositoryDataStore(realmId), id, false);
   }

   @Override
   public Optional<T> findById (@NotNull ObjectId id, String realmId, boolean ignoreRules) {
       return findById(repositoryDataStore(realmId), id, ignoreRules);
   }

   @Override
   public Optional<T> findById(@NotNull Datastore datastore, @NotNull ObjectId id) {
      return findById(datastore, id, false);
   }

    @Override
    public Optional<T> findById(@NotNull Datastore datastore, @NotNull ObjectId id, boolean ignoreRules) {
        List<Filter> filters = new ArrayList<>();
        filters.add(Filters.eq("_id", id));
        // Add filters based upon rule and resourceContext;
       Filter[] qfilters = new Filter[1];
       if (!ignoreRules) {
          qfilters = getFilterArray(filters, getPersistentClass());
       } else {
          qfilters = filters.toArray(qfilters);
       }

         Query<T> query = datastore.find(getPersistentClass()).filter(qfilters);
         FindOptions findOptions = ignoreRules
                 ? new FindOptions()
                 : buildFindOptions(0, 1, null, null);
         T obj = query.first(findOptions);

        if (obj != null) {
            UIActionList uiActions = obj.calculateStateBasedUIActions();
            obj.setActionList(uiActions);
            obj.setModelSourceRealm(datastore.getDatabase().getName());
        }
        return Optional.ofNullable(obj);
    }

    @Override
    public Optional<T> findByRefName(@NotNull String refName) {
        return findByRefName(repositoryDataStore(getSecurityContextRealmId()), refName);
    }


   @Override
   public Optional<T> findByRefName (@NotNull String refName, String realmId) {
      return findByRefName(repositoryDataStore(realmId), refName);
   }

   @Override
   public Optional<T> findByRefName(@NotNull Datastore datastore, @NotNull String refName) {
      return findByRefName(datastore, refName, false);
   }


    @Override
    public Optional<T> findByRefName(@NotNull Datastore datastore, @NotNull String refName, boolean ignoreRules) {
        Objects.requireNonNull(refName, "the refName can not be null");

        List<Filter> filters = new ArrayList<>();
        filters.add(Filters.eq("refName", refName));
        // Add filters based upon rule and resourceContext;
       Filter[] qfilters = new Filter[1];;
       if (!ignoreRules) {
          qfilters = getFilterArray(filters, getPersistentClass());
       } else {
          qfilters = filters.toArray(qfilters);
       }

         Query<T> query = datastore.find(getPersistentClass()).filter(qfilters);
         FindOptions findOptions = ignoreRules
                 ? new FindOptions()
                 : buildFindOptions(0, 1, null, null);
         T obj = query.first(findOptions);

        if (obj != null) {
            UIActionList uiActions = obj.calculateStateBasedUIActions();
            obj.setActionList(uiActions);
            obj.setModelSourceRealm(datastore.getDatabase().getName());
        }

        return Optional.ofNullable(obj);
    }



    @Override
    public JsonSchema getSchema() {
       throw new NotImplementedException("Not implemented");
    }

    @Override
    public List<T> getAllList() {
        return this.getAllList(repositoryDataStore(getSecurityContextRealmId()));
    }

    @Override
    public List<T> getAllList (String realmId) {
      return this.getAllList(repositoryDataStore(realmId));
   }

    @Override
    public List<T> getAllList(Datastore datastore) {
        return this.getList(datastore,0, 0,  null, null);
    }

    @Override
    public List<T> getListByQuery(int skip, int limit, @Nullable String query) {
        return this.getListByQuery(skip, limit, query, null, null);
    }


    @Override
    public List<EntityReference> getEntityReferenceListByQuery(int skip, int limit, @Nullable String query, @Nullable List<SortField> sortFields) {
        return this.getEntityReferenceListByQuery(repositoryDataStore(getSecurityContextRealmId()), skip, limit, query, sortFields);
    }

    @Override
    public List<EntityReference> getEntityReferenceListByQuery(String realmId, int skip, int limit, @Nullable String query, @Nullable List<SortField> sortFields) {
        return this.getEntityReferenceListByQuery(repositoryDataStore(realmId),skip, limit, query, sortFields);
    }

    @Override
    public List<EntityReference> getEntityReferenceListByQuery(Datastore datastore, int skip, int limit, @Nullable String query, List<SortField> sortFields) {
        if (skip < 0 ) {
            throw new IllegalArgumentException("skip and or limit can not be negative");
        }

        List<Filter> filters = new ArrayList<>();
        filters = securityFilterBuilder().buildSecuredFilters(filters, getPersistentClass());

        MorphiaCursor<T> cursor;
        List<ProjectionField> projectionFields = new ArrayList<>();
        projectionFields.add(new ProjectionField( "refName", ProjectionField.ProjectionType.INCLUDE));
        projectionFields.add(new ProjectionField( "id", ProjectionField.ProjectionType.INCLUDE));
        projectionFields.add(new ProjectionField( "displayName", ProjectionField.ProjectionType.INCLUDE));

        FindOptions findOptions = buildFindOptions(skip, limit, sortFields, projectionFields);

        if (query != null && !query.isEmpty()) {
            String cleanQuery = query.trim();
            if (!cleanQuery.isEmpty()) {
                Filter filter = MorphiaUtils.convertToFilter(query, getPersistentClass());
                filters.add(Filters.and(filter));
            }
            cursor = datastore.find(getPersistentClass())
                    .filter(RuleFilterComposition.conjoin(filters))
                    .iterator(findOptions);
        } else {
            cursor = datastore.find(getPersistentClass())
                    .filter(RuleFilterComposition.conjoin(filters))
                    .iterator(findOptions);
        }

        List<EntityReference> list = new ArrayList<>();
        String realmId = datastore.getDatabase().getName();
        try (cursor) {
            EntityReference entityReference;
            for (T model : cursor.toList()) {
                UIActionList uiActions = model.calculateStateBasedUIActions();
                model.setActionList(uiActions);
                model.setModelSourceRealm(realmId);
                entityReference = model.createEntityReference();
                list.add(entityReference);
            }
        }

        return list;
    }
    @Override
    public List<T> getListFromReferences(List<EntityReference> references) {
        return getListFromReferences(repositoryDataStore(getSecurityContextRealmId()), references);
    }

    @Override
    public List<T> getListFromReferences(String realmId, List<EntityReference> references) {
        return getListFromReferences(repositoryDataStore(realmId), references);
    }
    @Override
    public List<T> getListFromReferences(Datastore datastore, List<EntityReference> references) {
        // Create a list of refNames
        List<String> refNames = references.stream().map(EntityReference::getEntityRefName).collect(Collectors.toList());
        return getListFromRefNames(datastore, refNames);
    }

    protected List<Sort> convertToSort(@NotNull List<SortField> sortFields) {
        List<Sort> sorts = new ArrayList<>();
        if (!sortFields.isEmpty()) {
            for (SortField sortField : sortFields) {
                if (sortField.getSortDirection().equals(SortField.SortDirection.DESC)) {
                    sorts.add(descending(sortField.getFieldName()));
                } else {
                    sorts.add(ascending(sortField.getFieldName()));
                }
            }
        }
        return sorts;
    }

    protected FindOptions convertToProjection(FindOptions options, @NotNull List<ProjectionField> projectionFields) {
        List<String> includedFields = new ArrayList<>();
        List<String> excludedFields = new ArrayList<>();
        for (ProjectionField projectionField : projectionFields) {
            if (projectionField.getProjectionType().equals(ProjectionField.ProjectionType.INCLUDE)) {
                includedFields.add(projectionField.getFieldName());
            } else {
                excludedFields.add(projectionField.getFieldName());
            }
        }
        if (!includedFields.isEmpty()) {
            options.projection().include(includedFields.toArray(new String[includedFields.size()]));
        }
        if (!excludedFields.isEmpty()) {
            options.projection().exclude(excludedFields.toArray(new String[excludedFields.size()]));
        }

        return options;
    }

    protected FindOptions buildFindOptions(int skip, int limit, List<SortField> sortFields, List<ProjectionField> projectionFields) {
        FindOptions findOptions = new FindOptions();

        if (skip > 0) {
            findOptions.skip(skip);
        }

        if (limit > 0) {
            findOptions.limit(limit);
        }

        if (sortFields != null && !sortFields.isEmpty()) {
            List<Sort> sorts = convertToSort(sortFields);
            findOptions.sort(sorts.toArray(new Sort[sorts.size()]));
            Collation sortCollation = getSortCollation();
            if (sortCollation != null) {
                findOptions.collation(sortCollation);
            }
        }

        // Field-level policy (deny-wins): excluded paths are removed at the
        // datastore so the data never leaves Mongo. Mongo cannot mix include
        // and exclude projections, so policy composes differently per case:
        // no caller projection -> apply policy paths as excludes; caller
        // include-projection -> drop policy paths from the include list
        // (exclusion wins); caller exclude-projection -> union with policy.
        java.util.Set<String> policyExcluded = securityFilterBuilder().buildExcludedFieldPaths();

         List<ProjectionField> effectiveProjection = projectionFields;
         boolean callerIncludes = projectionFields != null && projectionFields.stream().anyMatch(pf ->
                 pf.getProjectionType() == ProjectionField.ProjectionType.INCLUDE);
         if (!policyExcluded.isEmpty() && projectionFields != null && !projectionFields.isEmpty()) {
             effectiveProjection = new ArrayList<>();
             for (ProjectionField pf : projectionFields) {
                 if (pf.getProjectionType() == ProjectionField.ProjectionType.INCLUDE
                         && policyExcluded.stream().anyMatch(path -> pathsOverlap(pf.getFieldName(), path))) {
                     continue; // policy exclusion wins over exact, parent, or child includes
                 }
                 effectiveProjection.add(pf);
             }
             if (!callerIncludes) {
                 for (String path : policyExcluded) {
                     boolean alreadyExcluded = effectiveProjection.stream().anyMatch(pf ->
                             pf.getProjectionType() == ProjectionField.ProjectionType.EXCLUDE
                                     && Objects.equals(pf.getFieldName(), path));
                     if (!alreadyExcluded) {
                         effectiveProjection.add(new ProjectionField(path, ProjectionField.ProjectionType.EXCLUDE));
                     }
                 }
             }
         }

         if (callerIncludes && (effectiveProjection == null || effectiveProjection.isEmpty())) {
             // Never turn an emptied include projection into an unrestricted read.
             findOptions.projection().include("_id");
         } else if (effectiveProjection != null && !effectiveProjection.isEmpty()) {
             findOptions.projection().knownFields();
             findOptions = convertToProjection(findOptions, effectiveProjection);
        } else if (!policyExcluded.isEmpty()) {
            findOptions.projection().exclude(policyExcluded.toArray(new String[0]));
        }

         return findOptions;
     }

     private static boolean pathsOverlap(String requestedPath, String excludedPath) {
         if (requestedPath == null || excludedPath == null) {
             return false;
         }
         return requestedPath.equals(excludedPath)
                 || requestedPath.startsWith(excludedPath + ".")
                 || excludedPath.startsWith(requestedPath + ".");
     }

    /**
     * Default {@link BaseMorphiaRepo#getSortCollation()} implementation
     * that reads {@code quantum.sort.collation.locale} and
     * {@code quantum.sort.collation.strength} config properties; a blank
     * locale disables collation (upstream default). An out-of-range strength
     * value is logged at WARN and treated as disabled rather than throwing.
     *
     * <p>Subclasses may override to supply a fixed policy independent of
     * configuration; the aggregation/expand path in
     * {@code OntologyAwareResource} delegates to this method so an override
     * applies to both {@code find().sort(...)} and aggregation sorts.
     */
    @Override
    public Collation getSortCollation() {
        if (!sortCollationResolved) {
            synchronized (this) {
                if (!sortCollationResolved) {
                    cachedSortCollation = buildSortCollation();
                    sortCollationResolved = true;
                }
            }
        }
        return cachedSortCollation;
    }

    private Collation buildSortCollation() {
        String locale = sortCollationLocale == null ? null : sortCollationLocale.orElse(null);
        if (locale == null || locale.isBlank()) {
            return null;
        }
        try {
            return Collation.builder()
                    .locale(locale)
                    .collationStrength(CollationStrength.fromInt(sortCollationStrength))
                    .build();
        } catch (IllegalArgumentException ex) {
            Log.warnf(
                    "Invalid quantum.sort.collation.strength=%d for locale=%s; disabling sort collation. Valid range is 1-5 (PRIMARY..IDENTICAL).",
                    sortCollationStrength, locale);
            return null;
        }
    }

    @Override
    public CloseableIterator<T> getStreamByQuery(Datastore datastore, int skip, int limit, @Nullable String query, @Nullable List<SortField> sortFields, @Nullable List<ProjectionField> projectionFields) {
        if (skip < 0) {
            throw new IllegalArgumentException("skip cannot be negative");
        }

        List<Filter> filters = new ArrayList<>();
        filters = securityFilterBuilder().buildSecuredFilters(filters, getPersistentClass());

        FindOptions findOptions = buildFindOptions(skip, limit, sortFields, projectionFields);

        if (query != null && !query.isEmpty()) {
            String cleanQuery = query.trim();
            if (!cleanQuery.isEmpty()) {
                Filter filter = MorphiaUtils.convertToFilter(query, getPersistentClass());
                filters.add(Filters.and(filter));
            }
        }

        MorphiaCursor<T> cursor = datastore.find(getPersistentClass())
                .filter(RuleFilterComposition.conjoin(filters))
                .iterator(findOptions);

        return new CloseableIterator<>() {
            private static final int BATCH_SIZE = 1000; // Adjust this value as needed
            private final List<T> batch = new ArrayList<>(BATCH_SIZE);
            private int currentIndex = 0;

            @Override
            public void close() {
                cursor.close();
            }

            @Override
            public boolean hasNext() {
                if (currentIndex < batch.size()) {
                    return true;
                }
                return fetchNextBatch();
            }

            @Override
            public T next() {
                if (currentIndex >= batch.size() && !fetchNextBatch()) {
                    return null;
                }
                T model = batch.get(currentIndex++);
                processModel(model);
                return model;
            }

            private boolean fetchNextBatch() {
                batch.clear();
                currentIndex = 0;
                for (int i = 0; i < BATCH_SIZE && cursor.hasNext(); i++) {
                    batch.add(cursor.next());
                }
                return !batch.isEmpty();
            }

            private void processModel(T model) {
                if (model != null) {
                    UIActionList uiActions = model.calculateStateBasedUIActions();
                    model.setActionList(uiActions);
                }
            }
        };
    }

    @Override
    public List<T> getListByQuery(@NotNull Datastore datastore, int skip, int limit, @Nullable String query, @Nullable List<SortField> sortFields, @Nullable List<ProjectionField> projectionFields) {

        if (skip < 0 ) {
            throw new IllegalArgumentException("skip and or limit can not be negative");
        }

        List<Filter> filters = new ArrayList<>();
        filters = securityFilterBuilder().buildSecuredFilters(filters, getPersistentClass());


        MorphiaCursor<T> cursor;

        FindOptions findOptions = buildFindOptions(skip, limit, sortFields, projectionFields);

        if (query != null && !query.isEmpty()) {
            String cleanQuery = query.trim();
            if (!cleanQuery.isEmpty()) {
                Filter filter = MorphiaUtils.convertToFilter(query, getPersistentClass());
                filters.add(Filters.and(filter));
                Log.debugf("Running with filters:%s", filters.stream().map(Filter::toString).collect(Collectors.joining(",")));

            }
            cursor = datastore.find(getPersistentClass())
                    .filter(RuleFilterComposition.conjoin(filters))
                    .iterator(findOptions);
        } else {
            cursor = datastore.find(getPersistentClass())
                    .filter(RuleFilterComposition.conjoin(filters))
                    .iterator(findOptions);
        }

        List<T> list = new ArrayList<>();
        String realm = datastore.getDatabase().getName();
        try (cursor) {
            for (T model : cursor.toList()) {
                UIActionList uiActions = model.calculateStateBasedUIActions();
                model.setActionList(uiActions);
                model.setModelSourceRealm(realm);
                list.add(model);
            }
        }

        return list;
    }

    @Override
    public List<Document> getSecuredAggregationDocuments(
            @Nullable String realmId,
            int skip,
            int limit,
            @NotNull String query,
            @Nullable List<SortField> sortFields,
            @Nullable List<ProjectionField> projectionFields) {
        if (skip < 0 || limit < 0) {
            throw new IllegalArgumentException("skip and limit cannot be negative for aggregation");
        }
        Objects.requireNonNull(query, "aggregation query cannot be null");
        Datastore datastore = repositoryDataStore(
                realmId == null || realmId.isBlank() ? getSecurityContextRealmId() : realmId);
        if (!(datastore instanceof MorphiaDatastore morphiaDatastore)) {
            throw new IllegalStateException("Governed aggregation requires a MorphiaDatastore");
        }

        List<LogicalPlan.SortSpec.Field> plannerSort = sortFields == null ? null : sortFields.stream()
                .map(field -> new LogicalPlan.SortSpec.Field(
                        field.getFieldName(),
                        field.getSortDirection() == SortField.SortDirection.DESC ? -1 : 1))
                .toList();
        PlannedQuery planned = MorphiaUtils.convertToPlannedQuery(
                query, getPersistentClass(), limit, skip, plannerSort);
        if (planned.getMode() != PlannerResult.Mode.AGGREGATION) {
            throw new IllegalArgumentException("Query does not contain a valid expand(...) or expand(@relation) operation");
        }

        List<Document> pipeline = new ArrayList<>();
        for (Bson stage : planned.getAggregation()) {
            if (!(stage instanceof Document document)) {
                throw new IllegalStateException("Aggregation compiler emitted an unsupported stage type: "
                        + stage.getClass().getName());
            }
            if (!document.containsKey("$plannedExpandPaths")) {
                pipeline.add(new Document(document));
            }
        }

        MongoAggregationCompiler filterCompiler = new MongoAggregationCompiler(morphiaDatastore);
        Document rootPolicyMatch = compilePolicyMatch(
                filterCompiler,
                securityFilterBuilder().buildSecuredFilters(new ArrayList<>(), getPersistentClass()));
        if (rootPolicyMatch != null && !rootPolicyMatch.isEmpty()) {
            pipeline.add(0, new Document("$match", rootPolicyMatch));
        }

        Map<String, AggregationAccessPolicy> lookupPolicies = resolveLookupPolicies(query, filterCompiler);
        applyLookupPolicies(pipeline, lookupPolicies);
        applyCallerProjection(pipeline, projectionFields);
        appendExclusionProjection(pipeline, securityFilterBuilder().buildExcludedFieldPaths());

        String rootCollection = morphiaDatastore.getMapper()
                .getEntityModel(getPersistentClass()).collectionName();
        List<Document> rows = morphiaDatastore.getDatabase()
                .getCollection(rootCollection)
                .aggregate(new ArrayList<Bson>(pipeline), Document.class)
                .into(new ArrayList<>());
        // expand(@relation): targets are read after the root page, under the target's own policy
        com.e2eq.framework.model.persistent.morphia.planner.RelationExpansion.hydrateIfRequested(
                morphiaDatastore.getDatabase().getName(), getPersistentClass(), rows,
                new com.e2eq.framework.model.persistent.morphia.planner.QueryPlanner()
                        .analyze(query).getRelationExpands());
        return rows;
    }

    private Document compilePolicyMatch(MongoAggregationCompiler compiler, List<Filter> filters) {
        if (filters == null || filters.isEmpty()) {
            return null;
        }
        Filter combined = filters.size() == 1
                ? filters.get(0)
                : Filters.and(filters.toArray(new Filter[0]));
        return compiler.compileMatch(combined);
    }

    private Map<String, AggregationAccessPolicy> resolveLookupPolicies(
            String query, MongoAggregationCompiler compiler) {
        com.e2eq.framework.model.persistent.morphia.planner.QueryPlanner planner =
                new com.e2eq.framework.model.persistent.morphia.planner.QueryPlanner();
        DefaultMetadataRegistry metadata = new DefaultMetadataRegistry();
        Map<String, AggregationAccessPolicy> policies = new LinkedHashMap<>();
        for (String path : planner.analyze(query).getExpandPaths()) {
            JoinSpec join = metadata.resolveJoin(getPersistentClass(), path);
            if (join.fromCollection == null || join.fromCollection.isBlank()
                    || join.targetType == null
                    || !UnversionedBaseModel.class.isAssignableFrom(join.targetType)) {
                throw new SecurityException("Expand path '" + path
                        + "' has no governable target model/collection");
            }
            @SuppressWarnings("unchecked")
            Class<? extends UnversionedBaseModel> targetType =
                    (Class<? extends UnversionedBaseModel>) join.targetType;
            com.e2eq.framework.annotations.FunctionalMapping mapping =
                    targetType.getAnnotation(com.e2eq.framework.annotations.FunctionalMapping.class);
            if (mapping == null) {
                throw new SecurityException("Expand target " + targetType.getName()
                        + " must declare @FunctionalMapping for policy evaluation");
            }
            ResourceContext current = SecurityContext.getResourceContext()
                    .orElseThrow(() -> new SecurityException(
                            "Governed aggregation requires a ResourceContext"));
            ResourceContext targetContext = new ResourceContext.Builder()
                    .withRealm(current.getRealm())
                    .withApplicationId(current.getApplicationId())
                    .withArea(mapping.area())
                    .withFunctionalDomain(mapping.domain())
                    .withAction(current.getAction())
                    .withResourceId(current.getResourceId())
                    .build();
            AggregationAccessPolicy policy;
            try (SecurityCallScope.Scope ignored = SecurityCallScope.openResourceOnly(targetContext)) {
                Document targetMatch = compilePolicyMatch(compiler,
                        securityFilterBuilder().buildSecuredFilters(new ArrayList<>(), targetType));
                Set<String> targetExcluded = new LinkedHashSet<>(
                        securityFilterBuilder().buildExcludedFieldPaths());
                policy = new AggregationAccessPolicy(targetMatch, targetExcluded);
            }
            AggregationAccessPolicy previous = policies.putIfAbsent(join.fromCollection, policy);
            if (previous != null && !previous.equals(policy)) {
                throw new SecurityException("Conflicting policies resolved for expand collection "
                        + join.fromCollection);
            }
        }
        return policies;
    }

    @SuppressWarnings("unchecked")
    private void applyLookupPolicies(
            List<Document> pipeline, Map<String, AggregationAccessPolicy> policies) {
        for (Document stage : pipeline) {
            if (!stage.containsKey("$lookup")) {
                continue;
            }
            Document lookup = stage.get("$lookup", Document.class);
            if (lookup == null) {
                throw new SecurityException("Aggregation contains an invalid $lookup stage");
            }
            String from = lookup.getString("from");
            AggregationAccessPolicy policy = policies.get(from);
            if (from == null || "__unknown__".equals(from) || policy == null) {
                throw new SecurityException("Aggregation lookup target is unresolved or unauthorized: " + from);
            }
            List<Document> lookupPipeline = new ArrayList<>();
            Object existing = lookup.get("pipeline");
            if (existing instanceof List<?> stages) {
                for (Object nested : stages) {
                    if (!(nested instanceof Document document)) {
                        throw new SecurityException("Lookup pipeline contains an unsupported stage");
                    }
                    lookupPipeline.add(new Document(document));
                }
            }
            if (policy.rowMatch() != null && !policy.rowMatch().isEmpty()) {
                Document matchStage = new Document("$match", policy.rowMatch());
                if (!lookupPipeline.contains(matchStage)) {
                    lookupPipeline.add(matchStage);
                }
            }
            if (!policy.excludedFields().isEmpty()) {
                Document projStage = exclusionProjection(policy.excludedFields());
                if (!lookupPipeline.contains(projStage)) {
                    lookupPipeline.add(projStage);
                }
            }
            lookup.put("pipeline", lookupPipeline);
        }
    }

    private void applyCallerProjection(List<Document> pipeline, List<ProjectionField> projectionFields) {
        if (projectionFields == null || projectionFields.isEmpty()) {
            return;
        }
        boolean includeMode = projectionFields.stream().anyMatch(field ->
                field.getProjectionType() == ProjectionField.ProjectionType.INCLUDE);
        Document projection = new Document();
        for (ProjectionField field : projectionFields) {
            if (includeMode && field.getProjectionType() == ProjectionField.ProjectionType.EXCLUDE
                    && !"_id".equals(field.getFieldName())) {
                throw new IllegalArgumentException(
                        "Aggregation projection cannot mix includes with non-_id excludes");
            }
            projection.put(field.getFieldName(),
                    field.getProjectionType() == ProjectionField.ProjectionType.INCLUDE ? 1 : 0);
        }
        if (includeMode && !projection.containsKey("_id")) {
            projection.put("_id", 1);
        }
        pipeline.add(new Document("$project", projection));
    }

    private void appendExclusionProjection(List<Document> pipeline, Set<String> excludedFields) {
        if (excludedFields != null && !excludedFields.isEmpty()) {
            pipeline.add(exclusionProjection(excludedFields));
        }
    }

    private Document exclusionProjection(Set<String> excludedFields) {
        Document projection = new Document();
        excludedFields.forEach(path -> projection.put(path, 0));
        return new Document("$project", projection);
    }

    private record AggregationAccessPolicy(Document rowMatch, Set<String> excludedFields) {
    }

    // Convenience method that uses the default datastore
    @Override
    public CloseableIterator<T> getStreamByQuery(int skip, int limit, @Nullable String query, @Nullable List<SortField> sortFields, @Nullable List<ProjectionField> projectionFields) {
        return getStreamByQuery(repositoryDataStore(getSecurityContextRealmId()), skip, limit, query, sortFields, projectionFields);
    }

   @Override
   public List<T> getListByQuery (String realmId, int skip, int limit, @Nullable String query, List<SortField> sortFields, @Nullable List<ProjectionField> projectionFields) {
      return getListByQuery(repositoryDataStore(realmId), skip, limit, query, sortFields, projectionFields);
   }

    @Override
    public List<T> getListByQuery(int skip, int limit, @Nullable String query, List<SortField> sortFields, @Nullable List<ProjectionField> projectionFields) {
        return getListByQuery(repositoryDataStore(getSecurityContextRealmId()), skip, limit, query, sortFields, projectionFields);
    }

    @Override
    public List<T> getList(int skip, int limit, @Nullable List<Filter> filters, @Nullable List<SortField> sortFields) {
        return getList(repositoryDataStore(getSecurityContextRealmId()), skip, limit, filters, sortFields);
    }

   @Override
   public List<T> getList (String realmId, int skip, int limit, @Nullable List<Filter> filters, @Nullable List<SortField> sortFields) {
      return getList(repositoryDataStore(realmId), skip, limit, filters, sortFields);
   }

    @Override
    public List<T> getList(Datastore datastore, int skip, int limit, @Nullable List<Filter> filters, @Nullable List<SortField> sortFields) {

        if (skip < 0 ) {
            throw new IllegalArgumentException("skip can not be negative");
        }

        if (filters == null) {
            filters = new ArrayList<>();
        }

        FindOptions findOptions = buildFindOptions(skip, limit, sortFields, null);

        // Add filters based upon rule and resourceContext;
        Filter[] filterArray = getFilterArray(filters, getPersistentClass());

        MorphiaCursor<T> cursor;

        cursor = datastore.find(getPersistentClass())
                .filter(filterArray)
                .iterator(findOptions);

        List<T> list = new ArrayList<>();
        String realm = datastore.getDatabase().getName();
        try (cursor) {
            for (T model : cursor.toList()) {
                UIActionList uiActions = model.calculateStateBasedUIActions();
                model.setActionList(uiActions);

                model.setModelSourceRealm(realm);
                list.add(model);
            }
        }

        return list;
    }



   @Override
   public List<T> getListFromIds ( @NotNull(value = "List of objectids can not be null") List<ObjectId> ids) {
      return getListFromIds(getSecurityContextRealmId(),ids);
   }

   @Override
    public List<T> getListFromIds(@NotNull(value = "RealmId can not be null") String realmId,@NotNull(value="List of objectids can not be null") @NotEmpty (message = "list of ids can not be empty") List<ObjectId> ids) {
        return getListFromIds(repositoryDataStore(realmId), ids);
    }

    @Override
    public List<T> getListFromIds(Datastore datastore, @NotNull(value="List of objectids can not be null") @NotEmpty(message = "list of ids can not be empty") List<ObjectId> ids) {
        // get a list using an in clause based upon the ids passed in
        List<Filter> filters = new ArrayList<>();
        filters = securityFilterBuilder().buildSecuredFilters(filters, getPersistentClass());

        filters.add(Filters.in("_id", ids));

         FindOptions findOptions = buildFindOptions(0, -1, null, null);

         Query<T> query = datastore.find(getPersistentClass())
                .filter(RuleFilterComposition.conjoin(filters));

        List<T> list = query.iterator(findOptions).toList();

        String realm = datastore.getDatabase().getName();
        for (T model : list) {
            UIActionList uiActions = model.calculateStateBasedUIActions();
            model.setActionList(uiActions);
            model.setModelSourceRealm(realm);
        }

        return list;
    }


   @Override
   public List<T> getListFromRefNames ( List<String> refNames) {
      return getListFromRefNames(getSecurityContextRealmId(), refNames);
   }

   @Override
    public List<T> getListFromRefNames(String realmId,List<String> refNames) {
        return getListFromRefNames(repositoryDataStore(realmId), refNames);
    }

    @Override
    public List<T> getListFromRefNames(Datastore datastore, List<String> refNames) {
        List<Filter> filters = new ArrayList<>();
        filters = securityFilterBuilder().buildSecuredFilters(filters, getPersistentClass());

        filters.add(Filters.in("refName", refNames));

         FindOptions findOptions = buildFindOptions(0, -1, null, null);
        String realm = datastore.getDatabase().getName();

         Query<T> query = datastore.find(getPersistentClass())
                .filter(RuleFilterComposition.conjoin(filters));

        List<T> list = query.iterator(findOptions).toList();

        for (T model : list) {
            UIActionList uiActions = model.calculateStateBasedUIActions();
            model.setActionList(uiActions);
            model.setModelSourceRealm(realm);
        }

        return list;
    }


   @Override
   public long getCount ( @Nullable String filter) {
      return getCount(getSecurityContextRealmId(), filter);
   }

   @Override
    public long getCount(@NotNull(value="realmId can not be null") String realmId, @Nullable String query) {
        return getCount(repositoryDataStore(realmId), query);
    }


    @Override
    public long getCount(Datastore datastore, @Nullable String query) {
        List<Filter> filters = new ArrayList<>();
        filters = securityFilterBuilder().buildSecuredFilters(filters, getPersistentClass());

        if (query != null && !query.isEmpty()) {
            String cleanQuery = query.trim();
            if (!cleanQuery.isEmpty()) {
                Filter filter = MorphiaUtils.convertToFilter(query, getPersistentClass());
                filters.add(Filters.and(filter));
            }
        }
        long count = datastore.find(getPersistentClass())
                .filter(RuleFilterComposition.conjoin(filters))
                .count();
        return count;
    }

    // Update / Write based api/s
    // TODO consider breaking this apart into to seperate classes and injecting them separately so you can
    // have different implementations for read vs. write.

    public MorphiaSession startSession(String realm) {
        return repositoryDataStore(realm).startSession();
    }

    protected void setDefaultValues(T model) {
        if (model.getId() == null) {
            model.setId(new ObjectId());
        }

        // A refName that is not given defaults to the ObjectId, canonical types included (RefNameContract allows it)
        if (model.getRefName() == null || model.getRefName().trim().isEmpty()) {
            model.setRefName (model.getId().toString());
        }

        if (model.getDisplayName() == null) {
            model.setDisplayName(model.getRefName());
        }
    }

   protected void validateStateTransitions(Datastore datastore, @Valid T value) throws InvalidStateTransitionException, IllegalAccessException {
      // If the entity has an ID, it's an update; fetch the existing entity
      if (!value.isSkipValidation() && value.getId() != null ){
         Optional<T> existingEntityOpt = findById(datastore, value.getId());
         if (existingEntityOpt.isPresent()) {
            T existingEntity = existingEntityOpt.get();
            validateStateFields(value, existingEntity);
         } else {
            throw new IllegalStateException("Entity with ID " + value.getId() + " not found for update");
         }
      } else if (!value.isSkipValidation()) {
         // For new entities, validate that initial states are valid
         validateInitialStates(value);
      }
   }

   private void validateStateFields(T newEntity, T existingEntity) throws IllegalAccessException, InvalidStateTransitionException {
      if (!existingEntity.isSkipValidation() &&
             existingEntity.getClass().getAnnotation(Stateful.class) !=null)
         for (Field field : getAllFields(newEntity.getClass())) {
            StateGraph stateGraph = field.getAnnotation(StateGraph.class);
            if (stateGraph != null) {
               field.setAccessible(true);
               Object newValue = field.get(newEntity);
               Object currentValue = field.get(existingEntity);
               String newState = StateGraphManager.stateName(newValue);
               String currentState = StateGraphManager.stateName(currentValue);
               if (newValue != null && !Objects.equals(currentState, newState)) {
                  stateGraphManager.validateTransition(
                     stateGraph.graphName(),
                     currentState,
                     newState
                  );
               }
            }
         }
   }

   private void validateInitialStates(T entity) throws IllegalAccessException, InvalidStateTransitionException {
       // check if the entity type is annotated with Stateful annotation
       if (entity.getClass().getAnnotation(Stateful.class) !=null)
          for (Field field : getAllFields(entity.getClass())) {
            StateGraph stateGraph = field.getAnnotation(StateGraph.class);
            if (stateGraph != null) {
               field.setAccessible(true);
               Object newValue = field.get(entity);
               String newState = StateGraphManager.stateName(newValue);
               if (newValue != null) {
                  // Check if the state exists in the graph
                  StringState graph = stateGraphManager.getStateGraphs().get(stateGraph.graphName());
                  if (graph == null) {
                     throw new InvalidStateTransitionException(
                        String.format("State graph %s not configured", stateGraph.graphName()));
                  }
                  if (!graph.getStates().containsKey(newState)) {
                     // create a string of all known initial states
                     String knownInitialStates = graph.getStates().values().stream()
                         .filter(StateNode::isInitialState)
                         .map(StateNode::getState)
                         .collect(Collectors.joining(", "));
                     throw new InvalidStateTransitionException(
                        String.format("Invalid initial state:%s for graph %s. Known initial states:%s",  newState, stateGraph.graphName(), knownInitialStates));
                  }
               }
            }
         }
   }

   private List<Field> getAllFields(Class<?> clazz) {
      List<Field> fields = new ArrayList<>();
      while (clazz != null && clazz != Object.class) {
         fields.addAll(Arrays.asList(clazz.getDeclaredFields()));
         clazz = clazz.getSuperclass();
      }
      return fields;
   }

    public T save(@NotNull MorphiaSession session, @Valid T value) {
        value = prepareWrite(session, value, RefNameContract.WriteMode.REPLACE);
        if (value.getClass().getAnnotation(Stateful.class)!= null) {
           try {
              validateStateTransitions(session, value);
           } catch (InvalidStateTransitionException | IllegalAccessException e) {
              throw new RuntimeException("State transition validation failed", e);
           }
        }
        setDefaultValues(value);
        value.validate();
        T saved = session.save(value);
        callPostPersistHooks(getSecurityContextRealmId(), saved);
        return saved;
    }

    @Override
    public T save(@Valid T value) {
        return save(getSecurityContextRealmId(), value);
    }


    @Override
    public List<T> save(List<T> entities) {
        return save(repositoryDataStore(getSecurityContextRealmId()),entities);
    }

    @Override
    public List<T> save(@NotNull Datastore datastore, List<T> entities) {
       entities = prepareWrites(datastore, entities, RefNameContract.WriteMode.REPLACE);
       entities.forEach(entity -> {
          if (entity.getClass().getAnnotation(Stateful.class)!= null) {
             try {
                validateStateTransitions(datastore, entity);
             } catch (InvalidStateTransitionException | IllegalAccessException e) {
                throw new RuntimeException("State transition validation failed for entity: " + entity.getRefName(), e);
             }
          }
          setDefaultValues(entity);
          entity.validate();
       });
       List<T> saved = datastore.save(entities);
       // invoke hooks for each saved entity
       String realmId = getSecurityContextRealmId();
       for (T e : saved) callPostPersistHooks(realmId, e);
       return saved;
    }

    @Override
    public List<T> save(@NotNull MorphiaSession session, List<T> entities) {
       entities = prepareWrites(session, entities, RefNameContract.WriteMode.REPLACE);
       entities.forEach(entity -> {
          if (entity.getClass().getAnnotation(Stateful.class)!= null) {
             try {
                validateStateTransitions(session, entity);
             } catch (InvalidStateTransitionException | IllegalAccessException e) {
                throw new RuntimeException("State transition validation failed for entity: " + entity.getRefName(), e);
             }
          }
          setDefaultValues(entity);
          entity.validate();
       });

       List<T> saved = session.save(entities);
       String realmId = getSecurityContextRealmId();
       for (T e : saved) callPostPersistHooks(realmId, e);
       return saved;
    }


    @Override
    public T save(@NotNull Datastore datastore, @Valid T value) {
       value = prepareWrite(datastore, value, RefNameContract.WriteMode.REPLACE);
       if (value.getClass().getAnnotation(Stateful.class)!= null) {
          try {
             validateStateTransitions(datastore, value);
          } catch (InvalidStateTransitionException | IllegalAccessException e) {
             throw new RuntimeException("State transition validation failed", e);
          }
       }
        setDefaultValues(value);
       value.validate();
       T saved = datastore.save(value);
       callPostPersistHooks(getSecurityContextRealmId(), saved);
       return saved;
    }

   @Override
   public T save(@NotNull String realmId, @Valid T value) {
      return save(repositoryDataStore(realmId), value);
   }


    /**
     * Remove references in classes from this object by looking for any referenced BaseModel instances
     * @param obj - the object that may reference other classes
     * @param session - the session we are participating in i.e the transaction
     */
    public void removeReferenceConstraint(T obj, MorphiaSession session) {
        Mapper mapper = repositoryDataStore(getSecurityContextRealmId()).getMapper();
        EntityModel mappedClass = mapper.getEntityModel(obj.getClass());

        for (PropertyModel mappedField : mappedClass.getProperties()) {
            if (mappedField.isReference() && mappedField.hasAnnotation(TrackReferences.class)) {
                if (mappedField.getAccessor().get(obj)!= null && BaseModel.class.isAssignableFrom(mappedField.getAccessor().get(obj).getClass())) {
                    BaseModel baseModel = (mappedField.getAccessor().get(obj) != null) ? (BaseModel) mappedField.getAccessor().get(obj) : null;
                    if (baseModel != null) {
                        if (!baseModel.getReferences().contains(obj)) {
                            baseModel.getReferences().remove(obj);
                            session.save(mappedField.getAccessor().get(obj));
                        }
                    }
                } else
                    // if this is a collection of the class that is the same as us ( obj ) then see if its non null and if its annotated to track references
                if (mappedField.getAccessor().get(obj)!=null &&
                        java.util.Collection.class.isAssignableFrom(mappedField.getAccessor().get(obj).getClass()) &&
                  mappedField.hasAnnotation(TrackReferences.class)) {
                    {
                        // if so we need for each item in the collection we  remove the reference to this class
                        java.util.Collection<BaseModel> baseModels = (java.util.Collection<BaseModel>) mappedField.getAccessor().get(obj);
                        if (baseModels != null) {
                            for (BaseModel baseModel : baseModels) {
                                ReferenceEntry entry = new ReferenceEntry(obj.getId(), obj.getClass().getTypeName(),
                                        obj.getRefName());
                                if (baseModel.getReferences().contains(entry)) {
                                    if (!baseModel.getReferences().remove(entry)) {
                                        Log.warn("Reference entry not found in baseModel: " + entry.toString());
                                    }
                                    session.save(baseModel);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Override
    public long delete(T obj) throws ReferentialIntegrityViolationException {
       Objects.requireNonNull(obj, "Null argument passed to delete, api requires a non-null object");
        return delete(getSecurityContextRealmId(), obj);
    }

    @Override
    public long delete(String realmId,T obj) throws ReferentialIntegrityViolationException{
        Objects.requireNonNull(obj, "Null argument passed to delete, api requires a non-null object");
        Objects.requireNonNull(obj.getId(), "Null argument passed to delete, api requires a non-null object id");
      return delete(realmId, obj.getId());
    }

    @Override
    public long delete( @NotNull( value ="ObjectId is required to be non null") ObjectId id) throws ReferentialIntegrityViolationException {
       Objects.requireNonNull(id, "Null ID argument passed to delete, api requires a non-null id");
       return delete(getSecurityContextRealmId(), id);
    }

    @Override
    public long delete (@NotNull String realmId, @NotNull ObjectId id) throws ReferentialIntegrityViolationException {
        Objects.requireNonNull(id, "Null argument passed to delete, api requires a non-null object");
        requireWritable(); // before the pre-delete hooks, which may have effects of their own

        Optional<T> found = this.findById(id, realmId);
        if (found.isEmpty()) return 0;
        try (MorphiaSession session = repositoryDataStore(realmId).startSession()) {
            session.startTransaction();
            try {
                // The session overload validates the complete reference set before deleting.
                T object = found.get();
                callPreDeleteHooks(resolveStorageRealm(realmId), object);
                long deleted = delete(session, object);
                if (deleted > 0) {
                    callPostDeleteHooks(resolveStorageRealm(realmId), object.getClass(),
                            String.valueOf(object.getRefName() != null ? object.getRefName() : object.getId()));
                }
                session.commitTransaction();
                return deleted;
            } catch (RuntimeException | ReferentialIntegrityViolationException failure) {
                session.abortTransaction();
                throw failure;
            }
        }
    }

    @Override
    public long delete(@NotNull(value ="the datastore must not be null" ) Datastore datastore, T aobj) throws ReferentialIntegrityViolationException{
        long rc=0;
          try (MorphiaSession s = datastore.startSession()) {
              s.startTransaction();
              try {
                  rc=delete(s, aobj);
                  s.commitTransaction();
              } catch ( ReferentialIntegrityViolationException e) {
                  s.abortTransaction();
                  throw e;
              }
            return rc;
        }
    }

    @Override
    public long delete(@NotNull MorphiaSession session, T aobj) throws ReferentialIntegrityViolationException{
        requireWritable();
        Objects.requireNonNull(aobj, "Null argument passed to delete, api requires a non-null object");
        Objects.requireNonNull(aobj.getId(), "Null argument passed to delete, api requires a non-null id");
        Optional<T> oobj = this.findById(session,aobj.getId());
        if (!oobj.isPresent()) {
            return 0;
        }
        T obj = oobj.get();
        DeleteResult result;
        if (obj.getReferences() == null || obj.getReferences().isEmpty()) {
                removeReferenceConstraint(obj, session);
                result = session.delete(obj);
                return result.getDeletedCount();
        } else {
            Set<ReferenceEntry> entriesToRemove = new HashSet<>();
            // Iterate through references in this class and ensure that there are
            // actually references and that the list of references is not stale
            for (ReferenceEntry reference : obj.getReferences()) {
                try {
                    ClassLoader classLoader = this.getClass().getClassLoader();
                    Class<?> clazz = classLoader.loadClass(reference.getType());
                    Query<?> q = session.find(clazz).filter(Filters.eq("_id", reference.getReferencedId()));
                    if (q.count() == 0) {
                        entriesToRemove.add(reference);
                    }
                } catch (ClassNotFoundException e) {
                    throw new ReferentialIntegrityViolationException("Cannot verify referenced type: " + reference.getType());
                }
            }
            obj.getReferences().removeAll(entriesToRemove);

            // There may still be valid reference left if so complain
            if (obj.getReferences().isEmpty()) {
                removeReferenceConstraint(obj, session);
                result = session.delete(obj);
                return result.getDeletedCount();
            } else {
                HashSet<String> referencingClasses = new HashSet<>();
                for (ReferenceEntry reference : obj.getReferences()) {
                    referencingClasses.add(reference.getType());
                }
                String buffereferencingClassesString = referencingClasses.stream().collect(Collectors.joining(", "));
                throw new ReferentialIntegrityViolationException("Can not delete object because it has references from other objects to this one that would corrupt the relationship. Referencing classes: " + buffereferencingClassesString);
            }
        }
    }

    @Override
    public long updateActiveStatus (@PathParam("id") ObjectId id, ActiveStatus activeStatus) {
       return updateActiveStatus(repositoryDataStore(getSecurityContextRealmId()), id, activeStatus);
   }

   @Override
   public long updateActiveStatus (Datastore datastore, @PathParam("id") ObjectId id, ActiveStatus activeStatus) {
      Objects.requireNonNull(id, "id is required");
      requireWritable();
      // Row gate: the caller must be able to read the row, and the write repeats the caller's
      // rule filters so it cannot reach a row that left scope between the read and the update.
      if (findById(datastore, id).isEmpty()) {
         return 0;
      }
      UpdateOperator updateOp = UpdateOperators.set("activeStatus", activeStatus);
      UpdateResult update = datastore.find(getPersistentClass()).filter(governedIdFilter(id))
                     .update(updateOp);

     return update.getMatchedCount();
   }

   /**
    * The by-id clause of a governed write: {@code _id} conjoined with the caller's rule filters
    * into one explicit {@code $and}, exactly as {@link #findById(Datastore, ObjectId)} reads it.
    * An explicit ignore-rules scope keeps only the id clause.
    */
   protected Filter[] governedIdFilter(@NotNull ObjectId id) {
      List<Filter> filters = new ArrayList<>();
      filters.add(Filters.eq("_id", id));
      return getFilterArray(filters, getPersistentClass());
   }

   @Override
   public long updateActiveStatus(@NotNull String id, ActiveStatus activeStatus) {
      return updateActiveStatus(new ObjectId(id), activeStatus);
   }

   @Override
   public long updateActiveStatus(@NotNull String realmId, @NotNull String id, ActiveStatus activeStatus) {
      return updateActiveStatus(repositoryDataStore(realmId), new ObjectId(id), activeStatus);
   }

    @Override
    public long update(@NotNull String id, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        ObjectId oid = new ObjectId(id);
        return update(oid, pairs);
    }

   @Override
   @SafeVarargs
   public final long update (String realmId, @NotNull String id, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
      return update(repositoryDataStore(realmId), id, pairs);
   }

   @Override
   public long update (@NotNull ObjectId id, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
       return update(repositoryDataStore(getSecurityContextRealmId()), id, pairs);
   }


    @Override
    @SafeVarargs
    public final long update (String realmId, @NotNull ObjectId id, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return update(repositoryDataStore(realmId), id, pairs);
    }

    private Field getFieldFromHierarchy(Class<?> clazz, String fieldName)  throws NoSuchFieldException {
        Class<?> currentClass = clazz;
        while (currentClass != null) {
            try {
                return currentClass.getDeclaredField(fieldName);
            } catch (NoSuchFieldException e) {
                // Field not found in current class, move to the superclass
                currentClass = currentClass.getSuperclass();
            }
        }
        // If we've exhausted the hierarchy without finding the field, throw an exception
        throw new NoSuchFieldException("Field '" + fieldName + "' not found in class hierarchy of " + clazz.getName());
    }

    /**
     * Partial update inside the caller's session. The String id is parsed as the {@code ObjectId}
     * it stands for (an {@code _id} String never matched before) and the write goes through the
     * same row gate as {@link #update(MorphiaSession, ObjectId, Pair[])}.
     */
    @SafeVarargs
    @Override
    public final long update(MorphiaSession session, @NotNull String id, @NotNull Pair<String, Object>... pairs) {
        Objects.requireNonNull(id, "id is required");
        return update(session, new ObjectId(id), pairs);
    }

    @Override
    @SafeVarargs
    public final long update(Datastore datastore, @NotNull String id, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        ObjectId oid = new ObjectId(id);
        return update(datastore, oid, pairs);
    }

    @Override
    @SafeVarargs
    public final long update(Datastore datastore, @NotNull ObjectId id, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
       List<UpdateOperator> updateOperators = new ArrayList<>();
       List<String> reservedFields = List.of("refName", "id", "version", "references", "auditInfo", "persistentEvents");

       // Fetch the current entity to validate state transitions
       Optional<T> currentEntityOpt = findById(datastore, id);
       if (!currentEntityOpt.isPresent()) {
          return 0;
       }
       T currentEntity = currentEntityOpt.get();

       for (Pair<String, Object> pair : pairs) {
          assertFieldUpdateAllowed(pair.getKey());
          validateFieldUpdate(pair.getKey(), pair.getValue());
          if (reservedFields.contains(pair.getKey())) {
             throw new IllegalArgumentException("Field:" + pair.getKey() + " is a reserved field and can't be updated");
          }

          Field field;
          try {
             field = getFieldFromHierarchy(getPersistentClass(), pair.getKey());

             // Check for StateGraph annotation
             StateGraph stateGraph = field.getAnnotation(StateGraph.class);
             if (stateGraph != null && pair.getValue() instanceof String) {
                field.setAccessible(true);
                String currentState = StateGraphManager.stateName(field.get(currentEntity));
                stateGraphManager.validateTransition(
                   stateGraph.graphName(),
                   currentState,
                   (String) pair.getValue()
                );
             }

             // Existing validation checks
             Reference ref = field.getAnnotation(Reference.class);
             if (ref != null) {
                throw new NotSupportedException("Field:" + field + " is a managed reference, and not updatable via put. Use Post");
             }
             if (hasOntologyPropertyAnnotation(field)) {
                throw new NotSupportedException("Field:" + field + " is an ontology property, and not updatable via put. Use save() to update relationships");
             }

             if (field.getType().isEnum()) {
                if (!Arrays.stream(field.getType().getEnumConstants())
                        .anyMatch(e -> e.toString().equals(pair.getValue().toString()))) {
                   throw new IllegalArgumentException(
                      "Invalid value for enum field " + pair.getKey() + " can't set value:" + pair.getValue());
                }
             }

             if (field.getAnnotation(NotNull.class) != null && pair.getValue() == null) {
                throw new IllegalArgumentException(
                   "Field " + pair.getKey() + " is not nullable, but null value provided");
             }

             if (!field.getType().isAssignableFrom(pair.getValue().getClass())) {
                throw new IllegalArgumentException(
                   "Invalid value for field " + pair.getKey() +
                      " can't set value:" + pair.getValue() +
                      " expected type: " + field.getType().toString() +
                      " but got: " + pair.getValue().getClass().getSimpleName());
             }

             updateOperators.add(UpdateOperators.set(pair.getKey(), pair.getValue()));
          } catch (NoSuchFieldException | IllegalAccessException e) {
             throw new RuntimeException(e);
          }
       }

       if (updateOperators.isEmpty()) {
          throw new IllegalArgumentException("No update pairs provided, or a parsing of the update pairs failed");
       }

       if (BaseModel.class.isAssignableFrom(getPersistentClass())) {
          updateOperators.add(UpdateOperators.inc("version", 1));
       }

       updateOperators.add(UpdateOperators.set("auditInfo.lastUpdateTs", new Date()));
       updateOperators.add(UpdateOperators.set("auditInfo.lastUpdateIdentity", securityIdentity.getPrincipal().getName()));

       // The write repeats the read's rule filters (one $and with the id), so it cannot reach a
       // row the caller could not read, even if the row changed after the read above.
       Filter[] governed = governedIdFilter(id);
       UpdateResult update;
       if (updateOperators.size() == 1) {
          update = datastore.find(getPersistentClass()).filter(governed)
                      .update(updateOperators.get(0));
       } else {
          UpdateOperator[] ops = updateOperators.toArray(new UpdateOperator[0]);
          update = datastore.find(getPersistentClass()).filter(governed)
                      .update(ops[0], Arrays.copyOfRange(ops, 1, ops.length));
       }

       return update.getModifiedCount();
    }



   @Override
   @SafeVarargs
    public final long update(MorphiaSession session, @NotNull ObjectId id, @NotNull Pair<String, Object>... pairs) {
        Objects.requireNonNull(id, "id is required");
        // Row gate, as on the Datastore overload: read inside the session with the caller's rule
        // filters first; not readable means not found, and nothing is written.
        if (findById(session, id).isEmpty()) {
            return 0;
        }
        List<UpdateOperator> updateOperators = new ArrayList<>();
        for (Pair<String, Object> pair : pairs) {
           assertFieldUpdateAllowed(pair.getKey());
           validateFieldUpdate(pair.getKey(), pair.getValue());
            // check that the pair key corresponds to a field in the persistent class that is an enum
            Field field = null;
            try {
                field = getFieldFromHierarchy(getPersistentClass(),pair.getKey());
                Reference ref = field.getAnnotation(Reference.class);
                if (ref != null) {
                    throw new NotSupportedException("Field:" + field + " is a managed reference, and not updatable via put. Use Post");
                }
                if (hasOntologyPropertyAnnotation(field)) {
                    throw new NotSupportedException("Field:" + field + " is an ontology property, and not updatable via put. Use save() to update relationships");
                }

                if (field.getType().isEnum()) {
                    // check that the pair value is a valid enum value of te field
                    if (!Arrays.stream(field.getType().getEnumConstants()).anyMatch(e -> e.toString().equals(pair.getValue().toString()))) {
                        throw new IllegalArgumentException("Invalid value for enum field " + pair.getKey() + " can't set value:" + pair.getValue());
                    }

                }
            } catch (NoSuchFieldException e) {
                throw new RuntimeException(e);
            }
            updateOperators.add(UpdateOperators.set(pair.getKey(), pair.getValue()));
        }
        if (updateOperators.isEmpty()) {
            return 0;
        }

        Filter[] governed = governedIdFilter(id);
        UpdateResult update;
        if (updateOperators.size() == 1) {
            update = session.find(getPersistentClass()).filter(governed)
                    .update(updateOperators.get(0));
        } else {
            UpdateOperator[] ops = updateOperators.toArray(new UpdateOperator[0]);
            update = session.find(getPersistentClass()).filter(governed)
                    .update(ops[0], Arrays.copyOfRange(ops, 1, ops.length));
        }

        return update.getModifiedCount();
    }

    // --- Bulk update implementations ---
    @Override
    @SafeVarargs
    public final long updateManyByQuery(@Nullable String query, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByQuery(repositoryDataStore(getSecurityContextRealmId()), query, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByQuery(@NotNull String realmId, @Nullable String query, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByQuery(repositoryDataStore(realmId), query, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByQuery(@NotNull Datastore datastore, @Nullable String query, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByQuery(datastore, query, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByQuery(@NotNull Datastore datastore, @Nullable String query, boolean ignoreRules, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        List<Filter> filters = new ArrayList<>();
        if (query != null && !query.trim().isEmpty()) {
            Filter qf = MorphiaUtils.convertToFilter(query, getPersistentClass());
            filters.add(Filters.and(qf));
        }
        Filter[] qfilters;
        if (!ignoreRules) {
            qfilters = getFilterArray(filters, getPersistentClass());
        } else {
            qfilters = filters.toArray(new Filter[filters.size()]);
        }
        List<UpdateOperator> ops = buildValidatedUpdateOperators(pairs);
        if (BaseModel.class.isAssignableFrom(getPersistentClass())) {
            ops.add(UpdateOperators.inc("version", 1));
        }
        ops.add(UpdateOperators.set("auditInfo.lastUpdateTs", new Date()));
        ops.add(UpdateOperators.set("auditInfo.lastUpdateIdentity", securityIdentity.getPrincipal().getName()));

        UpdateOperator[] arr = ops.toArray(new UpdateOperator[0]);
        UpdateResult res = datastore.find(getPersistentClass()).filter(qfilters)
                .update(new UpdateOptions().multi(true), arr[0], Arrays.copyOfRange(arr, 1, arr.length));
        return res.getModifiedCount();
    }

    @Override
    @SafeVarargs
    public final long updateManyByIds(@NotNull List<ObjectId> ids, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByIds(repositoryDataStore(getSecurityContextRealmId()), ids, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByIds(@NotNull String realmId, @NotNull List<ObjectId> ids, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByIds(repositoryDataStore(realmId), ids, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByIds(@NotNull Datastore datastore, @NotNull List<ObjectId> ids, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByIds(datastore, ids, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByIds(@NotNull Datastore datastore, @NotNull List<ObjectId> ids, boolean ignoreRules, @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        Objects.requireNonNull(ids, "ids must not be null");
        if (ids.isEmpty()) return 0;
        List<Filter> filters = new ArrayList<>();
        filters.add(Filters.in("_id", ids));
        Filter[] qfilters;
        if (!ignoreRules) {
            qfilters = getFilterArray(filters, getPersistentClass());
        } else {
            qfilters = filters.toArray(new Filter[filters.size()]);
        }
        List<UpdateOperator> ops = buildValidatedUpdateOperators(pairs);
        if (BaseModel.class.isAssignableFrom(getPersistentClass())) {
            ops.add(UpdateOperators.inc("version", 1));
        }
        ops.add(UpdateOperators.set("auditInfo.lastUpdateTs", new Date()));
        ops.add(UpdateOperators.set("auditInfo.lastUpdateIdentity", securityIdentity.getPrincipal().getName()));

        UpdateOperator[] arr = ops.toArray(new UpdateOperator[0]);
        UpdateResult res = datastore.find(getPersistentClass()).filter(qfilters)
                .update(new UpdateOptions().multi(true), arr[0], Arrays.copyOfRange(arr, 1, arr.length));
        return res.getModifiedCount();
    }

    @Override
    @SafeVarargs
    public final long updateManyByRefAndDomain(@NotNull List<Pair<String, com.e2eq.framework.model.persistent.base.DataDomain>> items,
                                         @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByRefAndDomain(repositoryDataStore(getSecurityContextRealmId()), items, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByRefAndDomain(@NotNull String realmId,
                                         @NotNull List<Pair<String, com.e2eq.framework.model.persistent.base.DataDomain>> items,
                                         @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByRefAndDomain(repositoryDataStore(realmId), items, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByRefAndDomain(@NotNull Datastore datastore,
                                         @NotNull List<Pair<String, com.e2eq.framework.model.persistent.base.DataDomain>> items,
                                         @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        return updateManyByRefAndDomain(datastore, items, false, pairs);
    }

    @Override
    @SafeVarargs
    public final long updateManyByRefAndDomain(@NotNull Datastore datastore,
                                         @NotNull List<Pair<String, com.e2eq.framework.model.persistent.base.DataDomain>> items,
                                         boolean ignoreRules,
                                         @NotNull Pair<String, Object>... pairs) throws InvalidStateTransitionException {
        Objects.requireNonNull(items, "items must not be null");
        if (items.isEmpty()) return 0;
        List<Filter> orClauses = new ArrayList<>();
        for (Pair<String, com.e2eq.framework.model.persistent.base.DataDomain> it : items) {
            String ref = it.getLeft();
            com.e2eq.framework.model.persistent.base.DataDomain dd = it.getRight();
            List<Filter> ands = new ArrayList<>();
            ands.add(Filters.eq("refName", ref));
            // match full embedded dataDomain object
            ands.add(Filters.eq("dataDomain", dd));
            orClauses.add(Filters.and(ands.toArray(new Filter[0])));
        }
        List<Filter> filters = new ArrayList<>();
        filters.add(Filters.or(orClauses.toArray(new Filter[0])));
        Filter[] qfilters;
        if (!ignoreRules) {
            qfilters = getFilterArray(filters, getPersistentClass());
        } else {
            qfilters = filters.toArray(new Filter[filters.size()]);
        }
        List<UpdateOperator> ops = buildValidatedUpdateOperators(pairs);
        if (BaseModel.class.isAssignableFrom(getPersistentClass())) {
            ops.add(UpdateOperators.inc("version", 1));
        }
        ops.add(UpdateOperators.set("auditInfo.lastUpdateTs", new Date()));
        ops.add(UpdateOperators.set("auditInfo.lastUpdateIdentity", securityIdentity.getPrincipal().getName()));

        UpdateOperator[] arr = ops.toArray(new UpdateOperator[0]);
        UpdateResult res = datastore.find(getPersistentClass()).filter(qfilters)
                .update(new UpdateOptions().multi(true), arr[0], Arrays.copyOfRange(arr, 1, arr.length));
        return res.getModifiedCount();
    }

   @SafeVarargs
     private  List<UpdateOperator> buildValidatedUpdateOperators(@NotNull Pair<String, Object>... pairs) {
        Objects.requireNonNull(pairs, "update pairs must not be null");
        List<UpdateOperator> updateOperators = new ArrayList<>();
        List<String> reservedFields = List.of("refName", "id", "version", "references", "auditInfo", "persistentEvents");
         for (Pair<String, Object> pair : pairs) {
             assertFieldUpdateAllowed(pair.getKey());
             validateFieldUpdate(pair.getKey(), pair.getValue());
            if (reservedFields.contains(pair.getKey())) {
                throw new IllegalArgumentException("Field:" + pair.getKey() + " is a reserved field and can't be updated");
            }
            Field field;
            try {
                field = getFieldFromHierarchy(getPersistentClass(), pair.getKey());
                Reference ref = field.getAnnotation(Reference.class);
                if (ref != null) {
                    throw new NotSupportedException("Field:" + field + " is a managed reference, and not updatable via put. Use Post");
                }
                if (hasOntologyPropertyAnnotation(field)) {
                    throw new NotSupportedException("Field:" + field + " is an ontology property, and not updatable via put. Use save() to update relationships");
                }
                if (field.getType().isEnum()) {
                    if (!Arrays.stream(field.getType().getEnumConstants())
                            .anyMatch(e -> e.toString().equals(String.valueOf(pair.getValue())))) {
                        throw new IllegalArgumentException("Invalid value for enum field " + pair.getKey() + " can't set value:" + pair.getValue());
                    }
                }
                if (field.getAnnotation(NotNull.class) != null && pair.getValue() == null) {
                    throw new IllegalArgumentException("Field " + pair.getKey() + " is not nullable, but null value provided");
                }
                if (pair.getValue() != null && !field.getType().isAssignableFrom(pair.getValue().getClass())) {
                    throw new IllegalArgumentException("Invalid value for field " + pair.getKey() +
                            " can't set value:" + pair.getValue() +
                            " expected type: " + field.getType() +
                            " but got: " + pair.getValue().getClass().getSimpleName());
                }
                updateOperators.add(UpdateOperators.set(pair.getKey(), pair.getValue()));
            } catch (NoSuchFieldException e) {
                throw new RuntimeException(e);
            }
        }
        if (updateOperators.isEmpty()) {
            throw new IllegalArgumentException("No update pairs provided, or a parsing of the update pairs failed");
        }
        return updateOperators;
    }


    /**
     * Field-level policy write gate: a principal whose policy excludes a field
     * must not be able to overwrite it on update. For each excluded path, the
     * stored document's current value is restored onto the incoming entity
     * before persisting (preserve-hidden-field semantics). Top-level and
     * nested paths are supported. When a nested collection is excluded, the
     * stored collection is preserved as a unit because element identity is not
     * available at this generic boundary.
     */
     /**
      * Every save/merge entry point funnels through here (single entity) or {@link #prepareWrites} (batch) so
      * field-policy restoration and the refName contract cannot drift apart across overloads.
      */
     private T prepareWrite(Datastore datastore, T entity, RefNameContract.WriteMode mode) {
         requireWritable();
         T restored = (datastore instanceof MorphiaSession session)
                 ? restorePolicyExcludedFields(session, entity)
                 : restorePolicyExcludedFields(datastore, entity);
         reconcileServerOwnedState(datastore, restored, mode);
         RefNameContract.enforceOnWrite(datastore, restored, mode);
         return restored;
     }

     private List<T> prepareWrites(Datastore datastore, List<T> entities, RefNameContract.WriteMode mode) {
         requireWritable();
         List<T> restored = entities.stream()
                 .map(entity -> (datastore instanceof MorphiaSession session)
                         ? restorePolicyExcludedFields(session, entity)
                         : restorePolicyExcludedFields(datastore, entity))
                 .collect(Collectors.toCollection(ArrayList::new));
         restored.forEach(entity -> reconcileServerOwnedState(datastore, entity, mode));
         RefNameContract.enforceOnWrites(datastore, restored, mode);
         return restored;
     }

     protected T restorePolicyExcludedFields(Datastore datastore, T entity) {
         java.util.Set<String> excluded = securityFilterBuilder().buildExcludedFieldPaths();
         if (excluded.isEmpty()) {
             return entity;
         }
         if (entity.getId() == null) {
             FieldPolicyEnforcer.assertUnset(entity, excluded);
             return entity;
         }
         List<Filter> filters = securityFilterBuilder().buildSecuredFilters(
                 new ArrayList<>(), getPersistentClass());
         filters.add(dev.morphia.query.filters.Filters.eq("_id", entity.getId()));
         T stored = datastore.find(getPersistentClass())
                 .filter(RuleFilterComposition.conjoin(filters))
                 .first();
         if (stored == null) {
             throw new SecurityException(
                     "Entity is not available in the caller's governed scope; update rejected");
         }
        for (String path : excluded) {
            try {
                com.e2eq.framework.model.securityrules.FieldPolicyEnforcer.copyPath(stored, entity, path);
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(
                    "Field-level policy could not restore excluded path '" + path + "' on "
                    + getPersistentClass().getSimpleName() + "; failing closed.", e);
            }
        }
         return entity;
     }

     protected T restorePolicyExcludedFields(MorphiaSession session, T entity) {
         java.util.Set<String> excluded = securityFilterBuilder().buildExcludedFieldPaths();
         if (excluded.isEmpty()) {
             return entity;
         }
         if (entity.getId() == null) {
             FieldPolicyEnforcer.assertUnset(entity, excluded);
             return entity;
         }
         List<Filter> filters = securityFilterBuilder().buildSecuredFilters(
                 new ArrayList<>(), getPersistentClass());
         filters.add(dev.morphia.query.filters.Filters.eq("_id", entity.getId()));
         T stored = session.find(getPersistentClass())
                 .filter(RuleFilterComposition.conjoin(filters))
                 .first();
         if (stored == null) {
             throw new SecurityException(
                     "Entity is not available in the caller's governed scope; update rejected");
         }
         for (String path : excluded) {
             try {
                 com.e2eq.framework.model.securityrules.FieldPolicyEnforcer.copyPath(stored, entity, path);
             } catch (ReflectiveOperationException e) {
                 throw new RuntimeException(
                         "Field-level policy could not restore excluded path '" + path + "' on "
                                 + getPersistentClass().getSimpleName() + "; failing closed.", e);
             }
         }
         return entity;
     }

     /**
      * Fields only the owning code path may write (for example a password hash and its change
      * stamp). Field-pair and bulk updates refuse them; ordinary saves are left to the repository.
      */
     protected java.util.Set<String> serverOwnedFields() {
         return java.util.Set.of();
     }

     /**
      * Runs on every save and merge, after field-policy restoration, so a repository can set its
      * server-owned fields from the stored record rather than trust the incoming copy. The
      * datastore may be a {@link MorphiaSession}. Default: nothing to reconcile.
      */
     protected void reconcileServerOwnedState(Datastore datastore, T entity, RefNameContract.WriteMode mode) {
     }

     /**
      * Runs before every write this repository makes (save, merge, field and bulk update, active
      * status change, delete), ahead of any read or write, so a repository whose records this
      * service does not own can refuse them all in one place. Default: writable.
      */
     protected void requireWritable() {
     }

     /**
      * Runs on field-pair and bulk updates so a repository can enforce value-level invariants on
      * updated fields. Default: nothing to validate.
      */
     protected void validateFieldUpdate(String requestedPath, Object value) {
     }

     private void assertFieldUpdateAllowed(String requestedPath) {
         requireWritable();
         RefNameContract.enforceOnFieldUpdate(getPersistentClass(), requestedPath);
         for (String owned : serverOwnedFields()) {
             if (pathsOverlap(requestedPath, owned)) {
                 throw new SecurityException("Field '" + requestedPath + "' is server-owned and can't be updated");
             }
         }
         java.util.Set<String> excluded = securityFilterBuilder().buildExcludedFieldPaths();
         for (String excludedPath : excluded) {
             if (pathsOverlap(requestedPath, excludedPath)) {
                 throw new SecurityException(
                         "Field '" + requestedPath + "' is protected by field-level policy");
             }
         }
     }

    @Override
    public T merge(@NotNull T entity){
        return merge(repositoryDataStore(getSecurityContextRealmId()), entity);
    }

    @Override
    public T merge(Datastore datastore, @NotNull T entity) {
       entity = prepareWrite(datastore, entity, RefNameContract.WriteMode.MERGE);
       if (entity.getClass().getAnnotation(Stateful.class) != null) {
          try {
             validateStateTransitions(datastore, entity);
          } catch (InvalidStateTransitionException | IllegalAccessException e) {
             throw new RuntimeException("State transition validation failed", e);
          }
       }
        return datastore.merge(entity);
    }

    @Override
    public T merge(MorphiaSession session, @NotNull T entity) {
       entity = prepareWrite(session, entity, RefNameContract.WriteMode.MERGE);
       if (entity.getClass().getAnnotation(Stateful.class) != null) {
          try {
             validateStateTransitions(session, entity);
          } catch (InvalidStateTransitionException | IllegalAccessException e) {
             throw new RuntimeException("State transition validation failed", e);
          }
       }
         return session.merge(entity);
    }

    @Override
    public List<T> merge(List<T> entities) {
        return merge(repositoryDataStore(getSecurityContextRealmId()), entities);
    }

    @Override
    public List<T> merge(Datastore datastore, List<T> entities) {
         entities = prepareWrites(datastore, entities, RefNameContract.WriteMode.MERGE);
         return datastore.merge(entities);
    }

    @Override
    public List<T> merge(MorphiaSession session, List<T> entities) {
       entities = prepareWrites(session, entities, RefNameContract.WriteMode.MERGE);
       entities.forEach(entity -> {
          if (entity.getClass().getAnnotation(Stateful.class) != null) {
             try {
                validateStateTransitions(session, entity);
             } catch (InvalidStateTransitionException | IllegalAccessException e) {
                throw new RuntimeException("State transition validation failed for entity: " + entity.getRefName(), e);
             }
          }
       });
        return session.merge(entities);
    }

    public T fillUIActions(@NotNull T model) {
        Objects.requireNonNull(model);
        if (model.getDataDomain() == null) {
            // When dataDomain is missing (common with projections or legacy data),
            // skip UI action calculation to avoid NPE and set empty actions.
            Log.warn("Skipping UI actions: dataDomain is null for " + model.getClass().getSimpleName() +
                    " refName=" + model.getRefName());
            model.setActionList(new UIActionList());
            return model;
        }

        Map<DataDomain, UIActionList> actions = new HashMap<DataDomain, UIActionList>();
        DataDomain dd = model.getDataDomain();

        UIActionList uiactions = actions.get(dd);

        if (uiactions == null) {
            UIActionList mactions = new UIActionList(model.calculateStateBasedUIActions().size());
            UIActionList alist = model.calculateStateBasedUIActions();

            // Resolve functional mapping once per model (cached per class)
            com.e2eq.framework.annotations.support.FunctionalMappingInfo mi =
                    com.e2eq.framework.annotations.support.FunctionalMappingResolver.resolve(
                            model.getClass(), model::bmFunctionalArea, model::bmFunctionalDomain);
            String area = mi.area;
            String domain = mi.domain;

            // Resolve principal context once
            PrincipalContext pcontext = SecurityContext.getPrincipalContext()
                    .orElseThrow(() -> new IllegalStateException("Principal Context should be non null"));

            String resourceId = model.getRefName();

            alist.forEach((UIAction action) -> {
                String actionString = action.getLabel().toUpperCase().replace(" ", "_");

                // Preserve the admitted resource application just as the row query does. A
                // bounded SYSTEM scope may name it only on the resource, not the principal.
                // Keeping both values also lets RuleContext reject an application mismatch.
                String applicationId = SecurityContext.getResourceContext()
                        .map(ResourceContext::getApplicationId)
                        .filter(value -> !value.isBlank())
                        .orElse(pcontext.getApplicationId());
                ResourceContext rcontext = new ResourceContext.Builder()
                        .withApplicationId(applicationId)
                        .withFunctionalDomain(domain)
                        .withArea(area)
                        .withAction(actionString)
                        .withResourceId(resourceId)
                        .build();

                SecurityCheckResponse sr = ruleContext.checkRules(pcontext, rcontext);
                if (sr.getFinalEffect().equals(RuleEffect.ALLOW)) {
                    mactions.add(action);
                } else if (Log.isDebugEnabled()) {
                    Log.debug("Action " + action.getLabel() + " is not allowed" + " for principal:" + pcontext.getUserId());
                }
            });

            actions.put(dd, mactions);
            uiactions = mactions;
        }

        model.setActionList(uiactions);
        return model;
    }


    public Collection<T> fillUIActions(@NotNull Collection<T> collection) {

        Map<DataDomain, UIActionList> actions = new HashMap<>();

        for (T model : collection.getRows()) {
            // First, filter this model's actions based on permissions
            fillUIActions(model);

            DataDomain domain = model.getDataDomain();
            UIActionList modelActions = model.getActionList();

            if (actions.containsKey(domain)) {
                // Intersect with existing UIActionList
                UIActionList existingActions = actions.get(domain);
                existingActions.retainAll(modelActions);
            } else {
                // New DataDomain, so add the actions to the map
                actions.put(domain, new UIActionList(modelActions)); // Assuming UIActionList has a copy constructor
            }
        }

        Optional<UIActionList> firstUIActionList = actions.values().stream().findFirst();

        if (firstUIActionList.isPresent()) {
            UIActionList commonActions = new UIActionList(firstUIActionList.get()); // Assuming UIActionList has a copy constructor

            for (UIActionList actionList : actions.values()) {
                commonActions.retainAll(actionList);
            }

            collection.setActionList(commonActions);
        }


        return collection;
    }

   public Filter securityAnd(Class<? extends UnversionedBaseModel> modelClass, Filter... others) {
      List<Filter> base = new ArrayList<>();
      // compute permission filters for this modelClass
      Filter[] sec = getFilterArray(base, modelClass);
      // combine with any additional functional filters
      Filter[] all = new Filter[sec.length + others.length];
      System.arraycopy(sec, 0, all, 0, sec.length);
      System.arraycopy(others, 0, all, sec.length, others.length);
      return Filters.and(all);
   }


}
