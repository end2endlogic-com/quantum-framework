package com.e2eq.framework.api.query;

import com.e2eq.framework.rest.exceptions.DataDomainGovernanceException;

import com.e2eq.framework.model.persistent.base.CodeList;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.base.ProjectionField;
import com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper;
import com.e2eq.framework.model.persistent.morphia.CodeListRepo;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityURI;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.security.runtime.SecuritySession;
import com.e2eq.framework.util.TestUtils;
import dev.morphia.MorphiaDatastore;
import dev.morphia.query.filters.Filters;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.Response;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Security regression tests for {@link QueryGatewayResource}.
 *
 * <p>These prove the gateway no longer bypasses row-level and field-level governance: the generic
 * find/count/delete/deleteMany paths now AND the caller's query with the RuleContext-derived
 * DataDomain scope (and strip excluded fields), so a principal can only see and mutate rows inside
 * its own DataDomain.</p>
 *
 * <p>Two tenants are exercised: tenant A is the standard test tenant (principal has the {@code admin}
 * role, whose default rule filters {@code dataDomain.tenantId:${pTenantId}}); tenant B is a synthetic
 * tenant whose rows must never be visible/mutable to the tenant-A principal.</p>
 *
 * <p>Requires Mongo on :27017 (QuarkusTest harness).</p>
 */
@QuarkusTest
public class QueryGatewayGovernanceIT {

    @Inject
    QueryGatewayResource resource;

    @Inject
    MorphiaDataStoreWrapper morphiaDataStoreWrapper;

    @Inject
    TestUtils testUtils;

    @Inject
    RuleContext ruleContext;

    @Inject
    CodeListRepo codeListRepo;

    private String realm;
    private String marker;

    private DataDomain ddA;
    private DataDomain ddB;
    private PrincipalContext pcA;
    private ResourceContext rc;

    @BeforeEach
    public void setUp() {
        ruleContext.ensureDefaultRules();
        realm = testUtils.getTestRealm();
        marker = "gov-" + System.currentTimeMillis();
        morphiaDataStoreWrapper.getDataStore(realm);

        DataDomain base = testUtils.getTestPrincipalContext(testUtils.getTestUserId(), new String[]{"admin"}).getDataDomain();
        ddA = new DataDomain(base.getOrgRefName(), base.getAccountNum(), base.getTenantId(), base.getDataSegment(), base.getOwnerId());
        ddB = new DataDomain(base.getOrgRefName(), base.getAccountNum(), base.getTenantId() + "-OTHER", base.getDataSegment(), "ownerB");

        pcA = testUtils.getTestPrincipalContext(testUtils.getTestUserId(), new String[]{"admin", "user"});
        rc = testUtils.getResourceContext("integration", "query", "find");

        seedRow(ddA, marker, "a1");
        seedRow(ddA, marker, "a2");
        seedRow(ddB, marker, "b1");
    }

    private CodeList seedRow(DataDomain dd, String category, String key) {
        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        CodeList cl = new CodeList();
        cl.setCategory(category);
        cl.setKey(key);
        cl.setRefName(category + ":" + key);
        cl.setDescription("secret-" + key);
        cl.setValueType("STRING");
        cl.setDataDomain(dd);
        try (SecurityCallScope.Scope ignored = SecurityCallScope.openIgnoringRules()) {
            return ds.save(cl);
        }
    }

    private void installDescriptionExclusionRule() {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity("admin").withArea("*").withFunctionalDomain("*").withAction("*").build();
        SecurityURIBody body = new SecurityURIBody.Builder()
                .withOrgRefName("*").withAccountNumber("*").withRealm("*")
                .withTenantId("*").withOwnerId("*").withDataSegment("*").build();
        Rule excludeRule = new Rule.Builder()
                .withName("gateway-test-exclude-description-" + marker)
                .withSecurityURI(new SecurityURI(header, body))
                .withEffect(RuleEffect.ALLOW)
                .withAndFilterString("dataDomain.tenantId:${pTenantId}")
                .withExcludedFields(List.of("description"))
                .withPriority(-50)
                .withFinalRule(false)
                .build();
        ruleContext.addRule(header, excludeRule);
        ruleContext.clearCacheForRealm(realm);
        RuleContext.clearRequestCache();
    }

