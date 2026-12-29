package com.e2eq.framework.model.persistent.morphia.compiler.mongo;

import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler.AggregateOp;
import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler.GroupAggregateSpec;
import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler.GroupDimension;
import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler.GroupSortField;
import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler.HavingOp;
import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler.HavingSpec;
import com.e2eq.framework.model.persistent.morphia.compiler.mongo.MongoAggregationCompiler.MeasureSpec;
import dev.morphia.query.filters.Filters;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MongoAggregationCompilerGroupTest {

    @Test
    void compileGroupAggregateBuildsGovernedMatchGroupProjectHavingSortLimit() {
        MongoAggregationCompiler compiler = new MongoAggregationCompiler();
        GroupAggregateSpec spec = new GroupAggregateSpec(
                Filters.and(
                        Filters.eq("status", "IN_TRANSIT"),
                        Filters.eq("dataDomain.tenantId", "tenant-a")),
                List.of(
                        new GroupDimension("attributes.carrier", "carrier"),
                        new GroupDimension("dataDomain.tenantId", "dataDomain.tenantId")),
                List.of(
                        new MeasureSpec("shipmentCount", AggregateOp.COUNT, null),
                        new MeasureSpec("nonNullEtaCount", AggregateOp.COUNT, "attributes.eta"),
                        new MeasureSpec("distinctRoutes", AggregateOp.COUNT_DISTINCT, "attributes.routeCode"),
                        new MeasureSpec("totalWeight", AggregateOp.SUM, "attributes.weightKg"),
                        new MeasureSpec("avgWeight", AggregateOp.AVG, "attributes.weightKg"),
                        new MeasureSpec("minWeight", AggregateOp.MIN, "attributes.weightKg"),
                        new MeasureSpec("maxWeight", AggregateOp.MAX, "attributes.weightKg")),
                List.of(
                        new HavingSpec("shipmentCount", HavingOp.GTE, 2),
                        new HavingSpec("shipmentCount", HavingOp.LTE, 100)),
                List.of(new GroupSortField("totalWeight", false)),
                26,
                5);

        List<Bson> pipeline = compiler.compileGroupAggregate(spec);
        assertEquals(7, pipeline.size(), "Expected $match, $group, $project, $match(having), $sort, $skip, $limit");

        Document preMatch = ((Document) pipeline.get(0)).get("$match", Document.class);
        assertNotNull(preMatch);
        assertTrue(preMatch.containsKey("$and"));

        Document group = ((Document) pipeline.get(1)).get("$group", Document.class);
        assertNotNull(group);
        Document idDoc = group.get("_id", Document.class);
        assertEquals("$attributes.carrier", idDoc.getString("__g0"));
        assertEquals("$dataDomain.tenantId", idDoc.getString("__g1"));
        assertTrue(group.containsKey("__cd_distinctRoutes"));
        assertTrue(group.containsKey("__sum_totalWeight"));
        assertTrue(group.containsKey("__nn_totalWeight"));

        Document project = ((Document) pipeline.get(2)).get("$project", Document.class);
        assertEquals(0, project.getInteger("_id"));
        assertEquals("$_id.__g0", project.getString("carrier"));
        assertEquals("$_id.__g1", project.getString("__out_g1"),
                "Dotted external alias must use safe flat stage key inside Mongo");

        Document having = ((Document) pipeline.get(3)).get("$match", Document.class);
        assertEquals(2, having.getList("$and", Document.class).size());

        Document sort = ((Document) pipeline.get(4)).get("$sort", Document.class);
        assertEquals(-1, sort.getInteger("totalWeight"));
        assertEquals(1, sort.getInteger("carrier"), "Group aliases are appended as deterministic tie-breakers");
        assertEquals(1, sort.getInteger("__out_g1"));

        assertEquals(5, ((Document) pipeline.get(5)).getInteger("$skip"));
        assertEquals(26, ((Document) pipeline.get(6)).getInteger("$limit"));

        // Verify remapOutputAliases restores dotted external group alias cleanly
        Document sampleOut = new Document("carrier", "DHL")
                .append("__out_g1", "tenant-a")
                .append("shipmentCount", 4)
                .append("nonNullEtaCount", 3)
                .append("distinctRoutes", 2)
                .append("totalWeight", 120.5)
                .append("avgWeight", 30.125)
                .append("minWeight", 10.0)
                .append("maxWeight", 50.5);
        List<Map<String, Object>> remapped = MongoAggregationCompiler.remapOutputAliases(List.of(sampleOut), spec);
        assertEquals(1, remapped.size());
        assertEquals("DHL", remapped.get(0).get("carrier"));
        assertEquals("tenant-a", remapped.get(0).get("dataDomain.tenantId"));
        assertEquals(2, remapped.get(0).get("distinctRoutes"));
    }

    @Test
    void grandTotalWithoutGroupByUsesNullId() {
        MongoAggregationCompiler compiler = new MongoAggregationCompiler();
        GroupAggregateSpec spec = new GroupAggregateSpec(
                null,
                List.of(),
                List.of(new MeasureSpec("total", AggregateOp.COUNT, null)),
                List.of(),
                List.of(),
                10,
                0);
        List<Bson> pipeline = compiler.compileGroupAggregate(spec);
        Document group = ((Document) pipeline.get(0)).get("$group", Document.class);
        assertTrue(group.containsKey("_id"));
        assertNull(group.get("_id"));
    }

    @Test
    void rejectsUnsafeIdentifiersUnknownAliasesAndMissingMeasureField() {
        MongoAggregationCompiler compiler = new MongoAggregationCompiler();

        // $ injection in groupBy
        assertThrows(IllegalArgumentException.class, () -> compiler.compileGroupAggregate(
                new GroupAggregateSpec(null,
                        List.of(new GroupDimension("$where", "w")),
                        List.of(new MeasureSpec("c", AggregateOp.COUNT, null)),
                        List.of(), List.of(), 10, 0)));

        // __ reserved prefix in alias
        assertThrows(IllegalArgumentException.class, () -> compiler.compileGroupAggregate(
                new GroupAggregateSpec(null,
                        List.of(),
                        List.of(new MeasureSpec("__bad", AggregateOp.COUNT, null)),
                        List.of(), List.of(), 10, 0)));

        // SUM without field
        assertThrows(IllegalArgumentException.class, () -> compiler.compileGroupAggregate(
                new GroupAggregateSpec(null,
                        List.of(),
                        List.of(new MeasureSpec("s", AggregateOp.SUM, null)),
                        List.of(), List.of(), 10, 0)));

        // HAVING on undeclared alias
        assertThrows(IllegalArgumentException.class, () -> compiler.compileGroupAggregate(
                new GroupAggregateSpec(null,
                        List.of(new GroupDimension("category", "category")),
                        List.of(new MeasureSpec("c", AggregateOp.COUNT, null)),
                        List.of(new HavingSpec("undeclared", HavingOp.GT, 1)),
                        List.of(), 10, 0)));

        // Duplicate output alias across groupBy and measure
        assertThrows(IllegalArgumentException.class, () -> compiler.compileGroupAggregate(
                new GroupAggregateSpec(null,
                        List.of(new GroupDimension("category", "dup")),
                        List.of(new MeasureSpec("dup", AggregateOp.COUNT, null)),
                        List.of(), List.of(), 10, 0)));
    }

    @Test
    void extractReferencedFieldsWalksNestedLogicalFilters() {
        MongoAggregationCompiler compiler = new MongoAggregationCompiler();
        Set<String> refs = compiler.extractReferencedFields(
                Filters.and(
                        Filters.eq("category", "SHIPMENT"),
                        Filters.or(Filters.gt("weightKg", 10), Filters.eq("secretNotes", "x"))));
        assertEquals(Set.of("category", "weightKg", "secretNotes"), refs);
    }
}
