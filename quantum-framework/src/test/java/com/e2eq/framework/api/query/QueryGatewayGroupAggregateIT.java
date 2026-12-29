package com.e2eq.framework.api.query;

import com.e2eq.framework.model.persistent.base.BaseModel;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.model.securityrules.SecurityURI;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.security.runtime.SecuritySession;
import com.e2eq.framework.util.TestUtils;
import dev.morphia.MorphiaDatastore;
import dev.morphia.annotations.Entity;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
public class QueryGatewayGroupAggregateIT {

    @Entity(value = "agg_metric_shipments", useDiscriminator = false)
    @RegisterForReflection
    @Data
    @EqualsAndHashCode(callSuper = true)
    public static class AggShipment extends BaseModel {
        protected String batchMarker;
        protected String carrier;
        protected String routeCode;
        protected Double weightKg;
        protected String secretCostCode;

        @Override
        public String bmFunctionalArea() {
            return "LOGISTICS";
        }

        @Override
        public String bmFunctionalDomain() {
            return "SHIPMENT";
        }
    }

    @Inject
    QueryGatewayResource resource;

    @Inject
    MorphiaDataStoreWrapper morphiaDataStoreWrapper;

    @Inject
    TestUtils testUtils;

    @Inject
    RuleContext ruleContext;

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
        marker = "agg-" + System.nanoTime();
        MorphiaDatastore ds = morphiaDataStoreWrapper.getDataStore(realm);
        ds.getMapper().map(AggShipment.class);

        DataDomain base = testUtils.getTestPrincipalContext(testUtils.getTestUserId(), new String[]{"admin"}).getDataDomain();
        ddA = new DataDomain(base.getOrgRefName(), base.getAccountNum(), base.getTenantId(), base.getDataSegment(), base.getOwnerId());
        ddB = new DataDomain(base.getOrgRefName(), base.getAccountNum(), base.getTenantId() + "-OTHER", base.getDataSegment(), "ownerB");

        pcA = testUtils.getTestPrincipalContext(testUtils.getTestUserId(), new String[]{"admin", "user"});
        rc = testUtils.getResourceContext("integration", "query", "find");

        // Tenant A rows
        seed(ds, ddA, "DHL", "NYC-LAX", 100.0, "COST-HIGH");
        seed(ds, ddA, "DHL", "NYC-LAX", 150.0, "COST-HIGH");
        seed(ds, ddA, "DHL", null, 50.0, "COST-LOW"); // null routeCode tests COUNT_DISTINCT null exclusion
        seed(ds, ddA, "UPS", "CHI-MIA", 80.0, "COST-MED");
        seed(ds, ddA, "NO_WEIGHT", "SEA-DEN", null, "COST-NONE"); // all-null numeric group tests SUM -> null

