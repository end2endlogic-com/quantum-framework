package com.e2eq.framework.api.query;

import com.e2eq.framework.exceptions.RefNameViolationException;
import com.e2eq.framework.model.persistent.morphia.RefNameContract;
import com.e2eq.framework.annotations.FunctionalAction;
import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.base.UnversionedBaseModel;
import com.e2eq.framework.exceptions.ReferentialIntegrityViolationException;
import com.e2eq.framework.model.persistent.morphia.BaseMorphiaRepo;
import com.e2eq.framework.model.persistent.morphia.DeleteValidationService;
import com.e2eq.framework.model.persistent.morphia.ImportSessionRowRepo;
import com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper;
import com.e2eq.framework.model.persistent.morphia.MorphiaUtils;
import com.e2eq.framework.model.persistent.morphia.planner.LogicalPlan;
import com.e2eq.framework.model.persistent.morphia.planner.PlannedQuery;
import com.e2eq.framework.model.persistent.morphia.planner.PlannerResult;
import com.e2eq.framework.model.persistent.morphia.planner.RelationExpansion;
import com.e2eq.framework.model.persistent.morphia.planner.RelationExpansionException;
import com.e2eq.framework.model.persistent.morphia.query.QueryGateway;
import com.e2eq.framework.model.persistent.morphia.query.QueryGatewayImpl;
import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler;
import com.e2eq.framework.model.persistent.morphia.metadata.DefaultMetadataRegistry;
import com.e2eq.framework.model.persistent.morphia.metadata.JoinSpec;
import com.e2eq.framework.model.persistent.morphia.metadata.MetadataRegistry;
import org.bson.Document;
import com.e2eq.framework.model.persistent.imports.ImportSessionRow;
import com.e2eq.framework.model.security.DataDomainResolver;
import com.e2eq.framework.rest.exceptions.DataDomainGovernanceException;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityCheckException;
import com.e2eq.framework.model.securityrules.SecurityCheckResponse;
import com.e2eq.framework.model.securityrules.FieldPolicyEnforcer;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.rest.models.Collection;
import com.e2eq.framework.csv.CSVExportHelper;
import com.e2eq.framework.csv.CSVImportHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.morphia.Datastore;
import dev.morphia.MorphiaDatastore;
import dev.morphia.mapping.Mapper;
import dev.morphia.mapping.codec.pojo.EntityModel;
import dev.morphia.query.FindOptions;
import dev.morphia.query.Query;
import dev.morphia.query.filters.Filter;
import dev.morphia.query.filters.Filters;
import io.quarkus.logging.Log;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.bson.types.ObjectId;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;


/**
 * REST facade for generic entity operations via a unified query API.
 *
 * <p>This resource provides CRUD operations for any Morphia-mapped entity type
 * using dynamic type resolution. Entity types can be specified by their simple name
 * (e.g., "Location") or fully qualified class name (e.g., "com.example.models.Location").</p>
 *
 * <h2>Available Endpoints</h2>
 * <ul>
 *   <li><b>GET /api/query/rootTypes</b> - Lists all available entity types</li>
 *   <li><b>POST /api/query/plan</b> - Returns query execution plan (FILTER vs AGGREGATION mode)</li>
 *   <li><b>POST /api/query/find</b> - Executes a query and returns matching entities</li>
 *   <li><b>POST /api/query/count</b> - Counts matching governed entities</li>
 *   <li><b>POST /api/query/aggregate</b> - Executes governed GROUP BY / metric rollups</li>
 *   <li><b>POST /api/query/save</b> - Saves (inserts or updates) an entity</li>
 *   <li><b>POST /api/query/delete</b> - Deletes an entity by ID</li>
 *   <li><b>POST /api/query/deleteMany</b> - Deletes multiple entities matching a query</li>
 * </ul>
 *
 * <h2>Query Syntax</h2>
 * <p>Queries use the BIAPI query syntax, supporting:</p>
 * <ul>
 *   <li>Field matching: {@code status:active}, {@code name:"John Doe"}</li>
 *   <li>Wildcards: {@code name:*Smith*}</li>
 *   <li>Comparisons: {@code age>21}, {@code createdAt>=2024-01-01}</li>
 *   <li>Logical operators: {@code &&}, {@code ||}</li>
 *   <li>Expand (joins): {@code expand(customer) && status:active}</li>
 * </ul>
 *
 * <h2>Example Usage</h2>
 * <pre>{@code
 * // List available types
 * GET /api/query/rootTypes
 *
 * // Find entities
 * POST /api/query/find
 * { "rootType": "Location", "query": "status:ACTIVE", "page": { "limit": 10 } }
 *
 * // Save an entity
 * POST /api/query/save
 * { "rootType": "Location", "entity": { "refName": "LOC-001", "name": "Warehouse" } }
 *
 * // Delete by ID
 * POST /api/query/delete
 * { "rootType": "Location", "id": "507f1f77bcf86cd799439011" }
 *
 * // Delete by query
 * POST /api/query/deleteMany
 * { "rootType": "Location", "query": "status:INACTIVE" }
 * }</pre>
 */
@Path("/api/query")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@ApplicationScoped
@FunctionalMapping(area="integration",domain="query" )
public class QueryGatewayResource {

    private final QueryGateway gateway = new QueryGatewayImpl();

    @Inject
    MorphiaDataStoreWrapper morphiaDataStoreWrapper;

    @Inject
    RuleContext ruleContext;

    @Inject
    DeleteValidationService deleteValidationService;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    Instance<BaseMorphiaRepo<? extends UnversionedBaseModel>> allRepos;

    @Inject
    CSVImportHelper csvImportHelper;

    @Inject
    ImportSessionRowRepo importSessionRowRepo;

    @Inject
    Instance<DataDomainResolver> dataDomainResolvers;

    /** Resolves the DataDomain a create is placed in (principal + DataDomain policy), same as typed resources. */
    @Inject
    com.e2eq.framework.model.persistent.morphia.interceptors.ddpolicy.DataDomainResolver createDataDomainResolver;

    @ConfigProperty(name = "quantum.realm.testRealm", defaultValue = "defaultRealm")
    String defaultRealm;

    /** Maximum number of entities to validate and delete in one deleteMany request. */
    @ConfigProperty(name = "quantum.queryGateway.deleteMany.maxMatches", defaultValue = "2000")
    int maxDeleteManyMatches;

    /** Row count threshold: results at or below this are returned inline; above are written to a file. */
    @ConfigProperty(name = "quantum.queryGateway.export.inlineThreshold", defaultValue = "10000")
    int exportInlineThreshold;

    @POST
    @Path("/plan")
    @FunctionalAction("plan")
    public PlanResponse plan(PlanRequest req) {
        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        requireDomainAllowed(root);
        PlannerResult pr = gateway.plan(req.query, root);
        PlanResponse out = new PlanResponse();
        out.mode = pr.getMode().name();
        out.expandPaths = pr.getExpandPaths();
        out.relationExpands = pr.getRelationExpands();
        return out;
    }

    /**
     * Returns a list of valid rootType values that can be used with /plan and /find endpoints.
     * Each entry includes the fully qualified class name, simple name, and collection name.
     *
     * @return list of available root types with metadata
     */
    @GET
    @Path("/rootTypes")
    @FunctionalAction("listRootTypes")
    public RootTypesResponse listRootTypes(@QueryParam("realm") String requestRealm) {
        String realm = resolveRealm(requestRealm);
        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        Mapper mapper = ds.getMapper();

        List<RootTypeInfo> rootTypes = new ArrayList<>();
        for (EntityModel em : mapper.getMappedEntities()) {
            Class<?> type = em.getType();
            // Only include classes that extend UnversionedBaseModel
            if (UnversionedBaseModel.class.isAssignableFrom(type)) {
                RootTypeInfo info = new RootTypeInfo();
                info.className = type.getName();
                info.simpleName = type.getSimpleName();
                info.collectionName = em.collectionName();
                rootTypes.add(info);
            }
        }

        // Sort by simple name for easier reading
        rootTypes.sort(Comparator.comparing(r -> r.simpleName));

        RootTypesResponse response = new RootTypesResponse();
        response.rootTypes = rootTypes;
        response.count = rootTypes.size();
        return response;
    }

    @ConfigProperty(name = "feature.queryGateway.execution.enabled", defaultValue = "false")
    boolean aggregationExecutionEnabled;