    @SuppressWarnings("unchecked")
    private List<CodeList> rowsOf(Response r) {
        Object entity = r.getEntity();
        assertNotNull(entity, "find response entity should not be null");
        try {
            var m = entity.getClass().getMethod("getRows");
            return (List<CodeList>) m.invoke(entity);
        } catch (Exception e) {
            throw new RuntimeException("Unable to read rows from response envelope", e);
        }
    }

    // ------------------------------------------------------------------
    // (a) find/count return ONLY rows in the caller's DataDomain
    // ------------------------------------------------------------------

    @Test
    public void find_returns_only_callers_dataDomain_rows() {
        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            QueryGatewayResource.FindRequest req = new QueryGatewayResource.FindRequest();
            req.rootType = CodeList.class.getName();
            req.query = "category:" + marker;
            req.realm = realm;

            Response resp = resource.find(req);
            assertEquals(200, resp.getStatus());
            List<CodeList> rows = rowsOf(resp);

            assertEquals(2, rows.size(), "find must return only the 2 tenant-A rows, not the tenant-B row");
            for (CodeList row : rows) {
                assertNotNull(row.getDataDomain());
                assertEquals(ddA.getTenantId(), row.getDataDomain().getTenantId(),
                        "no cross-tenant row may appear in results");
            }
        }
    }

    @Test
    public void count_counts_only_callers_dataDomain_rows() {
        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            QueryGatewayResource.CountRequest req = new QueryGatewayResource.CountRequest();
            req.rootType = CodeList.class.getName();
            req.query = "category:" + marker;
            req.realm = realm;

            Response resp = resource.count(req);
            assertEquals(200, resp.getStatus());
            QueryGatewayResource.CountResponse body = (QueryGatewayResource.CountResponse) resp.getEntity();
            assertEquals(2L, body.count, "count must reflect only the 2 tenant-A rows");
        }
    }

    // ------------------------------------------------------------------
    // (b) excluded fields are stripped from results
    // ------------------------------------------------------------------

    @Test
    public void find_strips_excluded_fields() {
        installDescriptionExclusionRule();

        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            // Precondition: the rule's excludedFields must resolve for this principal/resource,
            // otherwise the test is asserting on rule-injection plumbing rather than the gateway.
            java.util.Set<String> excluded = ruleContext.getExcludedFieldPaths(pcA, rc);
            assertTrue(excluded.contains("description"),
                    "expected RuleContext to resolve excluded field 'description'; got " + excluded);

            QueryGatewayResource.FindRequest req = new QueryGatewayResource.FindRequest();
            req.rootType = CodeList.class.getName();
            req.query = "category:" + marker;
            req.realm = realm;

            Response resp = resource.find(req);
            assertEquals(200, resp.getStatus());
            List<CodeList> rows = rowsOf(resp);
            assertFalse(rows.isEmpty(), "should still return the in-domain rows");
            for (CodeList row : rows) {
                assertNull(row.getDescription(),
                        "excluded field 'description' must be stripped from gateway results");
            }
        } finally {
            ruleContext.clear();
            ruleContext.ensureDefaultRules();
        }
    }

    @Test
    public void repository_point_reads_apply_excluded_field_projection() {
        CodeList stored = seedRow(ddA, marker + "-point", "point");
        installDescriptionExclusionRule();

        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            CodeList byId = codeListRepo.findById(stored.getId(), realm).orElseThrow();
            assertNull(byId.getDescription(), "findById must apply field policy projection");

            CodeList byRefName = codeListRepo.findByRefName(stored.getRefName(), realm).orElseThrow();
            assertNull(byRefName.getDescription(), "findByRefName must apply field policy projection");

            List<CodeList> byIds = codeListRepo.getListFromIds(realm, List.of(stored.getId()));
            assertEquals(1, byIds.size());
            assertNull(byIds.get(0).getDescription(), "getListFromIds must apply field policy projection");

            List<CodeList> byRefNames = codeListRepo.getListFromRefNames(realm, List.of(stored.getRefName()));
            assertEquals(1, byRefNames.size());
            assertNull(byRefNames.get(0).getDescription(),
                    "getListFromRefNames must apply field policy projection");

            List<CodeList> protectedOnlyProjection = codeListRepo.getListByQuery(
                    realm, 0, 10, "category:" + stored.getCategory(), null,
                    List.of(new ProjectionField("description", ProjectionField.ProjectionType.INCLUDE)));
            assertEquals(1, protectedOnlyProjection.size());
            assertNotNull(protectedOnlyProjection.get(0).getId());
            assertNull(protectedOnlyProjection.get(0).getDescription(),
                    "removing the caller's only included field must not widen to a full document");
            assertNotEquals(stored.getRefName(), protectedOnlyProjection.get(0).getRefName(),
                    "an emptied include projection must not disclose the stored refName");
        } finally {
            ruleContext.clear();
            ruleContext.ensureDefaultRules();
        }
    }

    // ------------------------------------------------------------------
    // (b) save uses the registered repository and cannot choose another DataDomain
    // ------------------------------------------------------------------

    @Test
    public void save_create_rejects_request_body_domain_of_another_tenant() {
        String refName = marker + "-save:forged";
        QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
        req.rootType = CodeList.class.getName();
        req.realm = realm;
        req.entity = new HashMap<>();
        req.entity.put("category", marker + "-save");
        req.entity.put("key", "forged");
        req.entity.put("refName", refName);
        req.entity.put("valueType", "STRING");
        req.entity.put("dataDomain", ddB);

        ResourceContext saveContext = testUtils.getResourceContext("integration", "query", "save");
        try (SecuritySession ignored = new SecuritySession(pcA, saveContext)) {
            DataDomainGovernanceException denied =
                    assertThrows(DataDomainGovernanceException.class, () -> resource.save(req));
            assertEquals(DataDomainGovernanceException.Code.DATA_DOMAIN_NOT_PERMITTED, denied.getCode());
        }

        CodeList persisted = morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("refName", refName)).first();
        assertNull(persisted, "a create naming another tenant's DataDomain must not be persisted");
    }

    @Test
    public void save_create_without_domain_stamps_callers_dataDomain() {
        QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
        req.rootType = CodeList.class.getName();
        req.realm = realm;
        req.entity = new HashMap<>();
        req.entity.put("category", marker + "-save");
        req.entity.put("key", "created");
        req.entity.put("refName", marker + "-save:created");
        req.entity.put("valueType", "STRING");

        String id;
        ResourceContext saveContext = testUtils.getResourceContext("integration", "query", "save");
        try (SecuritySession ignored = new SecuritySession(pcA, saveContext)) {
            Response response = resource.save(req);
            assertEquals(200, response.getStatus());
            QueryGatewayResource.SaveResponse body = (QueryGatewayResource.SaveResponse) response.getEntity();
            id = body.id;
        }

        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        CodeList stored = ds.find(CodeList.class)
                .filter(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
        assertNotNull(stored);
        assertEquals(ddA.getTenantId(), stored.getDataDomain().getTenantId(),
                "generic save must stamp the authenticated caller's DataDomain");
        ds.find(CodeList.class).filter(Filters.eq("_id", stored.getId())).delete();
    }

    @Test
    public void save_update_rejects_moving_an_in_scope_row_to_another_domain() {
        CodeList aRow = seedRow(ddA, marker + "-save-move", "aMove");

        QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
        req.rootType = CodeList.class.getName();
        req.realm = realm;
        req.entity = new HashMap<>();
        req.entity.put("id", aRow.getId());
        req.entity.put("category", aRow.getCategory());
        req.entity.put("key", aRow.getKey());
        req.entity.put("refName", aRow.getRefName());
        req.entity.put("version", aRow.getVersion());
        req.entity.put("description", "moved");
        req.entity.put("valueType", "STRING");
        req.entity.put("dataDomain", ddB);

        ResourceContext saveContext = testUtils.getResourceContext("integration", "query", "save");
        try (SecuritySession ignored = new SecuritySession(pcA, saveContext)) {
            DataDomainGovernanceException denied =
                    assertThrows(DataDomainGovernanceException.class, () -> resource.save(req));
            assertEquals(DataDomainGovernanceException.Code.DATA_DOMAIN_NOT_PERMITTED, denied.getCode());
        }

        CodeList persisted = morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("_id", aRow.getId())).first();
        assertNotNull(persisted);
        assertEquals(ddA, persisted.getDataDomain(), "the row must stay in its stored domain");
        assertEquals("secret-aMove", persisted.getDescription());
    }

    @Test
    public void save_update_preserves_excluded_field_and_masks_save_response() {
        CodeList stored = seedRow(ddA, marker + "-save-field", "protected");
        installDescriptionExclusionRule();

        QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
        req.rootType = CodeList.class.getName();
        req.realm = realm;
        req.entity = new HashMap<>();
        req.entity.put("id", stored.getId());
        req.entity.put("category", stored.getCategory());
        req.entity.put("key", stored.getKey());
        req.entity.put("refName", stored.getRefName());
        req.entity.put("version", stored.getVersion());
        req.entity.put("description", "overwrite-attempt");
        req.entity.put("valueType", "STRING");
        req.entity.put("dataDomain", ddA);

        ResourceContext saveContext = testUtils.getResourceContext("integration", "query", "save");
        try (SecuritySession ignored = new SecuritySession(pcA, saveContext)) {
            Response response = resource.save(req);
            assertEquals(200, response.getStatus());
            QueryGatewayResource.SaveResponse body = (QueryGatewayResource.SaveResponse) response.getEntity();
            assertFalse(body.entity.containsKey("description"),
                    "save response must not disclose a field excluded by policy");
        } finally {
            ruleContext.clear();
            ruleContext.ensureDefaultRules();
        }

        CodeList persisted = morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("_id", stored.getId())).first();
        assertNotNull(persisted);
        assertEquals("secret-protected", persisted.getDescription(),
                "standard repository save must preserve the stored protected value");
    }

    @Test
    public void save_create_rejects_policy_excluded_field() {
        installDescriptionExclusionRule();
        String refName = marker + "-create-field:protected";

        QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
        req.rootType = CodeList.class.getName();
        req.realm = realm;
        req.entity = new HashMap<>();
        req.entity.put("category", marker + "-create-field");
        req.entity.put("key", "protected");
        req.entity.put("refName", refName);
        req.entity.put("description", "create-attempt");
        req.entity.put("valueType", "STRING");

        ResourceContext saveContext = testUtils.getResourceContext("integration", "query", "save");
        try (SecuritySession ignored = new SecuritySession(pcA, saveContext)) {
            ForbiddenException denied = assertThrows(ForbiddenException.class, () -> resource.save(req));
            assertTrue(denied.getMessage().contains("protected by field-level policy"));
        } finally {
            ruleContext.clear();
            ruleContext.ensureDefaultRules();
        }

        CodeList persisted = morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("refName", refName)).first();
        assertNull(persisted, "a create containing a protected field must not be persisted");
    }

    @Test
    public void direct_field_update_rejects_policy_excluded_path() {
        CodeList stored = seedRow(ddA, marker + "-direct-field-update", "protected-update");
        installDescriptionExclusionRule();

        ResourceContext updateContext = testUtils.getResourceContext("integration", "query", "save");
        try (SecuritySession ignored = new SecuritySession(pcA, updateContext)) {
            MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
            assertThrows(SecurityException.class, () -> codeListRepo.update(
                    ds, stored.getId(), Pair.of("description", "overwrite-attempt")));
        } finally {
            ruleContext.clear();
            ruleContext.ensureDefaultRules();
        }

        CodeList persisted = morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("_id", stored.getId())).first();
        assertNotNull(persisted);
        assertEquals("secret-protected-update", persisted.getDescription());
    }

    @Test
    public void save_update_cannot_upsert_or_overwrite_cross_dataDomain_row() {
        CodeList bRow = seedRow(ddB, marker + "-save-cross", "bSave");

        QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
        req.rootType = CodeList.class.getName();
        req.realm = realm;
        req.entity = new HashMap<>();
        req.entity.put("id", bRow.getId());
        req.entity.put("category", bRow.getCategory());
        req.entity.put("key", bRow.getKey());
        req.entity.put("refName", bRow.getRefName());
        req.entity.put("description", "tenant-A-overwrite-attempt");
        req.entity.put("valueType", "STRING");
        req.entity.put("dataDomain", ddA);

        ResourceContext saveContext = testUtils.getResourceContext("integration", "query", "save");
        try (SecuritySession ignored = new SecuritySession(pcA, saveContext)) {
            assertThrows(jakarta.ws.rs.NotFoundException.class, () -> resource.save(req));
        }

        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        CodeList stored = ds.find(CodeList.class).filter(Filters.eq("_id", bRow.getId())).first();
        assertNotNull(stored);
        assertEquals("secret-bSave", stored.getDescription(),
                "a cross-domain update must leave the stored row unchanged");
    }

    @Test
    public void save_rejects_body_realm_that_differs_from_authenticated_realm() {
        QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
        req.rootType = CodeList.class.getName();
        req.realm = realm + "-OTHER";
        req.entity = new HashMap<>();
        req.entity.put("category", marker + "-realm");
        req.entity.put("key", "wrong-realm");
        req.entity.put("refName", marker + "-realm:wrong-realm");
        req.entity.put("valueType", "STRING");

        ResourceContext saveContext = testUtils.getResourceContext("integration", "query", "save");
        try (SecuritySession ignored = new SecuritySession(pcA, saveContext)) {
            assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> resource.save(req));
        }
    }

    // ------------------------------------------------------------------
    // (c) delete / deleteMany cannot affect rows outside the caller's DataDomain
    // ------------------------------------------------------------------

    @Test
    public void delete_by_id_cannot_remove_cross_dataDomain_row() {
        CodeList bRow = seedRow(ddB, marker + "-del", "bDel");
        String bId = bRow.getId().toHexString();

        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            QueryGatewayResource.DeleteRequest req = new QueryGatewayResource.DeleteRequest();
            req.rootType = CodeList.class.getName();
            req.realm = realm;
            req.id = bId;

            Response resp = resource.delete(req);
            assertEquals(404, resp.getStatus(), "tenant-A principal must not be able to delete a tenant-B row");
        }

        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        CodeList still = ds.find(CodeList.class).filter(Filters.eq("_id", bRow.getId())).first();
        assertNotNull(still, "tenant-B row must NOT have been deleted by the tenant-A principal");
    }

    @Test
    public void deleteMany_cannot_remove_cross_dataDomain_rows() {
        String delMarker = marker + "-dm";
        seedRow(ddA, delMarker, "a1");
        CodeList b1 = seedRow(ddB, delMarker, "b1");

        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            QueryGatewayResource.DeleteManyRequest req = new QueryGatewayResource.DeleteManyRequest();
            req.rootType = CodeList.class.getName();
            req.realm = realm;
            req.query = "category:" + delMarker;

            Response resp = resource.deleteMany(req);
            assertEquals(200, resp.getStatus());
            QueryGatewayResource.DeleteManyResponse body = (QueryGatewayResource.DeleteManyResponse) resp.getEntity();
            assertEquals(1L, body.deletedCount,
                    "deleteMany must only delete the single tenant-A row, never the tenant-B row");
        }

        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        CodeList stillB = ds.find(CodeList.class).filter(Filters.eq("_id", b1.getId())).first();
        assertNotNull(stillB, "tenant-B row must survive a tenant-A deleteMany");
    }

    // ------------------------------------------------------------------
    // (d) the root's own functional area governs it through the gateway too
    //     (CodeList is INTEGRATION/CODE_LISTS; the gateway is integration/query)
    // ------------------------------------------------------------------

    /** A rule for the admin role on CodeList's own area and {@code action}, not on integration/query. */
    private void installCodeListDomainRule(String action, RuleEffect effect, String andFilter) {
        installCodeListDomainRule(action, effect, andFilter, List.of());
    }

    private void installCodeListDomainRule(String action, RuleEffect effect, String andFilter,
                                           List<String> excludedFields) {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity("admin").withArea("INTEGRATION").withFunctionalDomain("CODE_LISTS")
                .withAction(action).build();
        SecurityURIBody body = new SecurityURIBody.Builder()
                .withOrgRefName("*").withAccountNumber("*").withRealm("*")
                .withTenantId("*").withOwnerId("*").withDataSegment("*").build();
        Rule.Builder rule = new Rule.Builder()
                .withName("gateway-test-codelist-" + action + "-" + effect + "-" + marker)
                .withSecurityURI(new SecurityURI(header, body))
                .withEffect(effect)
                .withPriority(-100)
                .withFinalRule(effect == RuleEffect.DENY)
                .withExcludedFields(excludedFields);
        if (andFilter != null) {
            rule.withAndFilterString(andFilter);
        }
        ruleContext.addRule(header, rule.build());
        ruleContext.clearCacheForRealm(realm);
        RuleContext.clearRequestCache();
    }

    private void resetRules() {
        ruleContext.clear();
        ruleContext.ensureDefaultRules();
        ruleContext.clearCacheForRealm(realm);
        RuleContext.clearRequestCache();
    }

    private QueryGatewayResource.FindRequest findMarker() {
        QueryGatewayResource.FindRequest req = new QueryGatewayResource.FindRequest();
        req.rootType = CodeList.class.getName();
        req.query = "category:" + marker;
        req.realm = realm;
        return req;
    }

    @Test
    public void find_and_count_apply_the_roots_own_domain_row_rule() {
        installCodeListDomainRule("find", RuleEffect.ALLOW, "key:a1");
        installCodeListDomainRule("count", RuleEffect.ALLOW, "key:a1");
        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            List<CodeList> rows = rowsOf(resource.find(findMarker()));
            assertEquals(1, rows.size(), "CodeList's own find rule (key:a1) must narrow a gateway find");
            assertEquals("a1", rows.get(0).getKey());
        }
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("count"))) {
            QueryGatewayResource.CountRequest count = new QueryGatewayResource.CountRequest();
            count.rootType = CodeList.class.getName();
            count.query = "category:" + marker;
            count.realm = realm;
            QueryGatewayResource.CountResponse body =
                    (QueryGatewayResource.CountResponse) resource.count(count).getEntity();
            assertEquals(1L, body.count, "count must apply the same rule");
        } finally {
            resetRules();
        }
    }

    @Test
    public void find_count_and_plan_are_refused_when_the_roots_domain_denies_them() {
        installCodeListDomainRule("find", RuleEffect.DENY, null);
        installCodeListDomainRule("count", RuleEffect.DENY, null);
        installCodeListDomainRule("plan", RuleEffect.DENY, null);
        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            jakarta.ws.rs.WebApplicationException find = assertThrows(jakarta.ws.rs.WebApplicationException.class,
                    () -> resource.find(findMarker()));
            assertEquals(403, find.getResponse().getStatus());
        }
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("count"))) {
            QueryGatewayResource.CountRequest count = new QueryGatewayResource.CountRequest();
            count.rootType = CodeList.class.getName();
            count.realm = realm;
            jakarta.ws.rs.WebApplicationException counted = assertThrows(jakarta.ws.rs.WebApplicationException.class,
                    () -> resource.count(count));
            assertEquals(403, counted.getResponse().getStatus(), "a refusal stays 403, not a CountFailed 500");
        }
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("plan"))) {
            QueryGatewayResource.PlanRequest plan = new QueryGatewayResource.PlanRequest();
            plan.rootType = CodeList.class.getName();
            plan.query = "category:" + marker;
            jakarta.ws.rs.WebApplicationException planned = assertThrows(jakarta.ws.rs.WebApplicationException.class,
                    () -> resource.plan(plan));
            assertEquals(403, planned.getResponse().getStatus());
        } finally {
            resetRules();
        }
    }

    @Test
    public void an_unresolved_variable_in_the_roots_domain_rule_matches_nothing() {
        installCodeListDomainRule("find", RuleEffect.ALLOW, "key:${gatewayTestNoSuchVariable}");
        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            assertEquals(0, rowsOf(resource.find(findMarker())).size(),
                    "a domain rule whose variable cannot be resolved must fail closed, not be dropped");
        } finally {
            resetRules();
        }
    }

    @Test
    public void delete_applies_the_roots_own_domain_delete_rule() {
        CodeList a2 = ruleScopedRow("a2");
        installCodeListDomainRule("delete", RuleEffect.ALLOW, "key:a1");
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("delete"))) {
            QueryGatewayResource.DeleteRequest req = new QueryGatewayResource.DeleteRequest();
            req.rootType = CodeList.class.getName();
            req.realm = realm;
            req.id = a2.getId().toHexString();
            assertEquals(404, resource.delete(req).getStatus(),
                    "a row outside CodeList's own delete rule must not be deletable through the gateway");
        } finally {
            resetRules();
        }
        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        assertNotNull(ds.find(CodeList.class).filter(Filters.eq("_id", a2.getId())).first());
    }

    @Test
    public void deleteMany_is_refused_when_the_roots_domain_denies_delete() {
        installCodeListDomainRule("deleteMany", RuleEffect.DENY, null);
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("deleteMany"))) {
            QueryGatewayResource.DeleteManyRequest req = new QueryGatewayResource.DeleteManyRequest();
            req.rootType = CodeList.class.getName();
            req.realm = realm;
            req.query = "category:" + marker;
            jakarta.ws.rs.WebApplicationException refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
                    () -> resource.deleteMany(req));
            assertEquals(403, refused.getResponse().getStatus(), "a refusal stays 403, not DeleteBlocked 409");
        } finally {
            resetRules();
        }
        assertEquals(2L, morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("category", marker), Filters.eq("dataDomain.tenantId", ddA.getTenantId())).count());
    }

    @Test
    public void save_create_is_refused_when_the_roots_domain_denies_create() {
        installCodeListDomainRule("save", RuleEffect.DENY, null);
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("save"))) {
            QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
            req.rootType = CodeList.class.getName();
            req.realm = realm;
            HashMap<String, Object> entity = new HashMap<>();
            entity.put("category", marker + "-create");
            entity.put("key", "c1");
            entity.put("refName", marker + "-create:c1");
            entity.put("valueType", "STRING");
            req.entity = entity;
            jakarta.ws.rs.WebApplicationException refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
                    () -> resource.save(req));
            assertEquals(403, refused.getResponse().getStatus());
        } finally {
            resetRules();
        }
        assertEquals(0L, morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("category", marker + "-create")).count());
    }

    @Test
    public void save_update_applies_the_roots_own_domain_update_rule() {
        CodeList a2 = ruleScopedRow("a2");
        installCodeListDomainRule("save", RuleEffect.ALLOW, "key:a1");
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("save"))) {
            QueryGatewayResource.SaveRequest req = new QueryGatewayResource.SaveRequest();
            req.rootType = CodeList.class.getName();
            req.realm = realm;
            HashMap<String, Object> entity = new HashMap<>();
            entity.put("id", a2.getId().toHexString());
            entity.put("category", marker);
            entity.put("key", "a2");
            entity.put("refName", a2.getRefName());
            entity.put("valueType", "STRING");
            entity.put("description", "changed");
            req.entity = entity;
            assertThrows(jakarta.ws.rs.NotFoundException.class, () -> resource.save(req),
                    "a row outside CodeList's own save rule must not be updatable through the gateway");
        } finally {
            resetRules();
        }
        CodeList stored = morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("_id", a2.getId())).first();
        assertEquals("secret-a2", stored.getDescription());
    }

    @Test
    public void save_enforces_the_root_write_filter_on_the_resulting_entity() {
        CodeList a1 = ruleScopedRow("a1");
        installCodeListDomainRule("save", RuleEffect.ALLOW, "key:a1");
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("save"))) {
            var create = codeListSave(null, marker + "-write-filter", "a2", "new");
            var update = codeListSave(a1, marker, "a2", "changed");
            assertThrows(com.e2eq.framework.model.securityrules.SecurityCheckException.class,
                    () -> resource.save(create));
            // These direct calls stand in for separate HTTP requests.
            RuleContext.clearRequestCache();
            assertThrows(com.e2eq.framework.model.securityrules.SecurityCheckException.class,
                    () -> resource.save(update));
        } finally {
            resetRules();
        }
        assertEquals("a1", morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("_id", a1.getId())).first().getKey());
        assertEquals(0L, morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("category", marker + "-write-filter")).count());
    }

    @Test
    public void save_uses_the_root_save_field_policy_even_when_find_has_different_exclusions() {
        CodeList a1 = ruleScopedRow("a1");
        installCodeListDomainRule("find", RuleEffect.ALLOW, null, List.of("key"));
        installCodeListDomainRule("save", RuleEffect.ALLOW, null, List.of("description"));
        try (SecuritySession ignored = new SecuritySession(pcA, gatewayAction("save"))) {
            assertThrows(ForbiddenException.class, () -> resource.save(
                    codeListSave(null, marker + "-protected", "new", "forbidden")));
            assertEquals(200, resource.save(codeListSave(a1, marker, "new-key", "forbidden")).getStatus());
        } finally {
            resetRules();
        }
        CodeList stored = morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("_id", a1.getId())).first();
        assertEquals("new-key", stored.getKey());
        assertEquals("secret-a1", stored.getDescription());
    }

    private QueryGatewayResource.SaveRequest codeListSave(CodeList stored, String category, String key,
                                                          String description) {
        var request = new QueryGatewayResource.SaveRequest();
        request.rootType = CodeList.class.getName();
        request.realm = realm;
        request.entity = new HashMap<>(Map.of("category", category, "key", key, "description", description,
                "refName", stored == null ? category + ":" + key : stored.getRefName(), "valueType", "STRING"));
        if (stored != null) {
            request.entity.put("id", stored.getId().toHexString());
            request.entity.put("version", stored.getVersion());
        }
        return request;
    }

    /** The gateway's ResourceContext for {@code action}, as the security filter sets it per endpoint. */
    private ResourceContext gatewayAction(String action) {
        return testUtils.getResourceContext("integration", "query", action);
    }

    /** The tenant-A row with {@code key} seeded in setUp. */
    private CodeList ruleScopedRow(String key) {
        return morphiaDataStoreWrapper.getDataStore(realm).find(CodeList.class)
                .filter(Filters.eq("category", marker), Filters.eq("key", key),
                        Filters.eq("dataDomain.tenantId", ddA.getTenantId()))
                .first();
    }
}