        // Tenant B row — MUST be excluded by DataDomain policy BEFORE $group
        seed(ds, ddB, "DHL", "SECRET-ROUTE", 9999.0, "OTHER-TENANT-SECRET");
    }

    private void seed(MorphiaDatastore ds, DataDomain dd, String carrier, String route, Double weight, String secret) {
        AggShipment s = new AggShipment();
        s.setRefName(marker + "-" + carrier + "-" + System.nanoTime());
        s.setBatchMarker(marker);
        s.setCarrier(carrier);
        s.setRouteCode(route);
        s.setWeightKg(weight);
        s.setSecretCostCode(secret);
        s.setDataDomain(dd);
        try (SecurityCallScope.Scope ignored = SecurityCallScope.openIgnoringRules()) {
            ds.save(s);
        }
    }

    private void installExclusionOnSecretCostCode() {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity("admin").withArea("LOGISTICS").withFunctionalDomain("SHIPMENT").withAction("*").build();
        SecurityURIBody body = new SecurityURIBody.Builder()
                .withOrgRefName("*").withAccountNumber("*").withRealm("*")
                .withTenantId("*").withOwnerId("*").withDataSegment("*").build();
        Rule excludeRule = new Rule.Builder()
                .withName("exclude-secret-cost-" + marker)
                .withSecurityURI(new SecurityURI(header, body))
                .withEffect(RuleEffect.ALLOW)
                .withAndFilterString("dataDomain.tenantId:${pTenantId}")
                .withExcludedFields(List.of("secretCostCode"))
                .withPriority(-40)
                .withFinalRule(false)
                .build();
        ruleContext.addRule(header, excludeRule);
        ruleContext.clearCacheForRealm(realm);
        RuleContext.clearRequestCache();
    }

    private static QueryGatewayResource.AggregateMeasure measure(String alias, String op, String field) {
        QueryGatewayResource.AggregateMeasure m = new QueryGatewayResource.AggregateMeasure();
        m.alias = alias;
        m.op = op;
        m.field = field;
        return m;
    }

    @Test
    public void aggregate_enforces_tenant_isolation_before_grouping_and_computes_all_ops() {
        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            QueryGatewayResource.AggregateRequest req = new QueryGatewayResource.AggregateRequest();
            req.rootType = AggShipment.class.getName();
            req.realm = realm;
            req.query = "batchMarker:\"" + marker + "\"";
            req.groupBy = List.of("carrier");
            req.measures = List.of(
                    measure("cnt", "COUNT", null),
                    measure("routes", "COUNT_DISTINCT", "routeCode"),
                    measure("totalKg", "SUM", "weightKg"),
                    measure("avgKg", "AVG", "weightKg"),
                    measure("minKg", "MIN", "weightKg"),
                    measure("maxKg", "MAX", "weightKg"));
            QueryGatewayResource.SortSpec sort = new QueryGatewayResource.SortSpec();
            sort.field = "carrier";
            sort.dir = "ASC";
            req.sort = List.of(sort);

            Response resp = resource.aggregate(req);
            assertEquals(200, resp.getStatus());
            QueryGatewayResource.AggregateResponse out = (QueryGatewayResource.AggregateResponse) resp.getEntity();
            assertEquals(3, out.rows.size());
            assertFalse(out.hasMore);

            // DHL: 3 tenant-A rows (100 + 150 + 50 = 300.0; tenant-B 9999.0 MUST NOT appear!)
            // routeCode has ["NYC-LAX", "NYC-LAX", null] => COUNT_DISTINCT == 1 (null excluded!)
            Map<String, Object> dhl = out.rows.get(0);
            assertEquals("DHL", dhl.get("carrier"));
            assertEquals(3, ((Number) dhl.get("cnt")).intValue());
            assertEquals(1, ((Number) dhl.get("routes")).intValue());
            assertEquals(300.0, ((Number) dhl.get("totalKg")).doubleValue(), 0.001);
            assertEquals(100.0, ((Number) dhl.get("avgKg")).doubleValue(), 0.001);
            assertEquals(50.0, ((Number) dhl.get("minKg")).doubleValue(), 0.001);
            assertEquals(150.0, ((Number) dhl.get("maxKg")).doubleValue(), 0.001);

            // NO_WEIGHT: 1 row with weightKg == null => SUM must be null (SQL parity), not 0!
            Map<String, Object> noWeight = out.rows.get(1);
            assertEquals("NO_WEIGHT", noWeight.get("carrier"));
            assertEquals(1, ((Number) noWeight.get("cnt")).intValue());
            assertNull(noWeight.get("totalKg"), "SUM over all-null numeric group must return null");
            assertNull(noWeight.get("avgKg"));

            // UPS: 1 row (80.0)
            Map<String, Object> ups = out.rows.get(2);
            assertEquals("UPS", ups.get("carrier"));
            assertEquals(80.0, ((Number) ups.get("totalKg")).doubleValue(), 0.001);
        }
    }

    @Test
    public void aggregate_supports_having_paging_hasMore_and_empty_grand_total() {
        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            QueryGatewayResource.AggregateRequest req = new QueryGatewayResource.AggregateRequest();
            req.rootType = AggShipment.class.getName();
            req.realm = realm;
            req.query = "batchMarker:\"" + marker + "\"";
            req.groupBy = List.of("carrier");
            req.measures = List.of(measure("cnt", "COUNT", null));
            QueryGatewayResource.AggregateHaving h = new QueryGatewayResource.AggregateHaving();
            h.alias = "cnt";
            h.op = "GTE";
            h.value = 1;
            req.having = List.of(h);
            req.limit = 2;
            req.offset = 0;

            Response page1 = resource.aggregate(req);
            assertEquals(200, page1.getStatus());
            QueryGatewayResource.AggregateResponse out1 = (QueryGatewayResource.AggregateResponse) page1.getEntity();
            assertEquals(2, out1.rows.size());
            assertTrue(out1.hasMore, "3 groups total with limit=2 must report hasMore=true");

            // Grand total over empty set returns 1 synthesized row {cnt: 0, totalKg: null}
            QueryGatewayResource.AggregateRequest emptyReq = new QueryGatewayResource.AggregateRequest();
            emptyReq.rootType = AggShipment.class.getName();
            emptyReq.realm = realm;
            emptyReq.query = "batchMarker:\"nonexistent-" + marker + "\"";
            emptyReq.groupBy = List.of();
            emptyReq.measures = List.of(
                    measure("cnt", "COUNT", null),
                    measure("totalKg", "SUM", "weightKg"));

            Response emptyResp = resource.aggregate(emptyReq);
            assertEquals(200, emptyResp.getStatus());
            QueryGatewayResource.AggregateResponse emptyOut =
                    (QueryGatewayResource.AggregateResponse) emptyResp.getEntity();
            assertEquals(1, emptyOut.rows.size());
            assertEquals(0L, ((Number) emptyOut.rows.get(0).get("cnt")).longValue());
            assertNull(emptyOut.rows.get(0).get("totalKg"));
        }
    }

    @Test
    public void aggregate_refuses_403_on_policy_excluded_field_in_groupBy_measure_or_filter() {
        installExclusionOnSecretCostCode();
        try (SecuritySession ignored = new SecuritySession(pcA, rc)) {
            // 1) Excluded field in groupBy -> 403
            QueryGatewayResource.AggregateRequest byGroup = new QueryGatewayResource.AggregateRequest();
            byGroup.rootType = AggShipment.class.getName();
            byGroup.realm = realm;
            byGroup.query = "batchMarker:\"" + marker + "\"";
            byGroup.groupBy = List.of("secretCostCode");
            byGroup.measures = List.of(measure("cnt", "COUNT", null));
            Response r1 = resource.aggregate(byGroup);
            assertEquals(403, r1.getStatus());
            assertEquals("aggregate_on_excluded_field", ((Map<?, ?>) r1.getEntity()).get("code"));

            // 2) Excluded field in measure -> 403
            QueryGatewayResource.AggregateRequest byMeasure = new QueryGatewayResource.AggregateRequest();
            byMeasure.rootType = AggShipment.class.getName();
            byMeasure.realm = realm;
            byMeasure.query = "batchMarker:\"" + marker + "\"";
            byMeasure.groupBy = List.of("carrier");
            byMeasure.measures = List.of(measure("distinctSecrets", "COUNT_DISTINCT", "secretCostCode"));
            Response r2 = resource.aggregate(byMeasure);
            assertEquals(403, r2.getStatus());
            assertEquals("aggregate_on_excluded_field", ((Map<?, ?>) r2.getEntity()).get("code"));

            // 3) Excluded field in caller filter -> 403
            QueryGatewayResource.AggregateRequest byFilter = new QueryGatewayResource.AggregateRequest();
            byFilter.rootType = AggShipment.class.getName();
            byFilter.realm = realm;
            byFilter.query = "batchMarker:\"" + marker + "\" && secretCostCode:\"COST-HIGH\"";
            byFilter.groupBy = List.of("carrier");
            byFilter.measures = List.of(measure("cnt", "COUNT", null));
            Response r3 = resource.aggregate(byFilter);
            assertEquals(403, r3.getStatus());
            assertEquals("filter_on_excluded_field", ((Map<?, ?>) r3.getEntity()).get("code"));
        }
    }
}