    @POST
    @Path("/find")
    @FunctionalAction("find")
    public Response find(FindRequest req) {
        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        // Build planned query, passing paging/sort through so the compiler can emit root stages
        java.util.List<LogicalPlan.SortSpec.Field> sortFields = null;
        if (req.sort != null && !req.sort.isEmpty()) {
            sortFields = new java.util.ArrayList<>();
            for (SortSpec s : req.sort) {
                if (s == null || s.field == null || s.field.isBlank()) continue;
                int dir = (s.dir != null && s.dir.equalsIgnoreCase("DESC")) ? -1 : 1;
                sortFields.add(new com.e2eq.framework.model.persistent.morphia.planner.LogicalPlan.SortSpec.Field(s.field, dir));
            }
        }
        Integer limit = (req.page != null) ? req.page.limit : null;
        Integer skip = (req.page != null) ? req.page.skip : null;
        Map<String, String> variableMap = variableMapForQuery(req.realm, root);
        // Derive stage policies for any expand hops. Every expand target must resolve its row and
        // field policy; one that cannot is refused here, never expanded without its policy.
        com.e2eq.framework.model.persistent.morphia.planner.QueryPlanner planner =
                new com.e2eq.framework.model.persistent.morphia.planner.QueryPlanner();
        com.e2eq.framework.model.persistent.morphia.planner.PlannerResult pr;
        try {
            pr = planner.analyze(req.query);
        } catch (IllegalArgumentException invalidQuery) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "InvalidQuery", "message", String.valueOf(invalidQuery.getMessage()))).build();
        }
        Map<String, MongoAggregationCompiler.StagePolicy> stagePolicies = new HashMap<>();
        Map<String, MongoAggregationCompiler.StagePolicy> policiesByCollection = new HashMap<>();
        if (pr.getMode() == PlannerResult.Mode.AGGREGATION && pr.getExpandPaths() != null) {
            MetadataRegistry md = new DefaultMetadataRegistry();
            for (String path : pr.getExpandPaths()) {
                JoinSpec js;
                try {
                    js = md.resolveJoin(root, path);
                } catch (RuntimeException invalidJoin) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", "InvalidQuery", "message", String.valueOf(invalidJoin.getMessage()))).build();
                }
                if (js == null || js.targetType == null || js.fromCollection == null || js.fromCollection.isBlank()
                        || !UnversionedBaseModel.class.isAssignableFrom(js.targetType)) {
                    return expandPolicyUnresolved(path, "the expand target is not a governable model collection");
                }
                @SuppressWarnings("unchecked")
                Class<? extends UnversionedBaseModel> targetModel = (Class<? extends UnversionedBaseModel>) js.targetType;
                MongoAggregationCompiler.StagePolicy policy;
                try {
                    // The target's rows answer to both the gateway's rules (as the root does) and
                    // the rules of the target's own functional area (as the repository aggregation
                    // path resolves them), so the lookup is never wider than either.
                    List<Filter> targetRows = new ArrayList<>(
                            java.util.Arrays.asList(gatewayFilterArray(Collections.emptyList(), targetModel)));
                    if (!SecurityContext.isIgnoringRules()) {
                        try (SecurityCallScope.Scope ignored = SecurityCallScope.openResourceOnly(
                                domainResourceContext(targetModel))) {
                            targetRows.addAll(java.util.Arrays.asList(
                                    gatewayFilterArray(Collections.emptyList(), targetModel)));
                        }
                    }
                    Filter[] targetSecured = com.e2eq.framework.security.runtime.RuleFilterComposition.conjoin(targetRows);
                    Filter rowFilter = targetSecured.length == 0 ? null : targetSecured[0];
                    policy = new MongoAggregationCompiler.StagePolicy(rowFilter, excludedFieldPaths(targetModel));
                } catch (WebApplicationException typed) {
                    throw typed; // already a sanitized, typed refusal (e.g. SecurityContextMissing, 403)
                } catch (RuntimeException unresolved) {
                    Log.warnf(unresolved, "QueryGateway refusing expand(%s) on %s: target policy for %s could not be resolved",
                            path, root.getName(), targetModel.getName());
                    return expandPolicyUnresolved(path, "the expand target's row or field policy could not be resolved");
                }
                MongoAggregationCompiler.StagePolicy previous = policiesByCollection.putIfAbsent(js.fromCollection, policy);
                if (previous != null && !samePolicy(previous, policy)) {
                    return expandPolicyUnresolved(path, "conflicting policies resolved for the same expand collection");
                }
                stagePolicies.put(path, policy);
            }
        }

        PlannedQuery planned;
        try {
            planned = MorphiaUtils.convertToPlannedQuery(req.query, root, limit, skip, sortFields, variableMap, stagePolicies);
        } catch (IllegalArgumentException invalidQuery) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "InvalidQuery", "message", invalidQuery.getMessage())).build();
        }
        if (planned.getMode() == PlannerResult.Mode.AGGREGATION) {
            if (!aggregationExecutionEnabled) {
                Map<String, Object> body = new HashMap<>();
                body.put("error", "NotImplemented");
                body.put("message", "Aggregation execution is disabled. Enable feature.queryGateway.execution.enabled to execute expand(...)");
                return Response.status(Response.Status.NOT_IMPLEMENTED).entity(body).build();
            }

            var pipeline = planned.getAggregation();
            boolean hasUnknownFrom = pipeline.stream()
                    .filter(d -> d instanceof org.bson.Document)
                    .map(d -> (org.bson.Document) d)
                    .filter(doc -> doc.containsKey("$lookup"))
                    .map(doc -> doc.get("$lookup", org.bson.Document.class))
                    .anyMatch(lookup -> "__unknown__".equals(lookup.getString("from")));
            if (hasUnknownFrom) {
                Map<String, Object> body = new HashMap<>();
                body.put("error", "UnresolvedCollection");
                body.put("message", "Aggregation pipeline contains an unresolved $lookup.from. MetadataRegistry must resolve target collections.");
                return Response.status(422).entity(body).build();
            }

            // Execute aggregation pipeline against the root collection
            String realm = resolveRealm(req.realm);
            MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
            Response unpoliced = requireLookupPolicies(pipeline, policiesByCollection, new MongoAggregationCompiler());
            if (unpoliced != null) {
                return unpoliced;
            }
            String rootCollection = resolveCollectionName(root, ds);

            // SECURITY: derive root row-level security filters (DataDomain scope + rule constraints)
            Filter[] securedFilters = securedFilterArray(Collections.emptyList(), root);
            MongoAggregationCompiler compiler = new MongoAggregationCompiler(ds);
            Document securedMatch = null;
            if (securedFilters != null && securedFilters.length > 0) {
                Filter combined = (securedFilters.length == 1)
                        ? securedFilters[0]
                        : Filters.and(securedFilters);
                securedMatch = compiler.compileMatch(combined);
            }

            // Strip out non-executable marker stages and prepend row security
            List<org.bson.conversions.Bson> clean = new java.util.ArrayList<>();
            if (securedMatch != null && !securedMatch.isEmpty()) {
                clean.add(new Document("$match", securedMatch));
            }
            for (org.bson.conversions.Bson s : pipeline) {
                if (s instanceof org.bson.Document d && d.containsKey("$plannedExpandPaths")) {
                    continue; // drop marker
                }
                clean.add(s);
            }

            // SECURITY: apply field-level exclusions at the root level so forbidden fields never leave Mongo
            Set<String> excludedFields = excludedFieldPaths(root);
            if (excludedFields != null && !excludedFields.isEmpty()) {
                Document projectDoc = new Document();
                for (String field : excludedFields) {
                    if (field != null && !field.isBlank()) {
                        projectDoc.append(field, 0);
                    }
                }
                if (!projectDoc.isEmpty()) {
                    clean.add(new Document("$project", projectDoc));
                }
            }

            // Determine paging values for the Collection envelope
            int effLimit = (limit != null) ? limit : 50;
            int effSkip = (skip != null) ? skip : 0;

            // Run aggregation and wrap results
            List<org.bson.Document> rows = ds.getDatabase()
                    .getCollection(rootCollection)
                    .aggregate(clean, org.bson.Document.class)
                    .into(new java.util.ArrayList<>());
            // expand(@relation): targets are read after the root page, under the target's own policy
            try {
                RelationExpansion.hydrateIfRequested(realm, root, rows, pr.getRelationExpands());
            } catch (RelationExpansionException refused) {
                return relationExpandRefused(refused);
            }
            Collection<org.bson.Document> col = new Collection<>(rows, effSkip, effLimit, req.query);
            return Response.ok(col).build();
        }
        // FILTER path using Morphia
        String realm = resolveRealm(req.realm);
        Datastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        // SECURITY: AND the caller's parsed filter with the row-level security filter array
        // (DataDomain scope + rule filterConstraints) so results are scoped to the caller's
        // org/account/tenant/dataSegment/owner boundary within the realm. Mirrors MorphiaRepo.
        List<Filter> baseFilters = new ArrayList<>();
        if (planned.getFilter() != null) {
            baseFilters.add(planned.getFilter());
        }
        Filter[] securedFilters = securedFilterArray(baseFilters, root);
        Query<? extends UnversionedBaseModel> q = ds.find(root).filter(securedFilters);
        int fLimit = req.page != null && req.page.limit != null ? req.page.limit : 50;
        int fSkip = req.page != null && req.page.skip != null ? req.page.skip : 0;
        FindOptions fo = new FindOptions().limit(fLimit).skip(fSkip);
        // SECURITY: strip field-level excluded paths (deny-wins) at the datastore.
        applyExcludedFieldProjection(fo, root);
        List<?> rows = q.iterator(fo).toList();
        Collection<?> col = new Collection<>(rows, fSkip, fLimit, req.query);
        return Response.ok(col).build();
    }

    // ========================================================================
    // COUNT ENDPOINT
    // ========================================================================

    @POST
    @Path("/count")
    @FunctionalAction("count")
    public Response count(CountRequest req) {
        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        String realm = resolveRealm(req.realm);
        Datastore ds = morphiaDataStoreWrapper.getDataStore(realm);

        try {
            // SECURITY: build the caller's parsed filter (if any), then AND it with the row-level
            // security filter array before counting, so the count reflects only rows in the
            // caller's DataDomain. Mirrors the governed read path in MorphiaRepo.
            List<Filter> baseFilters = new ArrayList<>();
            if (req.query != null && !req.query.isBlank()) {
                Map<String, String> variableMap = variableMapForQuery(req.realm, root);
                PlannedQuery planned = MorphiaUtils.convertToPlannedQuery(req.query, root, null, null, null, variableMap);
                if (planned.getMode() == PlannerResult.Mode.AGGREGATION) {
                    Map<String, Object> error = new HashMap<>();
                    error.put("error", "InvalidQuery");
                    error.put("message", "Count queries cannot use expand() - only simple filter queries are supported");
                    return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
                }
                if (planned.getFilter() != null) {
                    baseFilters.add(planned.getFilter());
                }
            }
            Filter[] securedFilters = securedFilterArray(baseFilters, root);
            Query<? extends UnversionedBaseModel> q = ds.find(root).filter(securedFilters);

            long count = q.count();

            CountResponse response = new CountResponse();
            response.count = count;
            response.rootType = root.getName();
            response.query = req.query;
            return Response.ok(response).build();
        } catch (WebApplicationException typed) {
            throw typed; // a policy refusal stays a 403, not a generic count failure
        } catch (Exception e) {
            Log.errorf(e, "Failed to count entities of type %s", root.getName());
            Map<String, Object> error = new HashMap<>();
            error.put("error", "CountFailed");
            error.put("message", "Failed to count entities: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    // ========================================================================
    // AGGREGATE (GROUP BY / METRIC ROLLUPS) ENDPOINT
    // ========================================================================

    public static final int DEFAULT_AGGREGATE_LIMIT = 100;
    public static final int MAX_AGGREGATE_LIMIT = 2_000;
    public static final int MAX_AGGREGATE_SKIP = 10_000;

    @POST
    @Path("/aggregate")
    @FunctionalAction("find")
    public Response aggregate(AggregateRequest req) {
        if (req == null) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "InvalidRequest", "code", "request_missing",
                            "message", "Aggregate request body is required"))
                    .build();
        }
        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        String realm = resolveRealm(req.realm);
        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        MongoAggregationCompiler compiler = new MongoAggregationCompiler(ds);

        int effLimit = (req.page != null && req.page.limit != null) ? req.page.limit
                : (req.limit != null ? req.limit : DEFAULT_AGGREGATE_LIMIT);
        int effSkip = (req.page != null && req.page.skip != null) ? req.page.skip
                : (req.offset != null ? req.offset : 0);
        if (effLimit < 1 || effLimit > MAX_AGGREGATE_LIMIT) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "InvalidLimit", "code",
                            effLimit > MAX_AGGREGATE_LIMIT ? "limit_exceeds_max" : "invalid_limit",
                            "message", "limit must be between 1 and " + MAX_AGGREGATE_LIMIT))
                    .build();
        }
        if (effSkip < 0 || effSkip > MAX_AGGREGATE_SKIP) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "InvalidOffset", "code", "invalid_offset",
                            "message", "offset/skip must be between 0 and " + MAX_AGGREGATE_SKIP))
                    .build();
        }

        try {
            List<Filter> baseFilters = new ArrayList<>();
            Filter callerFilter = null;
            if (req.query != null && !req.query.isBlank()) {
                Map<String, String> variableMap = variableMapForQuery(req.realm, root);
                PlannedQuery planned = MorphiaUtils.convertToPlannedQuery(
                        req.query, root, null, null, null, variableMap);
                if (planned.getMode() == PlannerResult.Mode.AGGREGATION) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", "InvalidQuery", "code", "expand_not_supported_in_aggregate",
                                    "message", "Aggregate queries cannot use expand()"))
                            .build();
                }
                callerFilter = planned.getFilter();
                if (callerFilter != null) {
                    baseFilters.add(callerFilter);
                }
            }

            // SECURITY (1): Pre-authorize root domain + gateway row filters BEFORE any field check or Mongo call.
            Filter[] securedFilters = securedFilterArray(baseFilters, root);
            Set<String> excludedFields = excludedFieldPaths(root, "find");

            // SECURITY (2): Fail-closed 403 if caller filter, groupBy, or any measure references an excluded field.
            if (callerFilter != null && !excludedFields.isEmpty()) {
                for (String refField : compiler.extractReferencedFields(callerFilter)) {
                    if (overlapsExcludedField(refField, excludedFields)) {
                        return Response.status(Response.Status.FORBIDDEN)
                                .entity(Map.of("error", "ForbiddenField", "code", "filter_on_excluded_field",
                                        "message", "Cannot filter on policy-excluded field '" + refField + "'"))
                                .build();
                    }
                }
            }

            List<String> rawGroups = req.groupBy == null ? List.of() : req.groupBy;
            Map<String, String> aliasMap = req.groupByAliases == null ? Map.of() : req.groupByAliases;
            List<MongoAggregationCompiler.GroupDimension> groupDims = new ArrayList<>(rawGroups.size());
            for (String g : rawGroups) {
                if (g == null || g.isBlank()) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", "InvalidGroupBy", "code", "invalid_group_by",
                                    "message", "groupBy field cannot be blank"))
                            .build();
                }
                String trimmed = g.trim();
                if (overlapsExcludedField(trimmed, excludedFields)) {
                    return Response.status(Response.Status.FORBIDDEN)
                            .entity(Map.of("error", "ForbiddenField", "code", "aggregate_on_excluded_field",
                                    "message", "Cannot group by policy-excluded field '" + trimmed + "'"))
                            .build();
                }
                String mappedAlias = aliasMap.get(trimmed);
                groupDims.add(new MongoAggregationCompiler.GroupDimension(
                        trimmed, (mappedAlias == null || mappedAlias.isBlank()) ? trimmed : mappedAlias.trim()));
            }

            if (req.measures == null || req.measures.isEmpty()) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(Map.of("error", "InvalidMeasures", "code", "measures_required",
                                "message", "At least one aggregate measure is required"))
                        .build();
            }
            List<MongoAggregationCompiler.MeasureSpec> measureSpecs = new ArrayList<>(req.measures.size());
            for (AggregateMeasure m : req.measures) {
                if (m == null || m.op == null || m.op.isBlank() || m.alias == null || m.alias.isBlank()) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", "InvalidMeasures", "code", "invalid_measure",
                                    "message", "Each measure requires 'alias' and 'op'"))
                            .build();
                }
                MongoAggregationCompiler.AggregateOp op;
                try {
                    op = MongoAggregationCompiler.AggregateOp.valueOf(
                            m.op.trim().toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException badOp) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", "InvalidMeasures", "code", "unsupported_aggregate_op",
                                    "message", "Unsupported aggregate op '" + m.op + "'"))
                            .build();
                }
                String field = (m.field == null || m.field.isBlank()) ? null : m.field.trim();
                if (field != null && overlapsExcludedField(field, excludedFields)) {
                    return Response.status(Response.Status.FORBIDDEN)
                            .entity(Map.of("error", "ForbiddenField", "code", "aggregate_on_excluded_field",
                                    "message", "Cannot aggregate policy-excluded field '" + field + "'"))
                            .build();
                }
                measureSpecs.add(new MongoAggregationCompiler.MeasureSpec(m.alias.trim(), op, field));
            }

            List<MongoAggregationCompiler.HavingSpec> havingSpecs = new ArrayList<>();
            if (req.having != null) {
                for (AggregateHaving h : req.having) {
                    if (h == null || h.alias == null || h.alias.isBlank() || h.op == null || h.op.isBlank()) {
                        return Response.status(Response.Status.BAD_REQUEST)
                                .entity(Map.of("error", "InvalidHaving", "code", "invalid_having",
                                        "message", "Each having entry requires 'alias' and 'op'"))
                                .build();
                    }
                    MongoAggregationCompiler.HavingOp hop;
                    try {
                        hop = MongoAggregationCompiler.HavingOp.valueOf(
                                h.op.trim().toUpperCase(java.util.Locale.ROOT));
                    } catch (IllegalArgumentException badHop) {
                        return Response.status(Response.Status.BAD_REQUEST)
                                .entity(Map.of("error", "InvalidHaving", "code", "unsupported_having_op",
                                        "message", "Unsupported having op '" + h.op + "'"))
                                .build();
                    }
                    havingSpecs.add(new MongoAggregationCompiler.HavingSpec(h.alias.trim(), hop, h.value));
                }
            }

            List<MongoAggregationCompiler.GroupSortField> sortFields = new ArrayList<>();
            if (req.sort != null) {
                for (SortSpec s : req.sort) {
                    if (s == null || s.field == null || s.field.isBlank()) {
                        return Response.status(Response.Status.BAD_REQUEST)
                                .entity(Map.of("error", "InvalidSort", "code", "invalid_sort",
                                        "message", "Sort entry requires 'field'"))
                                .build();
                    }
                    String f = s.field.trim();
                    boolean asc = true;
                    if (f.startsWith("-")) {
                        asc = false;
                        f = f.substring(1).trim();
                    } else if (s.dir != null && s.dir.trim().equalsIgnoreCase("DESC")) {
                        asc = false;
                    }
                    sortFields.add(new MongoAggregationCompiler.GroupSortField(f, asc));
                }
            }

            Filter combinedFilter = null;
            if (securedFilters != null && securedFilters.length > 0) {
                combinedFilter = (securedFilters.length == 1)
                        ? securedFilters[0]
                        : Filters.and(securedFilters);
            }

            MongoAggregationCompiler.GroupAggregateSpec spec =
                    new MongoAggregationCompiler.GroupAggregateSpec(
                            combinedFilter,
                            groupDims,
                            measureSpecs,
                            havingSpecs,
                            sortFields,
                            effLimit + 1,
                            effSkip);

            List<org.bson.conversions.Bson> pipeline = compiler.compileGroupAggregate(spec);
            EntityModel rootModel = ds.getMapper().getEntityModel(root);
            String rootCollection = rootModel.collectionName();

            List<Document> rawDocs = ds.getDatabase()
                    .getCollection(rootCollection)
                    .aggregate(pipeline, Document.class)
                    .into(new ArrayList<>());

            List<Map<String, Object>> mappedRows = MongoAggregationCompiler.remapOutputAliases(rawDocs, spec);
            if (groupDims.isEmpty() && mappedRows.isEmpty() && effSkip == 0) {
                Map<String, Object> grandTotal = new java.util.LinkedHashMap<>();
                for (MongoAggregationCompiler.MeasureSpec m : measureSpecs) {
                    grandTotal.put(m.alias(),
                            (m.op() == MongoAggregationCompiler.AggregateOp.COUNT
                                    || m.op() == MongoAggregationCompiler.AggregateOp.COUNT_DISTINCT) ? 0L : null);
                }
                if (satisfiesHaving(grandTotal, havingSpecs)) {
                    mappedRows = new ArrayList<>(List.of(grandTotal));
                }
            }

            boolean hasMore = mappedRows.size() > effLimit;
            if (hasMore) {
                mappedRows = new ArrayList<>(mappedRows.subList(0, effLimit));
            }

            AggregateResponse resp = new AggregateResponse();
            resp.rootType = root.getName();
            resp.query = req.query;
            resp.groupBy = groupDims.stream().map(MongoAggregationCompiler.GroupDimension::alias).toList();
            resp.rows = mappedRows;
            resp.limit = effLimit;
            resp.offset = effSkip;
            resp.hasMore = hasMore;
            return Response.ok(resp).build();
        } catch (IllegalArgumentException badSpec) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "InvalidAggregate", "code", "invalid_aggregate_spec",
                            "message", badSpec.getMessage()))
                    .build();
        } catch (WebApplicationException typed) {
            throw typed;
        } catch (Exception e) {
            Log.errorf(e, "Failed to aggregate entities of type %s", root.getName());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "AggregateFailed", "code", "aggregate_execution_failed",
                            "message", "Failed to aggregate entities: " + e.getMessage()))
                    .build();
        }
    }

    private static boolean overlapsExcludedField(String fieldPath, Set<String> excludedFields) {
        if (fieldPath == null || excludedFields == null || excludedFields.isEmpty()) {
            return false;
        }
        String f = fieldPath.trim();
        for (String raw : excludedFields) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String e = raw.trim();
            if (f.equals(e) || f.startsWith(e + ".") || e.startsWith(f + ".")) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean satisfiesHaving(
            Map<String, Object> row, List<MongoAggregationCompiler.HavingSpec> havings) {
        for (MongoAggregationCompiler.HavingSpec h : havings) {
            Object actual = row.get(h.alias());
            Object expected = h.value();
            boolean ok = switch (h.op()) {
                case EQ -> java.util.Objects.equals(actual, expected) || compareNumeric(actual, expected) == 0;
                case NE -> !(java.util.Objects.equals(actual, expected) || compareNumeric(actual, expected) == 0);
                case GT -> compareValues(actual, expected) != null && compareValues(actual, expected) > 0;
                case GTE -> compareValues(actual, expected) != null && compareValues(actual, expected) >= 0;
                case LT -> compareValues(actual, expected) != null && compareValues(actual, expected) < 0;
                case LTE -> compareValues(actual, expected) != null && compareValues(actual, expected) <= 0;
            };
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static int compareNumeric(Object a, Object b) {
        if (a instanceof Number na && b instanceof Number nb) {
            return new java.math.BigDecimal(na.toString()).compareTo(new java.math.BigDecimal(nb.toString()));
        }
        return Integer.MIN_VALUE;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Integer compareValues(Object a, Object b) {
        if (a == null || b == null) {
            return null;
        }
        if (a instanceof Number na && b instanceof Number nb) {
            return new java.math.BigDecimal(na.toString()).compareTo(new java.math.BigDecimal(nb.toString()));
        }
        if (a instanceof Comparable ca && a.getClass().isInstance(b)) {
            return ca.compareTo(b);
        }
        return null;
    }

    // ========================================================================
    // SAVE ENDPOINT
    // ========================================================================

    /**
     * Saves (inserts or updates) an entity of the specified rootType.
     *
     * <p>If the entity has an _id field, it will be updated if it exists or inserted if not.
     * If no _id is provided, a new entity will be inserted.</p>
     *
     * <p>Example request:</p>
     * <pre>{@code
     * POST /api/query/save
     * {
     *   "rootType": "Location",
     *   "realm": "my-tenant",
     *   "entity": {
     *     "refName": "LOC-001",
     *     "name": "Main Warehouse",
     *     "status": "ACTIVE"
     *   }
     * }
     * }</pre>
     *
     * @param req the save request containing rootType, optional realm, and entity data
     * @return the saved entity with its generated/updated _id
     */
    @POST
    @Path("/save")
    @FunctionalAction("save")
    public Response save(SaveRequest req) {
        if (req.entity == null) {
            throw new BadRequestException("entity is required");
        }

        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        String realm = resolveRealm(req.realm);
        Datastore ds = morphiaDataStoreWrapper.getDataStore(realm);

        try {
            // Convert the Map to the target entity type
            UnversionedBaseModel entity = objectMapper.convertValue(req.entity, root);
            @SuppressWarnings("unchecked")
            BaseMorphiaRepo<UnversionedBaseModel> repo =
                    resolveRepo((Class<UnversionedBaseModel>) root);

            Set<String> writeExcluded = excludedFieldPaths(root, "save");
            Set<String> responseExcluded = new java.util.HashSet<>(excludedFieldPaths(root));
            responseExcluded.addAll(writeExcluded);
            governEntityForSave(ds, root, entity, writeExcluded);

            // Morphia save is insert-only; updates must use merge. Reuse the registered
            // repository in both cases so validation, policy-preservation, and
            // state-transition checks remain centralized.
            UnversionedBaseModel saved;
            try (var clientNames = RefNameContract.clientSuppliedRefNames()) {
                saved = entity.getId() == null
                        ? repo.save(realm, entity)
                        : repo.merge(ds, entity);
            }

            // The generic response is a DTO map, so the REST model interceptor cannot
            // mask it. Apply the same policy before materializing the response payload.
            FieldPolicyEnforcer.mask(saved, responseExcluded);

            SaveResponse response = new SaveResponse();
            response.id = saved.getId() != null ? saved.getId().toHexString() : null;
            response.entity = objectMapper.convertValue(saved, Map.class);
            response.rootType = root.getName();

            return Response.ok(response).build();
        } catch (WebApplicationException | DataDomainGovernanceException | SecurityCheckException e) {
            throw e;
        } catch (RefNameViolationException | jakarta.validation.ConstraintViolationException e) {
            // Typed validation failures; their exception mappers render 400/409 with diagnostics instead of a 500.
            throw e;
        } catch (SecurityException e) {
            // Repository policy denials are authorization failures.  Do not disguise them
            // as generic save failures (500), since clients must be able to distinguish a
            // forbidden field/row mutation from an infrastructure failure.
            throw new ForbiddenException(e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            Log.errorf(e, "Failed to convert entity to type %s", root.getName());
            Map<String, Object> error = new HashMap<>();
            error.put("error", "InvalidEntity");
            error.put("message", "Failed to convert entity to " + root.getSimpleName() + ": " + e.getMessage());
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        } catch (Exception e) {
            Log.errorf(e, "Failed to save entity of type %s", root.getName());
            Map<String, Object> error = new HashMap<>();
            error.put("error", "SaveFailed");
            error.put("message", "Failed to save entity: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    /**
     * Applies the same row/field governance expected by a typed Morphia resource before the
     * generic save delegates to its registered repository.
     *
     * <p>Creates are placed in the DataDomain the caller resolves to (principal plus DataDomain
     * policy, as for typed resources). Updates must resolve the existing row through the secured
     * filter, keep its DataDomain, and restore fields excluded by policy before repository
     * validation and persistence. A request body naming any other DataDomain is rejected rather
     * than silently rewritten. An unknown id is treated as not-found rather than an upsert so a
     * caller cannot manufacture a cross-domain record with a chosen identifier.</p>
     */
    private void governEntityForSave(
            Datastore datastore,
            Class<? extends UnversionedBaseModel> root,
            UnversionedBaseModel entity, Set<String> writeExcluded) {
        if (SecurityContext.isIgnoringRules()) {
            return;
        }

        PrincipalContext principal = SecurityContext.getPrincipalContext()
                .orElseThrow(() -> ungovernedMutation("PrincipalContext"));
        SecurityContext.getResourceContext()
                .orElseThrow(() -> ungovernedMutation("ResourceContext"));

        if (entity.getId() == null) {
            if (principal.getDataDomain() == null) {
                throw ungovernedMutation("principal DataDomain");
            }

            DataDomain expected = createDataDomainResolver.resolveForCreate(
                    entity.bmFunctionalArea(), entity.bmFunctionalDomain());
            if (entity.getDataDomain() != null && !entity.getDataDomain().equals(expected)) {
                throw new DataDomainGovernanceException(
                        DataDomainGovernanceException.Code.DATA_DOMAIN_NOT_PERMITTED,
                        "The request entity names a dataDomain the caller is not governed by; omit dataDomain on create");
            }
            FieldPolicyEnforcer.assertUnset(entity, writeExcluded);
            entity.setDataDomain(expected);
            enforceDomainWriteFilters(principal, root, entity);
            return;
        }

        List<Filter> idFilters = new ArrayList<>();
        idFilters.add(Filters.eq("_id", entity.getId()));
        // The row must be one the caller may update under both the gateway's rules and the root's own.
        UnversionedBaseModel stored = datastore.find(root)
                .filter(securedFilterArray(idFilters, root))
                .first();
        if (stored == null) {
            throw new NotFoundException("Entity was not found in the caller's governed data scope");
        }

        if (entity.getDataDomain() != null && !entity.getDataDomain().equals(stored.getDataDomain())) {
            throw new DataDomainGovernanceException(
                    DataDomainGovernanceException.Code.DATA_DOMAIN_NOT_PERMITTED,
                    "The dataDomain of an existing " + root.getSimpleName() + " cannot be changed through this API");
        }
        entity.setDataDomain(stored.getDataDomain());
        for (String path : writeExcluded) {
            try {
                FieldPolicyEnforcer.copyPath(stored, entity, path);
            } catch (ReflectiveOperationException e) {
                throw new WebApplicationException(
                        Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                                .entity(Map.of(
                                        "error", "FieldPolicyEnforcementFailed",
                                        "message", "A protected field could not be preserved; the save was rejected."))
                                .build());
            }
        }
        enforceDomainWriteFilters(principal, root, entity);
    }

    private WebApplicationException ungovernedMutation(String missingContext) {
        Log.warnf("QueryGateway refusing ungoverned save: missing %s", missingContext);
        return new WebApplicationException(
                Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity(Map.of(
                                "error", "SecurityContextMissing",
                                "message", "Save cannot be governed: security context is not established for this request."))
                        .build());
    }

    // ========================================================================
    // DELETE ENDPOINTS
    // ========================================================================

    /**
     * Deletes an entity by its ID.
     *
     * <p>Example request:</p>
     * <pre>{@code
     * DELETE /api/query/delete
     * {
     *   "rootType": "Location",
     *   "realm": "my-tenant",
     *   "id": "507f1f77bcf86cd799439011"
     * }
     * }</pre>
     *
     * @param req the delete request containing rootType, optional realm, and entity id
     * @return success status with deleted count
     */
    @POST
    @Path("/delete")
    @FunctionalAction("delete")
    public Response delete(DeleteRequest req) {
        if (req.id == null || req.id.isBlank()) {
            throw new BadRequestException("id is required");
        }

        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        String realm = resolveRealm(req.realm);
        Datastore ds = morphiaDataStoreWrapper.getDataStore(realm);

        try {
            ObjectId objectId = new ObjectId(req.id);
            // SECURITY: match on _id AND the row-level security filter so a row outside the
            // caller's DataDomain is simply not found. We return 404 in that case (below) without
            // distinguishing not-found from not-permitted, to avoid leaking row existence.
            List<Filter> baseFilters = new ArrayList<>();
            baseFilters.add(Filters.eq("_id", objectId));
            Filter[] securedFilters = securedFilterArray(baseFilters, root);
            Query<? extends UnversionedBaseModel> query = ds.find(root).filter(securedFilters);
            UnversionedBaseModel entity = query.first();
            if (entity == null) {
                DeleteResponse notFound = new DeleteResponse();
                notFound.deletedCount = 0;
                notFound.id = req.id;
                notFound.rootType = root.getName();
                notFound.success = false;
                return Response.status(Response.Status.NOT_FOUND).entity(notFound).build();
            }
            deleteValidationService.validateBeforeDelete(realm, entity);
            var result = query.delete();

            DeleteResponse response = new DeleteResponse();
            response.deletedCount = result.getDeletedCount();
            response.id = req.id;
            response.rootType = root.getName();
            response.success = result.getDeletedCount() > 0;
            return Response.ok(response).build();
        } catch (WebApplicationException typed) {
            throw typed; // a policy refusal stays a 403, not "DeleteBlocked"
        } catch (IllegalArgumentException e) {
            Log.errorf(e, "Invalid ObjectId format: %s", req.id);
            Map<String, Object> error = new HashMap<>();
            error.put("error", "InvalidId");
            error.put("message", "Invalid ObjectId format: " + req.id);
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        } catch (ReferentialIntegrityViolationException e) {
            Map<String, Object> error = new HashMap<>();
            error.put("error", "ReferentialIntegrity");
            error.put("message", e.getMessage());
            return Response.status(409).entity(error).build();
        } catch (RuntimeException e) {
            Map<String, Object> error = new HashMap<>();
            error.put("error", "DeleteBlocked");
            error.put("message", e.getMessage());
            return Response.status(409).entity(error).build();
        } catch (Exception e) {
            Log.errorf(e, "Failed to delete entity of type %s with id %s", root.getName(), req.id);
            Map<String, Object> error = new HashMap<>();
            error.put("error", "DeleteFailed");
            error.put("message", "Failed to delete entity: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    /**
     * Deletes multiple entities matching a query.
     *
     * <p>Example request:</p>
     * <pre>{@code
     * POST /api/query/deleteMany
     * {
     *   "rootType": "Location",
     *   "realm": "my-tenant",
     *   "query": "status:INACTIVE"
     * }
     * }</pre>
     *
     * @param req the delete request containing rootType, optional realm, and query
     * @return success status with deleted count
     */
    @POST
    @Path("/deleteMany")
    @FunctionalAction("deleteMany")
    public Response deleteMany(DeleteManyRequest req) {
        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        String realm = resolveRealm(req.realm);
        Datastore ds = morphiaDataStoreWrapper.getDataStore(realm);

        try {
            // SECURITY: AND the caller's parsed filter with the row-level security filter array so
            // only rows inside the caller's DataDomain are matched (and therefore deleted). Without
            // this, deleteMany could read+delete rows across DataDomain boundaries.
            List<Filter> baseFilters = new ArrayList<>();

            // Apply query filter if provided
            if (req.query != null && !req.query.isBlank()) {
                Map<String, String> variableMap = variableMapForQuery(req.realm, root);
                if (new com.e2eq.framework.model.persistent.morphia.planner.QueryPlanner()
                        .analyze(req.query).getMode() == PlannerResult.Mode.AGGREGATION) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", "InvalidQuery", "message",
                                    "Delete queries cannot use expand() - only simple filter queries are supported")).build();
                }
                PlannedQuery planned = MorphiaUtils.convertToPlannedQuery(req.query, root, null, null, null, variableMap);
                if (planned.getMode() == PlannerResult.Mode.AGGREGATION) {
                    Map<String, Object> error = new HashMap<>();
                    error.put("error", "InvalidQuery");
                    error.put("message", "Delete queries cannot use expand() - only simple filter queries are supported");
                    return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
                }
                if (planned.getFilter() != null) {
                    baseFilters.add(planned.getFilter());
                }
            }
            Filter[] securedFilters = securedFilterArray(baseFilters, root);
            Query<? extends UnversionedBaseModel> query = ds.find(root).filter(securedFilters);

            // Load matching entities (capped) so we can validate each before delete
            List<? extends UnversionedBaseModel> toDelete = query
                    .iterator(new FindOptions().limit(maxDeleteManyMatches + 1))
                    .toList();
            if (toDelete.size() > maxDeleteManyMatches) {
                Map<String, Object> error = new HashMap<>();
                error.put("error", "TooManyMatches");
                error.put("message", "Query matches more than " + maxDeleteManyMatches + " entities. Narrow the filter or increase quantum.queryGateway.deleteMany.maxMatches.");
                return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
            }
            for (UnversionedBaseModel entity : toDelete) {
                deleteValidationService.validateBeforeDelete(realm, entity);
            }
            if (toDelete.isEmpty()) {
                DeleteManyResponse empty = new DeleteManyResponse();
                empty.deletedCount = 0;
                empty.query = req.query;
                empty.rootType = root.getName();
                empty.success = true;
                return Response.ok(empty).build();
            }
            var ids = toDelete.stream().map(UnversionedBaseModel::getId).filter(java.util.Objects::nonNull).toList();
            var result = ds.find(root).filter(Filters.in("_id", ids)).delete(new dev.morphia.DeleteOptions().multi(true));

            DeleteManyResponse response = new DeleteManyResponse();
            response.deletedCount = result.getDeletedCount();
            response.query = req.query;
            response.rootType = root.getName();
            response.success = true;

            return Response.ok(response).build();
        } catch (WebApplicationException typed) {
            throw typed; // a policy refusal stays a 403, not "DeleteBlocked"
        } catch (ReferentialIntegrityViolationException e) {
            Map<String, Object> error = new HashMap<>();
            error.put("error", "ReferentialIntegrity");
            error.put("message", e.getMessage());
            return Response.status(409).entity(error).build();
        } catch (RuntimeException e) {
            Map<String, Object> error = new HashMap<>();
            error.put("error", "DeleteBlocked");
            error.put("message", e.getMessage());
            return Response.status(409).entity(error).build();
        } catch (Exception e) {
            Log.errorf(e, "Failed to delete entities of type %s with query %s", root.getName(), req.query);
            Map<String, Object> error = new HashMap<>();
            error.put("error", "DeleteFailed");
            error.put("message", "Failed to delete entities: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    // ========================================================================
    // IMPORT / EXPORT ENDPOINTS
    // ========================================================================

    /**
     * Resolves a BaseMorphiaRepo for the given entity class by iterating all CDI-managed repos.
     */
    @SuppressWarnings("unchecked")
    private <T extends UnversionedBaseModel> BaseMorphiaRepo<T> resolveRepo(Class<T> rootClass) {
        for (BaseMorphiaRepo<? extends UnversionedBaseModel> repo : allRepos) {
            if (repo.getPersistentClass() != null && repo.getPersistentClass().equals(rootClass)) {
                return (BaseMorphiaRepo<T>) repo;
            }
        }
        throw new BadRequestException("No repository found for type: " + rootClass.getName()
                + ". Import/export requires a registered MorphiaRepo for this entity type.");
    }

    /**
     * Analyze a CSV for import. Creates an import session with a preview of rows,
     * their intents (INSERT/UPDATE/SKIP), and any validation errors.
     *
     * <p>Provide CSV data either inline via {@code csvContent} or as a server-side
     * file path via {@code csvFilePath}. Exactly one must be specified.</p>
     */
    @POST
    @Path("/import/analyze")
    @FunctionalAction("importAnalyze")
    public Response importAnalyze(ImportAnalyzeRequest req) {
        if (req.columns == null || req.columns.isEmpty()) {
            throw new BadRequestException("columns is required (ordered list of entity field names matching CSV columns)");
        }
        boolean hasContent = req.csvContent != null && !req.csvContent.isBlank();
        boolean hasFile = req.csvFilePath != null && !req.csvFilePath.isBlank();
        if (!hasContent && !hasFile) {
            throw new BadRequestException("Either csvContent or csvFilePath is required");
        }
        if (hasContent && hasFile) {
            throw new BadRequestException("Provide either csvContent or csvFilePath, not both");
        }

        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        @SuppressWarnings("unchecked")
        BaseMorphiaRepo<UnversionedBaseModel> repo = resolveRepo((Class<UnversionedBaseModel>) root);

        char fieldSep = (req.fieldSeparator != null && !req.fieldSeparator.isEmpty()) ? req.fieldSeparator.charAt(0) : ',';
        char quoteChar = (req.quoteChar != null && !req.quoteChar.isEmpty()) ? req.quoteChar.charAt(0) : '"';
        Charset charset = (req.charset != null && !req.charset.isBlank()) ? Charset.forName(req.charset) : StandardCharsets.UTF_8;

        try {
            InputStream inputStream;
            if (hasContent) {
                inputStream = new ByteArrayInputStream(req.csvContent.getBytes(charset));
            } else {
                File csvFile = new File(req.csvFilePath);
                if (!csvFile.exists() || !csvFile.isFile()) {
                    throw new BadRequestException("CSV file not found: " + req.csvFilePath);
                }
                inputStream = new FileInputStream(csvFile);
            }

            // Analysis reads existing rows to tell inserts from updates: run it under the root's own
            // area (see requireDomainCoversGateway), so it cannot reveal rows a gateway find would not.
            ResourceContext domainRc = rootDomainContext(root);
            requireDomainCoversGateway(root, domainRc);
            CSVImportHelper.ImportResult<UnversionedBaseModel> result;
            try (SecurityCallScope.Scope ignored = SecurityCallScope.openResourceOnly(domainRc)) {
                result = csvImportHelper.analyzeCSV(
                        repo, inputStream, fieldSep, quoteChar, true, req.columns, charset, false, "QUOTE_WHERE_ESSENTIAL");
            }

            ImportAnalyzeResponse response = new ImportAnalyzeResponse();
            response.sessionId = result.getSessionId();
            response.rootType = root.getName();
            response.totalRows = result.getTotalRows();
            response.validRows = result.getValidRows();
            response.errorRows = result.getErrorRows();
            response.insertCount = result.getInsertCount();
            response.updateCount = result.getUpdateCount();

            // Build preview from row results (up to 100)
            response.previewRows = new ArrayList<>();
            List<CSVImportHelper.ImportRowResult<UnversionedBaseModel>> rowResults = result.getRowResults();
            int previewLimit = Math.min(rowResults.size(), 100);
            for (int i = 0; i < previewLimit; i++) {
                CSVImportHelper.ImportRowResult<UnversionedBaseModel> rr = rowResults.get(i);
                ImportRowPreview preview = new ImportRowPreview();
                preview.rowNumber = rr.getRowNumber();
                preview.refName = rr.getRefName();
                preview.intent = rr.getIntent() != null ? rr.getIntent().name() : null;
                preview.hasErrors = rr.hasErrors();
                if (rr.getErrors() != null && !rr.getErrors().isEmpty()) {
                    preview.errors = new ArrayList<>();
                    for (CSVImportHelper.FieldError fe : rr.getErrors()) {
                        ImportFieldError ife = new ImportFieldError();
                        ife.field = fe.getField();
                        ife.message = fe.getMessage();
                        ife.code = fe.getCode() != null ? fe.getCode().name() : null;
                        preview.errors.add(ife);
                    }
                }
                response.previewRows.add(preview);
            }

            return Response.ok(response).build();
        } catch (WebApplicationException e) {
            throw e; // bad requests and policy refusals keep their status
        } catch (Exception e) {
            Log.errorf(e, "Failed to analyze CSV import for type %s", req.rootType);
            Map<String, Object> error = new HashMap<>();
            error.put("error", "ImportAnalyzeFailed");
            error.put("message", "Failed to analyze CSV: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    /**
     * Fetch analyzed CSV rows for an import session with pagination.
     * Useful for reviewing errors or large imports before committing.
     */
    @POST
    @Path("/import/rows")
    @FunctionalAction("importRows")
    public Response importRows(ImportRowsRequest req) {
        if (req.sessionId == null || req.sessionId.isBlank()) {
            throw new BadRequestException("sessionId is required");
        }

        try {
            int skip = (req.skip != null) ? req.skip : 0;
            int limit = (req.limit != null) ? req.limit : 50;
            String realm = resolveRealm(req.realm);

            // Build filter query for ImportSessionRow
            StringBuilder filter = new StringBuilder("sessionRefName:" + req.sessionId);
            if (req.onlyErrors != null && req.onlyErrors) {
                filter.append(" && hasErrors:true");
            }
            if (req.intent != null && !req.intent.isBlank()) {
                filter.append(" && intent:").append(req.intent);
            }

            List<ImportSessionRow> rows = importSessionRowRepo.getListByQuery(
                    realm, skip, limit, filter.toString(), null, null);

            ImportRowsResponse response = new ImportRowsResponse();
            response.sessionId = req.sessionId;
            response.rows = new ArrayList<>();
            for (ImportSessionRow row : rows) {
                Map<String, Object> rowMap = new HashMap<>();
                rowMap.put("rowNumber", row.getRowNumber());
                rowMap.put("intent", row.getIntent());
                rowMap.put("hasErrors", row.isHasErrors());
                rowMap.put("rawLine", row.getRawLine());
                if (row.getErrorsJson() != null) {
                    rowMap.put("errors", objectMapper.readValue(row.getErrorsJson(), List.class));
                }
                if (row.getRecordJson() != null) {
                    rowMap.put("record", objectMapper.readValue(row.getRecordJson(), Map.class));
                }
                response.rows.add(rowMap);
            }

            return Response.ok(response).build();
        } catch (BadRequestException e) {
            throw e;
        } catch (Exception e) {
            Log.errorf(e, "Failed to fetch import session rows for session %s", req.sessionId);
            Map<String, Object> error = new HashMap<>();
            error.put("error", "ImportRowsFailed");
            error.put("message", "Failed to fetch import rows: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    /**
     * Commit a previously analyzed CSV import session. Saves all valid (error-free)
     * INSERT and UPDATE rows to the database.
     */
    @POST
    @Path("/import/commit")
    @FunctionalAction("importCommit")
    public Response importCommit(ImportCommitRequest req) {
        if (req.sessionId == null || req.sessionId.isBlank()) {
            throw new BadRequestException("sessionId is required");
        }

        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        @SuppressWarnings("unchecked")
        BaseMorphiaRepo<UnversionedBaseModel> repo = resolveRepo((Class<UnversionedBaseModel>) root);

        try {
            // The root's own area must allow the import, and the rows are written under it
            // (see requireDomainCoversGateway).
            requireDomainAllowed(root);
            ResourceContext domainRc = rootDomainContext(root);
            requireDomainCoversGateway(root, domainRc);
            CSVImportHelper.CommitResult result;
            try (SecurityCallScope.Scope ignored = SecurityCallScope.openResourceOnly(domainRc)) {
                result = csvImportHelper.commitImport(req.sessionId, repo);
            }

            ImportCommitResponse response = new ImportCommitResponse();
            response.sessionId = req.sessionId;
            response.imported = result.getImported();
            response.failed = result.getFailed();
            return Response.ok(response).build();
        } catch (WebApplicationException e) {
            throw e; // policy refusals keep their status
        } catch (Exception e) {
            Log.errorf(e, "Failed to commit import session %s for type %s", req.sessionId, req.rootType);
            Map<String, Object> error = new HashMap<>();
            error.put("error", "ImportCommitFailed");
            error.put("message", "Failed to commit import: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    /**
     * Cancel a CSV import session, discarding all analyzed rows and session data.
     */
    @POST
    @Path("/import/cancel")
    @FunctionalAction("importCancel")
    public Response importCancel(ImportCancelRequest req) {
        if (req.sessionId == null || req.sessionId.isBlank()) {
            throw new BadRequestException("sessionId is required");
        }

        try {
            csvImportHelper.cancelImport(req.sessionId);

            Map<String, Object> response = new HashMap<>();
            response.put("sessionId", req.sessionId);
            response.put("status", "cancelled");
            return Response.ok(response).build();
        } catch (Exception e) {
            Log.errorf(e, "Failed to cancel import session %s", req.sessionId);
            Map<String, Object> error = new HashMap<>();
            error.put("error", "ImportCancelFailed");
            error.put("message", "Failed to cancel import: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    /**
     * Export entities matching a query as CSV. Returns CSV inline for small results
     * or writes to a temp file for large results (controlled by
     * {@code quantum.queryGateway.export.inlineThreshold}).
     */
    @POST
    @Path("/export")
    @FunctionalAction("export")
    public Response export(ExportRequest req) {
        Class<? extends UnversionedBaseModel> root = resolveRoot(req.rootType);
        @SuppressWarnings("unchecked")
        BaseMorphiaRepo<UnversionedBaseModel> repo = resolveRepo((Class<UnversionedBaseModel>) root);

        char fieldSep = (req.fieldSeparator != null && !req.fieldSeparator.isEmpty()) ? req.fieldSeparator.charAt(0) : ',';
        char quoteChar = (req.quoteChar != null && !req.quoteChar.isEmpty()) ? req.quoteChar.charAt(0) : '"';
        Charset charset = (req.charset != null && !req.charset.isBlank()) ? Charset.forName(req.charset) : StandardCharsets.UTF_8;
        boolean includeHeader = (req.includeHeader == null || req.includeHeader);
        int limit = (req.limit != null && req.limit > 0) ? req.limit : 0; // 0 = all
        int skip = (req.skip != null) ? req.skip : 0;
        String query = req.query;

        try {
            // SECURITY: the CSV rows are read by the governed repo path (repo.getStreamByQuery ->
            // buildSecuredFilters + field projection), which applies one ResourceContext's rules. Read
            // them under the root's own area, and only when that covers every rule the gateway adds,
            // so the export is never wider than a gateway find.
            ResourceContext domainRc = rootDomainContext(root);
            requireDomainCoversGateway(root, domainRc);
            CSVExportHelper exportHelper = new CSVExportHelper();
            StreamingOutput streamingOutput;
            try (SecurityCallScope.Scope ignored = SecurityCallScope.openResourceOnly(domainRc)) {
                streamingOutput = exportHelper.streamCSVOut(
                        repo, fieldSep, req.columns, "QUOTE_WHERE_ESSENTIAL",
                        quoteChar, charset, false, query, skip, limit,
                        includeHeader, null);
            }

            // Determine row count for threshold decision. It must match the rows' scope, so AND the
            // caller's parsed filter with the row-level security filter array here too; otherwise the
            // count would leak the cross-DataDomain total and could mis-route inline vs file mode.
            String realm = resolveRealm(req.realm);
            Datastore ds = morphiaDataStoreWrapper.getDataStore(realm);
            List<Filter> baseFilters = new ArrayList<>();
            if (query != null && !query.isBlank()) {
                Map<String, String> variableMap = variableMapForQuery(req.realm);
                PlannedQuery planned = MorphiaUtils.convertToPlannedQuery(query, root, null, null, null, variableMap);
                if (planned.getFilter() != null) {
                    baseFilters.add(planned.getFilter());
                }
            }
            Filter[] securedFilters = securedFilterArray(baseFilters, root);
            Query<? extends UnversionedBaseModel> countQuery = ds.find(root).filter(securedFilters);
            long rowCount = countQuery.count();

            ExportResponse response = new ExportResponse();
            response.rootType = root.getName();
            response.rowCount = (int) Math.min(rowCount, limit > 0 ? limit : rowCount);

            if (rowCount <= exportInlineThreshold) {
                // Inline mode: capture CSV to string
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                streamingOutput.write(baos);
                response.csvContent = baos.toString(charset.name());
                response.mode = "inline";
            } else {
                // File mode: write to temp file
                File tempFile = File.createTempFile("export-", ".csv");
                try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                    streamingOutput.write(fos);
                }
                response.csvFilePath = tempFile.getAbsolutePath();
                response.mode = "file";
            }

            return Response.ok(response).build();
        } catch (WebApplicationException e) {
            throw e; // bad requests and policy refusals keep their status
        } catch (Exception e) {
            Log.errorf(e, "Failed to export entities of type %s", req.rootType);
            Map<String, Object> error = new HashMap<>();
            error.put("error", "ExportFailed");
            error.put("message", "Failed to export: " + e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(error).build();
        }
    }

    /** Filter has no value equality; compare policies by their encoded form. */
    private static boolean samePolicy(MongoAggregationCompiler.StagePolicy a, MongoAggregationCompiler.StagePolicy b) {
        return java.util.Objects.equals(String.valueOf(a.rowFilter()), String.valueOf(b.rowFilter()))
                && java.util.Objects.equals(a.rowMatch(), b.rowMatch())
                && java.util.Objects.equals(a.excludedFields(), b.excludedFields());
    }

    /**
     * Typed refusal of {@code expand(@relation)}: 400 for a relation the caller may not expand, 403
     * for a target without a resolvable policy, 422 over the target cap, 501 without the ontology
     * module. No rows are returned.
     */
    private Response relationExpandRefused(RelationExpansionException refused) {
        return Response.status(refused.code().httpStatus()).entity(refused.toErrorBody()).build();
    }

    /** Typed 403 for an expand whose target policy cannot be resolved; no query has run. */
    private Response expandPolicyUnresolved(String path, String reason) {
        return Response.status(Response.Status.FORBIDDEN)
                .entity(Map.of("error", "ExpandPolicyUnresolved",
                        "message", "expand(" + path + ") refused: " + reason))
                .build();
    }

    /**
     * Fail-closed check on the compiled pipeline: every {@code $lookup} must target a collection
     * whose policy was resolved above and must carry that policy's row filter inside its own
     * pipeline. A lookup that does not is refused rather than run with no row policy.
     */
    @SuppressWarnings("unchecked")
    private Response requireLookupPolicies(List<org.bson.conversions.Bson> pipeline,
                                           Map<String, MongoAggregationCompiler.StagePolicy> policiesByCollection,
                                           MongoAggregationCompiler compiler) {
        for (org.bson.conversions.Bson stage : pipeline) {
            if (!(stage instanceof Document doc) || !doc.containsKey("$lookup")) {
                continue;
            }
            Document lookup = doc.get("$lookup", Document.class);
            String from = lookup == null ? null : lookup.getString("from");
            MongoAggregationCompiler.StagePolicy policy = from == null ? null : policiesByCollection.get(from);
            if (policy == null) {
                return expandPolicyUnresolved(String.valueOf(from), "no resolved policy for the lookup collection");
            }
            if (policy.rowFilter() != null) {
                Document required = compiler.compileMatch(policy.rowFilter());
                Object inner = lookup.get("pipeline");
                boolean carried = required == null || required.isEmpty()
                        || (inner instanceof List<?> stages && stages.stream().anyMatch(st ->
                        st instanceof Document d && required.equals(d.get("$match"))));
                if (!carried) {
                    return expandPolicyUnresolved(from, "the lookup does not carry the target's row policy");
                }
            }
        }
        return null;
    }

    private String resolveCollectionName(Class<? extends UnversionedBaseModel> root) {
        return resolveCollectionName(root, null);
    }

    private String resolveCollectionName(Class<? extends UnversionedBaseModel> root, MorphiaDatastore ds) {
        if (ds != null) {
            try {
                EntityModel em = ds.getMapper().getEntityModel(root);
                if (em != null && em.collectionName() != null && !em.collectionName().isBlank() && !em.collectionName().equals(".")) {
                    return em.collectionName();
                }
            } catch (Exception ignored) {}
            try {
                return ds.getCollection(root).getNamespace().getCollectionName();
            } catch (Exception ignored) {}
        }
        dev.morphia.annotations.Entity e = root.getAnnotation(dev.morphia.annotations.Entity.class);
        if (e != null && e.value() != null && !e.value().isBlank() && !e.value().equals(".") && !e.value().equals(Mapper.IGNORED_FIELDNAME)) {
            return e.value();
        }
        return root.getSimpleName();
    }

    // The functional area for this resource (from @FunctionalMapping)
    private static final String FUNCTIONAL_AREA = "integration";

    /**
     * Resolves the realm to use for queries.
     *
     * <p>Priority order:</p>
     * <ol>
     *   <li>Explicit realm from request (if non-null and non-blank)</li>
     *   <li>Area-specific realm override from principal's area2RealmOverrides (if configured)</li>
     *   <li>SecurityContext principal's default realm (from logged-in user, includes X-Realm override)</li>
     *   <li>Configured default realm (quantum.realm.testRealm property)</li>
     * </ol>
     *
     * @param requestRealm the realm from the request (may be null or blank)
     * @return the resolved realm to use
     */
    /**
     * Builds a variable map for query planning so ontology predicates (hasEdge, hasOutgoingEdge, hasIncomingEdge)
     * receive tenant/realm context. Uses SecurityContext when available; otherwise a minimal map from the resolved realm.
     *
     * @param requestRealm optional realm from the request (may be null)
     * @return map of variable names to values (never null)
     */
    /**
     * Builds the row-level security filter array for a generic rootType, mirroring the governed
     * read path in {@code MorphiaRepo}/{@code RepoSecurityFilterBuilder#getFilterArray}.
     *
     * <p>The supplied {@code baseFilters} (the caller's parsed query filter, if any) are ANDed with
     * the RuleContext-derived DataDomain scope and rule filterConstraints for the current
     * PrincipalContext/ResourceContext. This is what scopes results to the caller's
     * org/account/tenant/dataSegment/owner boundary within the realm.</p>
     *
     * <p>They are also ANDed with the rules of the root's own functional area and domain, for the
     * same action (as for an {@code expand} target), the rules its repository applies. The gateway's
     * {@code integration/query} rules alone are not the root's policy: a row filter or DENY that an
     * application writes for the root's domain must hold here too, so a gateway read is never wider
     * than either. A domain that does not allow the action refuses the request (403); a root whose
     * area cannot be determined is refused ({@code RootPolicyUnresolved}).</p>
     *
     * <p>Fail-closed: if SecurityContext is not populated (and rules are not being ignored) this
     * throws, so a generic query can never run unscoped. When {@link SecurityContext#isIgnoringRules()}
     * is active the base filters are returned unchanged, matching the repo layer.</p>
     *
     * @param baseFilters caller-supplied filters to be secured (never null; may be empty)
     * @param root        the resolved root entity class
     * @return the secured filter array to apply to the Morphia query
     */
    private Filter[] securedFilterArray(List<Filter> baseFilters, Class<? extends UnversionedBaseModel> root) {
        Filter[] gatewayRows = gatewayFilterArray(baseFilters, root);
        if (SecurityContext.isIgnoringRules()) {
            return gatewayRows;
        }
        List<Filter> rows = new ArrayList<>(java.util.Arrays.asList(gatewayRows));
        try (SecurityCallScope.Scope ignored = SecurityCallScope.openResourceOnly(rootDomainContext(root))) {
            rows.addAll(java.util.Arrays.asList(gatewayFilterArray(Collections.emptyList(), root)));
        }
        return com.e2eq.framework.security.runtime.RuleFilterComposition.conjoin(rows);
    }

    /**
     * The request's ResourceContext re-targeted at {@code model}'s own functional area and domain. The
     * action is kept, so a domain's rules name the gateway's actions ({@code find}, {@code count},
     * {@code save}, {@code delete}, ...) or {@code *}. Throws {@link IllegalStateException} when the
     * model's area cannot be determined.
     */
    private ResourceContext domainResourceContext(Class<? extends UnversionedBaseModel> model) {
        ResourceContext current = SecurityContext.getResourceContext()
                .orElseThrow(() -> new IllegalStateException("no ResourceContext for " + model.getName()));
        String[] areaDomain = functionalAreaAndDomain(model);
        if (areaDomain[0] == null || areaDomain[0].isBlank() || areaDomain[1] == null || areaDomain[1].isBlank()) {
            throw new IllegalStateException(model.getName() + " declares no functional area and domain");
        }
        return new ResourceContext.Builder()
                .withRealm(current.getRealm())
                .withApplicationId(current.getApplicationId())
                .withArea(areaDomain[0])
                .withFunctionalDomain(areaDomain[1])
                .withAction(current.getAction())
                // Keep the concrete resource id: a rule may reference ${resourceId}, and the
                // builder's "*" default would widen it (mirrors MorphiaRepo.resolveLookupPolicies).
                .withResourceId(current.getResourceId())
                .build();
    }

    /**
     * {@link #domainResourceContext} for the query's root, as a typed 403 when the root's area cannot
     * be determined: its own rules cannot be applied, so it is not served by the gateway.
     */
    private ResourceContext rootDomainContext(Class<? extends UnversionedBaseModel> root) {
        try {
            return domainResourceContext(root);
        } catch (IllegalStateException unresolved) {
            Log.warnf(unresolved, "QueryGateway refusing %s: its functional area cannot be determined", root.getName());
            throw new WebApplicationException(Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", "RootPolicyUnresolved",
                            "message", root.getSimpleName() + " declares no functional area and domain, so its own "
                                    + "rules cannot be applied; declare @FunctionalMapping or bmFunctionalArea/Domain."))
                    .build());
        }
    }

    /**
     * Refuses (403) unless the root's own functional area allows the request's action for the caller.
     * Used where no row filter is composed (plan, create, import), so a domain that denies the action
     * is not reachable through the gateway.
     */
    private void requireDomainAllowed(Class<? extends UnversionedBaseModel> root) {
        if (SecurityContext.isIgnoringRules()) {
            return;
        }
        PrincipalContext pc = SecurityContext.getPrincipalContext()
                .orElseThrow(() -> ungovernedMutation("PrincipalContext"));
        ResourceContext domainRc = rootDomainContext(root);
        requireDomainAllowed(pc, domainRc, root);
    }

    private void enforceDomainWriteFilters(PrincipalContext principal,
            Class<? extends UnversionedBaseModel> root, UnversionedBaseModel entity) {
        ResourceContext domain = rootDomainContext(root);
        SecurityCheckResponse decision = requireDomainAllowed(principal, domain, root);
        ruleContext.enforceWriteFilters(principal, domain, decision, entity);
    }

    private SecurityCheckResponse requireDomainAllowed(PrincipalContext pc, ResourceContext domainRc,
            Class<? extends UnversionedBaseModel> root) {
        SecurityCheckResponse decision = ruleContext.checkRules(pc, domainRc);
        if (decision.getFinalEffect() != RuleEffect.ALLOW) {
            throw new WebApplicationException(Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", "RootPolicyDenied",
                            "message", "Access denied: " + domainRc.getArea() + "/" + domainRc.getFunctionalDomain()
                                    + "/" + domainRc.getAction() + " for " + root.getSimpleName()))
                    .build());
        }
        return decision;
    }

    /**
     * Export and import delegate to the root's repository, which applies the rules of one
     * ResourceContext. They run under the root's own area; this refuses (403) unless every row filter
     * and field exclusion the gateway's rules add for the root is also added there, so delegating
     * never makes them wider than the gateway's direct reads.
     */
    private void requireDomainCoversGateway(Class<? extends UnversionedBaseModel> root, ResourceContext domainRc) {
        if (SecurityContext.isIgnoringRules()) {
            return;
        }
        PrincipalContext pc = SecurityContext.getPrincipalContext()
                .orElseThrow(() -> ungovernedMutation("PrincipalContext"));
        ResourceContext gatewayRc = SecurityContext.getResourceContext()
                .orElseThrow(() -> ungovernedMutation("ResourceContext"));
        java.util.Set<String> gatewayRows = encoded(ruleContext.getFilters(new ArrayList<>(), pc, gatewayRc, root));
        java.util.Set<String> domainRows = encoded(ruleContext.getFilters(new ArrayList<>(), pc, domainRc, root));
        java.util.Set<String> gatewayExcluded = nullToEmpty(ruleContext.getExcludedFieldPaths(pc, gatewayRc));
        java.util.Set<String> domainExcluded = nullToEmpty(ruleContext.getExcludedFieldPaths(pc, domainRc));
        if (!domainRows.containsAll(gatewayRows) || !domainExcluded.containsAll(gatewayExcluded)) {
            Log.warnf("QueryGateway refusing repository-delegated %s on %s: the gateway's rules add row filters %s "
                            + "or exclusions %s that its own area %s/%s does not",
                    gatewayRc.getAction(), root.getName(), gatewayRows, gatewayExcluded,
                    domainRc.getArea(), domainRc.getFunctionalDomain());
            throw new WebApplicationException(Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", "GatewayScopeNotCovered",
                            "message", gatewayRc.getAction() + " of " + root.getSimpleName() + " runs under its own area's "
                                    + "rules, which do not include all of the query gateway's; it is refused rather than run wider."))
                    .build());
        }
    }

    private static java.util.Set<String> encoded(List<Filter> filters) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Filter f : filters) {
            out.add(String.valueOf(f));
        }
        return out;
    }

    private static java.util.Set<String> nullToEmpty(java.util.Set<String> s) {
        return s == null ? java.util.Set.of() : s;
    }

    /**
     * The gateway's own row filter array for {@code modelClass}: the rules matched for the current
     * ResourceContext only. Callers securing a query root use {@link #securedFilterArray}, which also
     * applies the root's own functional area.
     */
    private Filter[] gatewayFilterArray(List<Filter> baseFilters, Class<? extends UnversionedBaseModel> modelClass) {
        if (SecurityContext.isIgnoringRules()) {
            return com.e2eq.framework.security.runtime.RuleFilterComposition.conjoin(baseFilters);
        }
        java.util.Optional<PrincipalContext> pc = SecurityContext.getPrincipalContext();
        java.util.Optional<ResourceContext> rc = SecurityContext.getResourceContext();
        if (pc.isEmpty() || rc.isEmpty()) {
            // Fail-closed: never execute a generic query without a resolved security context.
            boolean missingP = pc.isEmpty();
            boolean missingR = rc.isEmpty();
            String missing = (missingP && missingR) ? "PrincipalContext and ResourceContext"
                    : missingP ? "PrincipalContext" : "ResourceContext";
            // Log the detail server-side; return a SANITIZED error to the client. A bare
            // RuntimeException would be rendered by the exception mapper as a full stack trace in
            // the response body (info-disclosure). No row/field data is exposed — no query ran.
            Log.warnf("QueryGateway refusing ungoverned query: SecurityContext missing %s", missing);
            throw new WebApplicationException(
                    Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                            .entity(Map.of("error", "SecurityContextMissing",
                                    "message", "Query cannot be governed: security context is not established for this request."))
                            .build());
        }
        List<Filter> secured = ruleContext.getFilters(baseFilters, pc.get(), rc.get(), modelClass);
        // One explicit $and: Morphia merges top-level filters on the same field (last wins), so a
        // caller query on a rule's field (e.g. dataDomain.tenantId) would otherwise replace the rule.
        return com.e2eq.framework.security.runtime.RuleFilterComposition.conjoin(secured);
    }

    /**
     * Field-level policy companion to {@link #securedFilterArray}: the deny-wins set of excluded
     * field paths for the current security context, mirroring
     * {@code RepoSecurityFilterBuilder#buildExcludedFieldPaths}. Empty only in an explicit
     * ignore-rules scope; missing request security context fails closed.
     */
    private java.util.Set<String> excludedFieldPaths() {
        return excludedFieldPaths(null);
    }

    private java.util.Set<String> excludedFieldPaths(Class<? extends UnversionedBaseModel> targetModel) {
        return excludedFieldPaths(targetModel, "find");
    }

    private java.util.Set<String> excludedFieldPaths(
            Class<? extends UnversionedBaseModel> targetModel, String targetAction) {
        if (SecurityContext.isIgnoringRules()) {
            return java.util.Set.of();
        }
        Optional<PrincipalContext> pc = SecurityContext.getPrincipalContext();
        Optional<ResourceContext> rc = SecurityContext.getResourceContext();
        if (pc.isEmpty() || rc.isEmpty()) {
            String missing = pc.isEmpty() && rc.isEmpty()
                    ? "PrincipalContext and ResourceContext"
                    : pc.isEmpty() ? "PrincipalContext" : "ResourceContext";
            Log.warnf("QueryGateway refusing field-policy resolution: missing %s", missing);
            throw new WebApplicationException(
                    Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                            .entity(Map.of(
                                    "error", "SecurityContextMissing",
                                    "message", "Field policy cannot be resolved: security context is not established for this request."))
                            .build());
        }
        java.util.Set<String> excluded = new java.util.HashSet<>();
        java.util.Set<String> baseExcluded = ruleContext.getExcludedFieldPaths(pc.get(), rc.get());
        if (baseExcluded != null) {
            excluded.addAll(baseExcluded);
        }
        if (targetModel != null) {
            // Fail closed: if the model's functional area cannot be determined its exclusions
            // cannot be known, so the read is refused rather than run without them.
            String[] areaDomain = functionalAreaAndDomain(targetModel);
            // Keep the request's scope (application and resource id) so the target's exclusions
            // are evaluated for the same request the row policy is.
            ResourceContext targetRc = new ResourceContext.Builder()
                    .withRealm(rc.get().getRealm())
                    .withApplicationId(rc.get().getApplicationId())
                    .withArea(areaDomain[0])
                    .withFunctionalDomain(areaDomain[1])
                    .withAction(targetAction)
                    .withResourceId(rc.get().getResourceId())
                    .build();
            java.util.Set<String> targetExcluded = ruleContext.getExcludedFieldPaths(pc.get(), targetRc);
            if (targetExcluded != null) {
                excluded.addAll(targetExcluded);
            }
        }
        return excluded;
    }

    /**
     * The functional area and domain whose field policy governs {@code model}: its
     * {@code bmFunctionalArea()/bmFunctionalDomain()} (the constructor may be non-public), or its
     * {@code @FunctionalMapping} when it cannot be instantiated. Throws when neither can be read,
     * so callers fail closed.
     */
    private static String[] functionalAreaAndDomain(Class<? extends UnversionedBaseModel> model) {
        try {
            java.lang.reflect.Constructor<? extends UnversionedBaseModel> ctor = model.getDeclaredConstructor();
            ctor.setAccessible(true);
            UnversionedBaseModel inst = ctor.newInstance();
            return new String[]{inst.bmFunctionalArea(), inst.bmFunctionalDomain()};
        } catch (ReflectiveOperationException | RuntimeException e) {
            com.e2eq.framework.annotations.FunctionalMapping mapping =
                    model.getAnnotation(com.e2eq.framework.annotations.FunctionalMapping.class);
            if (mapping != null) {
                return new String[]{mapping.area(), mapping.domain()};
            }
            throw new IllegalStateException("Cannot determine the functional area of " + model.getName()
                    + " to resolve its field policy; declare @FunctionalMapping", e);
        }
    }

    /**
     * Applies the field-level exclusion projection (deny-wins) to a FindOptions, mirroring
     * {@code MorphiaRepo#convertToProjection}. Excluded paths are stripped at the datastore so the
     * data never leaves Mongo.
     */
    private FindOptions applyExcludedFieldProjection(FindOptions options, Class<? extends UnversionedBaseModel> root) {
        java.util.Set<String> excluded = excludedFieldPaths(root);
        if (!excluded.isEmpty()) {
            options.projection().exclude(excluded.toArray(new String[0]));
        }
        return options;
    }

    private Map<String, String> variableMapForQuery(String requestRealm) {
        return variableMapForQuery(requestRealm, null);
    }

    private Map<String, String> variableMapForQuery(String requestRealm, Class<? extends UnversionedBaseModel> modelClass) {
        java.util.Optional<PrincipalContext> pc = SecurityContext.getPrincipalContext();
        java.util.Optional<ResourceContext> rc = SecurityContext.getResourceContext();
        if (pc.isPresent() && rc.isPresent()) {
            DataDomainResolver resolver = (dataDomainResolvers != null && !dataDomainResolvers.isUnsatisfied()) ? dataDomainResolvers.get() : null;
            return MorphiaUtils.createStandardVariableMapFrom(pc.get(), rc.get(), modelClass, resolver);
        }
        // Fallback: minimal map so ontology predicates get tenant/realm
        String realm = resolveRealm(requestRealm);
        Map<String, String> minimal = new HashMap<>();
        minimal.put("pTenantId", realm);
        minimal.put("tenantId", realm);
        minimal.put("systemTenantId", realm);
        return minimal;
    }

    private String resolveRealm(String requestRealm) {
        Optional<PrincipalContext> principal = SecurityContext.getPrincipalContext();
        if (principal.isPresent() && !SecurityContext.isIgnoringRules()) {
            PrincipalContext pc = principal.get();
            String effectiveRealm = pc.getDefaultRealm();
            if (pc.getArea2RealmOverrides() != null) {
                String areaOverride = pc.getArea2RealmOverrides().get(FUNCTIONAL_AREA);
                if (areaOverride != null && !areaOverride.isBlank()) {
                    effectiveRealm = areaOverride;
                    Log.debugf("Using area2RealmOverride for area '%s': %s", FUNCTIONAL_AREA, areaOverride);
                }
            }
            if (effectiveRealm == null || effectiveRealm.isBlank()) {
                throw ungovernedMutation("effective realm");
            }
            if (requestRealm != null && !requestRealm.isBlank() && !requestRealm.equals(effectiveRealm)) {
                throw new ForbiddenException("Requested realm does not match the authenticated operating realm");
            }
            return effectiveRealm;
        }

        // Bootstrap, migration, and explicitly rule-ignoring callers retain the existing explicit
        // realm behavior. Authenticated governed requests are bound to the SecurityContext above.
        if (requestRealm != null && !requestRealm.isBlank()) {
            return requestRealm;
        }
        return defaultRealm;
    }

    /**
     * Resolves a rootType string to its corresponding entity class.
     *
     * <p>Supports two formats:</p>
     * <ul>
     *   <li>Fully qualified class name (e.g., "com.example.models.Location")</li>
     *   <li>Simple class name (e.g., "Location") - resolved from mapped entities if unique</li>
     * </ul>
     *
     * <p>When using simple names, the method searches all mapped Morphia entities for a match.
     * If multiple entities have the same simple name, a BadRequestException is thrown with
     * the list of matching fully qualified names.</p>
     *
     * @param rootType the class name (simple or fully qualified)
     * @return the resolved entity class
     * @throws BadRequestException if rootType is null/blank, not found, ambiguous, or not a valid entity
     */
    /**
     * Loads an application entity class by name. The application's classes may live in a different classloader from
     * the framework's (Quarkus dev and test modes), so the thread's context classloader is tried first.
     */
    private static Class<?> loadRootClass(String name) throws ClassNotFoundException {
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (tccl != null) {
            try {
                return Class.forName(name, false, tccl);
            } catch (ClassNotFoundException ignored) {
                // fall through to the framework's own classloader
            }
        }
        return Class.forName(name);
    }

    @SuppressWarnings("unchecked")
    private Class<? extends UnversionedBaseModel> resolveRoot(String rootType) {
        if (rootType == null || rootType.isBlank()) {
            throw new BadRequestException("rootType is required");
        }

        // First, try as a fully qualified class name
        if (rootType.contains(".")) {
            try {
                Class<?> c = loadRootClass(rootType);
                if (!UnversionedBaseModel.class.isAssignableFrom(c)) {
                    throw new BadRequestException("rootType must extend UnversionedBaseModel: " + rootType);
                }
                return (Class<? extends UnversionedBaseModel>) c;
            } catch (ClassNotFoundException e) {
                Log.errorf(e, "Unknown rootType %s", rootType);
                throw new BadRequestException("Unknown rootType: " + rootType);
            }
        }

        // Treat as simple name - search mapped entities
        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(defaultRealm);
        Mapper mapper = ds.getMapper();

        List<Class<?>> matches = new ArrayList<>();
        for (EntityModel em : mapper.getMappedEntities()) {
            Class<?> type = em.getType();
            if (UnversionedBaseModel.class.isAssignableFrom(type)
                    && type.getSimpleName().equals(rootType)) {
                matches.add(type);
            }
        }

        if (matches.isEmpty()) {
            throw new BadRequestException("Unknown rootType: '" + rootType + "'. " +
                "Use GET /api/query/rootTypes to see available types.");
        }

        if (matches.size() > 1) {
            List<String> fqns = matches.stream()
                .map(Class::getName)
                .sorted()
                .toList();
            throw new BadRequestException("Ambiguous rootType: '" + rootType + "' matches multiple classes: " +
                fqns + ". Please use the fully qualified class name.");
        }

        return (Class<? extends UnversionedBaseModel>) matches.get(0);
    }

    // DTOs
    @RegisterForReflection
    public static class PlanRequest { public String rootType; public String query; }
    @RegisterForReflection
    public static class PlanResponse {
        public String mode;
        public List<String> expandPaths;
        /** Relations named by {@code expand(@relation)}, hydrated under {@code _rel} after the query. */
        public List<String> relationExpands;
    }

    @RegisterForReflection
    public static class FindRequest {
        public String rootType;
        public String query;
        public Page page;
        public String realm; // optional; if absent default realm is used
        public java.util.List<SortSpec> sort; // optional; if present, applied; query string sort takes precedence when parsed in future
    }
    @RegisterForReflection
    public static class Page { public Integer limit; public Integer skip; }
    @RegisterForReflection
    public static class SortSpec { public String field; public String dir; } // dir: ASC|DESC

    // Count DTOs
    @RegisterForReflection
    public static class CountRequest {
        /** The entity type (simple or fully qualified class name) */
        public String rootType;
        /** Optional BIAPI query string to filter which entities to count. If omitted, counts all. */
        public String query;
        /** Optional realm; if absent default realm is used */
        public String realm;
    }

    @RegisterForReflection
    public static class CountResponse {
        /** The number of matching entities */
        public long count;
        /** The fully qualified class name */
        public String rootType;
        /** The query that was used (null if counting all) */
        public String query;
    }

    // Aggregate DTOs
    @RegisterForReflection
    public static class AggregateRequest {
        /** The entity type (simple or fully qualified class name) */
        public String rootType;
        /** Optional BIAPI query string pre-filtering entities before GROUP BY */
        public String query;
        /** Optional realm; if absent default realm is used */
        public String realm;
        /** 0..10 entity field paths to group by (empty = grand total) */
        public List<String> groupBy;
        /** Optional mapping from dotted groupBy field path -> flat output alias */
        public Map<String, String> groupByAliases;
        /** 1..20 typed aggregate measures */
        public List<AggregateMeasure> measures;
        /** Optional post-group predicates over groupBy/measure aliases */
        public List<AggregateHaving> having;
        /** Optional post-group ordering over aliases */
        public List<SortSpec> sort;
        /** Optional page envelope (limit/skip) */
        public Page page;
        /** Shorthand limit when page is omitted */
        public Integer limit;
        /** Shorthand offset when page is omitted */
        public Integer offset;
    }

    @RegisterForReflection
    public static class AggregateMeasure {
        public String alias;
        /** COUNT | COUNT_DISTINCT | SUM | AVG | MIN | MAX */
        public String op;
        /** Target field path (optional only for COUNT) */
        public String field;
    }

    @RegisterForReflection
    public static class AggregateHaving {
        public String alias;
        /** EQ | NE | GT | GTE | LT | LTE */
        public String op;
        public Object value;
    }

    @RegisterForReflection
    public static class AggregateResponse {
        public String rootType;
        public String query;
        public List<String> groupBy;
        public List<Map<String, Object>> rows;
        public int limit;
        public int offset;
        public boolean hasMore;
    }

    @RegisterForReflection
    public static class RootTypesResponse {
        public List<RootTypeInfo> rootTypes;
        public int count;
    }
    @RegisterForReflection
    public static class RootTypeInfo {
        /** Fully qualified class name - use this value for rootType parameter */
        public String className;
        /** Simple class name for display */
        public String simpleName;
        /** MongoDB collection name */
        public String collectionName;
    }

    // Save DTOs
    @RegisterForReflection
    public static class SaveRequest {
        /** The entity type (simple or fully qualified class name) */
        public String rootType;
        /** Optional realm; if absent default realm is used */
        public String realm;
        /** The entity data as a Map (will be converted to the target type) */
        public Map<String, Object> entity;
    }

    @RegisterForReflection
    public static class SaveResponse {
        /** The ID of the saved entity */
        public String id;
        /** The fully qualified class name */
        public String rootType;
        /** The saved entity data */
        @SuppressWarnings("rawtypes")
        public Map entity;
    }

    // Delete DTOs
    @RegisterForReflection
    public static class DeleteRequest {
        /** The entity type (simple or fully qualified class name) */
        public String rootType;
        /** Optional realm; if absent default realm is used */
        public String realm;
        /** The ObjectId of the entity to delete (hex string) */
        public String id;
    }

    @RegisterForReflection
    public static class DeleteResponse {
        /** Whether the delete was successful */
        public boolean success;
        /** The ID that was deleted */
        public String id;
        /** The fully qualified class name */
        public String rootType;
        /** Number of documents deleted (0 or 1) */
        public long deletedCount;
    }

    @RegisterForReflection
    public static class DeleteManyRequest {
        /** The entity type (simple or fully qualified class name) */
        public String rootType;
        /** Optional realm; if absent default realm is used */
        public String realm;
        /** Query to match entities to delete (same syntax as /find) */
        public String query;
    }

    @RegisterForReflection
    public static class DeleteManyResponse {
        /** Whether the operation completed successfully */
        public boolean success;
        /** The query that was used */
        public String query;
        /** The fully qualified class name */
        public String rootType;
        /** Number of documents deleted */
        public long deletedCount;
    }

    // ========================================================================
    // IMPORT DTOs
    // ========================================================================

    @RegisterForReflection
    public static class ImportAnalyzeRequest {
        /** Entity type (simple or fully qualified class name) */
        public String rootType;
        /** Optional realm; if absent default realm is used */
        public String realm;
        /** CSV content as a string (mutually exclusive with csvFilePath) */
        public String csvContent;
        /** Server-side file path to a CSV file (mutually exclusive with csvContent) */
        public String csvFilePath;
        /** Ordered list of entity field names matching CSV columns */
        public List<String> columns;
        /** Field separator character (default ',') */
        public String fieldSeparator;
        /** Quote character (default '"') */
        public String quoteChar;
        /** Character set (default UTF-8) */
        public String charset;
    }

    @RegisterForReflection
    public static class ImportAnalyzeResponse {
        public String sessionId;
        public String rootType;
        public int totalRows;
        public int validRows;
        public int errorRows;
        public int insertCount;
        public int updateCount;
        public List<ImportRowPreview> previewRows;
    }

    @RegisterForReflection
    public static class ImportRowPreview {
        public int rowNumber;
        public String refName;
        public String intent;
        public boolean hasErrors;
        public List<ImportFieldError> errors;
    }

    @RegisterForReflection
    public static class ImportFieldError {
        public String field;
        public String message;
        public String code;
    }

    @RegisterForReflection
    public static class ImportRowsRequest {
        public String sessionId;
        public String rootType;
        public String realm;
        public Integer skip;
        public Integer limit;
        public Boolean onlyErrors;
        public String intent;
    }

    @RegisterForReflection
    public static class ImportRowsResponse {
        public String sessionId;
        public List<Map<String, Object>> rows;
    }

    @RegisterForReflection
    public static class ImportCommitRequest {
        public String sessionId;
        public String rootType;
        public String realm;
    }

    @RegisterForReflection
    public static class ImportCommitResponse {
        public String sessionId;
        public int imported;
        public int failed;
    }

    @RegisterForReflection
    public static class ImportCancelRequest {
        public String sessionId;
        public String rootType;
        public String realm;
    }

    // ========================================================================
    // EXPORT DTOs
    // ========================================================================

    @RegisterForReflection
    public static class ExportRequest {
        /** Entity type (simple or fully qualified class name) */
        public String rootType;
        /** Optional realm; if absent default realm is used */
        public String realm;
        /** Optional BIAPI filter query */
        public String query;
        /** Ordered list of columns/projections to include in export */
        public List<String> columns;
        /** Max rows to export (default: all) */
        public Integer limit;
        /** Rows to skip (default 0) */
        public Integer skip;
        /** Field separator character (default ',') */
        public String fieldSeparator;
        /** Quote character (default '"') */
        public String quoteChar;
        /** Character set (default UTF-8) */
        public String charset;
        /** Whether to include a header row (default true) */
        public Boolean includeHeader;
    }

    @RegisterForReflection
    public static class ExportResponse {
        /** Inline CSV content (when mode is "inline") */
        public String csvContent;
        /** File path where CSV was written (when mode is "file") */
        public String csvFilePath;
        /** Total rows exported */
        public int rowCount;
        /** The fully qualified class name */
        public String rootType;
        /** "inline" or "file" */
        public String mode;
    }
}
