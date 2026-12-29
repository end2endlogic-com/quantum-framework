package com.e2eq.framework.model.persistent.morphia.compiler.mongo;

import com.e2eq.framework.model.persistent.morphia.metadata.JoinSpec;
import com.e2eq.framework.model.persistent.morphia.planner.LogicalPlan;
import dev.morphia.MorphiaDatastore;
import dev.morphia.query.filters.Filter;
import dev.morphia.query.filters.LogicalFilter;
import dev.morphia.query.filters.RegexFilter;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Mongo aggregation compiler (v1 incremental):
 * - Preserves a first marker stage for tests
 * - Builds per-expand $lookup/$set/$project stages
 */
public class MongoAggregationCompiler {

    private final MorphiaDatastore datastore;

    public MongoAggregationCompiler() {
        this(null);
    }

    public MongoAggregationCompiler(MorphiaDatastore datastore) {
        this.datastore = datastore;
    }

    public static record StagePolicy(Filter rowFilter, Document rowMatch, java.util.Set<String> excludedFields) {
        public StagePolicy(Filter rowFilter, java.util.Set<String> excludedFields) {
            this(rowFilter, null, excludedFields);
        }
        public StagePolicy(Document rowMatch, java.util.Set<String> excludedFields) {
            this(null, rowMatch, excludedFields);
        }
        public StagePolicy(Filter rowFilter) {
            this(rowFilter, null, java.util.Set.of());
        }
        public StagePolicy(Document rowMatch) {
            this(null, rowMatch, java.util.Set.of());
        }
        public StagePolicy(java.util.Set<String> excludedFields) {
            this(null, null, excludedFields);
        }
    }

    public List<Bson> compile(LogicalPlan plan) {
        return compile(plan, java.util.Collections.emptyMap());
    }

    public List<Bson> compile(LogicalPlan plan, java.util.Map<String, StagePolicy> stagePolicies) {
        List<Bson> pipeline = new ArrayList<>();
        // 1) Marker stage to make tests deterministic without changing behavior
        List<String> paths = plan.expansions.stream().map(e -> e.path).toList();
        pipeline.add(new Document("$plannedExpandPaths", paths));

        // 1.25) Root $match from simple filters (when available). Insert before sort/limit.
        Document match = toMatch(plan.rootFilter);
        if (match != null && !match.isEmpty()) {
            pipeline.add(new Document("$match", match));
        }

        // 1.5) Root stages: $sort → $skip → $limit (apply before lookups when present)
        if (plan.sort != null && plan.sort.fields != null && !plan.sort.fields.isEmpty()) {
            Document sort = new Document();
            for (LogicalPlan.SortSpec.Field f : plan.sort.fields) {
                if (f != null && f.name != null && !f.name.isBlank()) {
                    sort.append(f.name, f.dir >= 0 ? 1 : -1);
                }
            }
            if (!sort.isEmpty()) {
                pipeline.add(new Document("$sort", sort));
            }
        }
        if (plan.page != null) {
            if (plan.page.skip != null && plan.page.skip > 0) {
                pipeline.add(new Document("$skip", plan.page.skip));
            }
            if (plan.page.limit != null && plan.page.limit > 0) {
                pipeline.add(new Document("$limit", plan.page.limit));
            }
        }

        // 2) Append per-expand stages (single-hop only)
        for (LogicalPlan.Expand e : plan.expansions) {
            String path = e.path;
            String temp = tempAlias(path);

            JoinSpec j = e.join;
            if (j == null || j.fromCollection == null || j.fromCollection.isBlank()
                    || j.localIdExpr == null || j.localIdExpr.isBlank()) {
                throw new IllegalArgumentException(
                        "Expand path '" + path + "' has no complete join metadata; aggregation denied");
            }
            String from = j.fromCollection;
            String localIdExpr = j.localIdExpr;
            String tenantField = j.tenantField;

            Document letDoc = new Document(e.array ? "ids" : "id", "$" + localIdExpr);
            if (tenantField != null && !tenantField.isBlank()) {
                letDoc.append("tenant", "$" + tenantField);
            }

            List<Object> andList = new ArrayList<>();
            if (e.array) {
                andList.add(new Document("$in", List.of("$_id", "$$ids")));
            } else {
                andList.add(new Document("$eq", List.of("$_id", "$$id")));
            }
            if (tenantField != null && !tenantField.isBlank()) {
                andList.add(new Document("$eq", List.of("$" + tenantField, "$$tenant")));
            }
            Document matchExpr = new Document("$expr", (andList.size() == 1) ? andList.get(0) : new Document("$and", andList));

            List<Document> innerPipeline = new ArrayList<>();
            innerPipeline.add(new Document("$match", matchExpr));

            // Target model row security / filter from expansion
            if (e.filter != null) {
                Document targetMatch = toMatch(e.filter);
                if (targetMatch != null && !targetMatch.isEmpty()) {
                    innerPipeline.add(new Document("$match", targetMatch));
                }
            }

            // Target model policy from stagePolicies (by path or by from-collection)
            StagePolicy policy = null;
            if (stagePolicies != null && !stagePolicies.isEmpty()) {
                policy = stagePolicies.get(path);
                if (policy == null) {
                    policy = stagePolicies.get(from);
                }
                if (policy == null) {
                    // A caller that governs expansions supplies a policy for every hop; a hop
                    // without one would run its $lookup with no row policy.
                    throw new IllegalArgumentException(
                            "Expand path '" + path + "' has no resolved target policy; aggregation denied");
                }
            }
            if (policy != null) {
                if (policy.rowFilter() != null) {
                    Document policyMatch = toMatch(policy.rowFilter());
                    if (policyMatch != null && !policyMatch.isEmpty()) {
                        innerPipeline.add(new Document("$match", policyMatch));
                    }
                }
                if (policy.rowMatch() != null && !policy.rowMatch().isEmpty()) {
                    innerPipeline.add(new Document("$match", policy.rowMatch()));
                }
            }

            // Target model field projection / exclusions from expansion
            if (e.projection != null) {
                Document projDoc = new Document();
                if (e.projection.includeMode) {
                    for (String inc : e.projection.include) {
                        projDoc.append(inc, 1);
                    }
                    for (String exc : e.projection.exclude) {
                        projDoc.append(exc, 0);
                    }
                    if (!projDoc.containsKey("_id")) {
                        projDoc.append("_id", 1);
                    }
                } else {
                    for (String exc : e.projection.exclude) {
                        projDoc.append(exc, 0);
                    }
                }
                if (!projDoc.isEmpty()) {
                    innerPipeline.add(new Document("$project", projDoc));
                }
            }

            // Target model field exclusions from stage policy
            if (policy != null && policy.excludedFields() != null && !policy.excludedFields().isEmpty()) {
                Document projDoc = new Document();
                for (String exc : policy.excludedFields()) {
                    projDoc.append(exc, 0);
                }
                innerPipeline.add(new Document("$project", projDoc));
            }

            Document lookup = new Document("$lookup", new Document()
                    .append("from", from)
                    .append("let", letDoc)
                    .append("pipeline", innerPipeline)
                    .append("as", temp));
            pipeline.add(lookup);

            // $set to embed hydrated data
            if (e.array) {
                String first = firstSegment(path);
                String last = lastSegment(path);
                Document set = new Document("$set", new Document(first, new Document("$map", new Document()
                        .append("input", "$" + first)
                        .append("as", "it")
                        .append("in", new Document("$mergeObjects", List.of(
                                "$$it",
                                new Document(last, new Document("$arrayElemAt", List.of(
                                        "$" + temp,
                                        new Document("$indexOfArray", List.of("$" + temp + "._id", "$$it." + last + ".entityId"))
                                )))
                        )))
                )));
                pipeline.add(set);
            } else {
                // Single ref: set path to first element of temp array
                pipeline.add(new Document("$set", new Document(path, new Document("$first", "$" + temp))));
            }
            // Drop temp array
            pipeline.add(new Document("$project", new Document(temp, 0)));
        }

        // Root projection (if any)
        if (plan.rootProjection != null) {
            Document projDoc = new Document();
            if (plan.rootProjection.includeMode) {
                for (String inc : plan.rootProjection.include) {
                    projDoc.append(inc, 1);
                }
                for (String exc : plan.rootProjection.exclude) {
                    projDoc.append(exc, 0);
                }
                // preserve default _id unless explicitly excluded or included
                if (!projDoc.containsKey("_id")) {
                    projDoc.append("_id", 1);
                }
            } else {
                for (String exc : plan.rootProjection.exclude) {
                    projDoc.append(exc, 0);
                }
            }
            if (!projDoc.isEmpty()) {
                pipeline.add(new Document("$project", projDoc));
            }
        }
        return pipeline;
    }

    /**
     * Compiles a Morphia filter into a Mongo {@code $match} document.
     * Unsupported filter shapes fail closed; they are never silently dropped.
     */
    public Document compileMatch(Filter filter) {
        return toMatch(filter);
    }

    // ========================================================================
    // GOVERNED GROUP-BY / METRIC ROLLUP COMPILER
    // ========================================================================

    public enum AggregateOp {
        COUNT, COUNT_DISTINCT, SUM, AVG, MIN, MAX
    }

    public enum HavingOp {
        EQ, NE, GT, GTE, LT, LTE
    }

    public static record GroupDimension(String field, String alias) {}

    public static record MeasureSpec(String alias, AggregateOp op, String field) {}

    public static record HavingSpec(String alias, HavingOp op, Object value) {}

    public static record GroupSortField(String alias, boolean asc) {}

    public static record GroupAggregateSpec(
            Filter rootFilter,
            List<GroupDimension> groupBy,
            List<MeasureSpec> measures,
            List<HavingSpec> having,
            List<GroupSortField> sort,
            Integer limit,
            Integer skip) {}

    private static final Pattern SAFE_FIELD_PATH =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");
    private static final Pattern SAFE_SIMPLE_ALIAS =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final java.util.Set<String> FORBIDDEN_SEGMENTS =
            java.util.Set.of("__proto__", "constructor", "prototype");

    public static final int MAX_GROUP_BY = 10;
    public static final int MAX_MEASURES = 20;
    public static final int MAX_HAVING = 20;

    public static void requireSafeFieldPath(String path, String label) {
        if (path == null || path.isBlank() || !SAFE_FIELD_PATH.matcher(path).matches()) {
            throw new IllegalArgumentException("Invalid or unsafe " + label + " path: '" + path + "'");
        }
        for (String seg : path.split("\\.")) {
            if (FORBIDDEN_SEGMENTS.contains(seg)) {
                throw new IllegalArgumentException("Forbidden identifier segment in " + label + ": '" + path + "'");
            }
        }
    }

    public static void requireSafeOutputAlias(String alias, String label) {
        if (alias == null || alias.isBlank()) {
            throw new IllegalArgumentException("Missing " + label + " alias");
        }
        if (alias.startsWith("__")) {
            throw new IllegalArgumentException("Reserved prefix '__' in " + label + " alias: '" + alias + "'");
        }
        // Allow dotted output alias only when every segment is safe (for pass-through groupBy paths)
        if (!SAFE_FIELD_PATH.matcher(alias).matches()) {
            throw new IllegalArgumentException("Invalid or unsafe " + label + " alias: '" + alias + "'");
        }
        for (String seg : alias.split("\\.")) {
            if (FORBIDDEN_SEGMENTS.contains(seg)) {
                throw new IllegalArgumentException("Forbidden identifier segment in " + label + ": '" + alias + "'");
            }
        }
    }

    /**
     * Extracts all field paths referenced by a Morphia {@link Filter} (both raw property path and
     * datastore-mapped BSON path when a datastore is bound) so callers can enforce field exclusions.
     */
    public java.util.Set<String> extractReferencedFields(Filter filter) {
        java.util.Set<String> fields = new java.util.LinkedHashSet<>();
        collectFields(filter, fields);
        return fields;
    }

    private void collectFields(Filter filter, java.util.Set<String> out) {
        if (filter == null) {
            return;
        }
        if (filter instanceof LogicalFilter logical) {
            for (Filter child : logical.filters()) {
                collectFields(child, out);
            }
            return;
        }
        String raw = filter.getField();
        if (raw != null && !raw.isBlank()) {
            out.add(raw);
        }
        if (datastore != null) {
            String mapped = filter.path(datastore.getMapper());
            if (mapped != null && !mapped.isBlank()) {
                out.add(mapped);
            }
        }
    }

    /**
     * Compiles a governed {@code $match -> $group -> $project -> $match(having) -> $sort -> $skip -> $limit}
     * pipeline. Dotted output aliases in {@code groupBy} are carried through internal flat stage keys
     * {@code __out_gN} in Mongo stages and mapped back to their external alias via
     * {@link #remapOutputAliases(List, GroupAggregateSpec)}.
     */
    public List<Bson> compileGroupAggregate(GroupAggregateSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("GroupAggregateSpec is required");
        }
        List<GroupDimension> groups = spec.groupBy() == null ? List.of() : spec.groupBy();
        List<MeasureSpec> measures = spec.measures() == null ? List.of() : spec.measures();
        List<HavingSpec> havings = spec.having() == null ? List.of() : spec.having();
        List<GroupSortField> sorts = spec.sort() == null ? List.of() : spec.sort();

        if (groups.size() > MAX_GROUP_BY) {
            throw new IllegalArgumentException("groupBy exceeds maximum of " + MAX_GROUP_BY + " dimensions");
        }
        if (measures.isEmpty() || measures.size() > MAX_MEASURES) {
            throw new IllegalArgumentException("measures must contain between 1 and " + MAX_MEASURES + " entries");
        }
        if (havings.size() > MAX_HAVING) {
            throw new IllegalArgumentException("having exceeds maximum of " + MAX_HAVING + " predicates");
        }

        // Map external alias -> internal Mongo post-$project key (identical unless external alias contains '.')
        java.util.Map<String, String> aliasToStageKey = new java.util.LinkedHashMap<>();
        java.util.Set<String> seenGroupFields = new java.util.HashSet<>();

        for (int i = 0; i < groups.size(); i++) {
            GroupDimension g = groups.get(i);
            if (g == null) {
                throw new IllegalArgumentException("groupBy entry cannot be null");
            }
            requireSafeFieldPath(g.field(), "groupBy");
            String alias = (g.alias() == null || g.alias().isBlank()) ? g.field() : g.alias();
            requireSafeOutputAlias(alias, "groupBy");
            if (!seenGroupFields.add(g.field())) {
                throw new IllegalArgumentException("Duplicate groupBy field: '" + g.field() + "'");
            }
            if (aliasToStageKey.containsKey(alias)) {
                throw new IllegalArgumentException("Duplicate output alias: '" + alias + "'");
            }
            String stageKey = alias.contains(".") ? "__out_g" + i : alias;
            aliasToStageKey.put(alias, stageKey);
        }

        for (MeasureSpec m : measures) {
            if (m == null || m.op() == null) {
                throw new IllegalArgumentException("Each measure requires an alias and op");
            }
            if (m.alias() == null || !SAFE_SIMPLE_ALIAS.matcher(m.alias()).matches()
                    || m.alias().startsWith("__") || FORBIDDEN_SEGMENTS.contains(m.alias())) {
                throw new IllegalArgumentException("Invalid or unsafe measure alias: '" + m.alias() + "'");
            }
            if (aliasToStageKey.containsKey(m.alias())) {
                throw new IllegalArgumentException("Duplicate output alias: '" + m.alias() + "'");
            }
            if (m.op() == AggregateOp.COUNT) {
                if (m.field() != null && !m.field().isBlank()) {
                    requireSafeFieldPath(m.field(), "measure field");
                }
            } else {
                if (m.field() == null || m.field().isBlank()) {
                    throw new IllegalArgumentException("Measure '" + m.alias() + "' (" + m.op() + ") requires a field");
                }
                requireSafeFieldPath(m.field(), "measure field");
            }
            aliasToStageKey.put(m.alias(), m.alias());
        }

        List<Bson> pipeline = new ArrayList<>();

        // 1) Pre-aggregation governed $match (user filter AND row security filter)
        Document match = toMatch(spec.rootFilter());
        if (match != null && !match.isEmpty()) {
            pipeline.add(new Document("$match", match));
        }

        // 2) $group stage
        Object groupId;
        if (groups.isEmpty()) {
            groupId = null;
        } else {
            Document idDoc = new Document();
            for (int i = 0; i < groups.size(); i++) {
                idDoc.append("__g" + i, "$" + groups.get(i).field());
            }
            groupId = idDoc;
        }

        Document groupDoc = new Document("_id", groupId);
        for (MeasureSpec m : measures) {
            String alias = m.alias();
            switch (m.op()) {
                case COUNT -> {
                    if (m.field() == null || m.field().isBlank()) {
                        groupDoc.append(alias, new Document("$sum", 1));
                    } else {
                        String ref = "$" + m.field();
                        groupDoc.append(alias, new Document("$sum", new Document("$cond", java.util.Arrays.asList(
                                new Document("$ne", java.util.Arrays.asList(
                                        new Document("$ifNull", java.util.Arrays.asList(ref, null)), null)),
                                1,
                                0))));
                    }
                }
                case COUNT_DISTINCT -> groupDoc.append("__cd_" + alias, new Document("$addToSet", "$" + m.field()));
                case SUM -> {
                    String ref = "$" + m.field();
                    groupDoc.append("__sum_" + alias, new Document("$sum", ref));
                    groupDoc.append("__nn_" + alias, new Document("$sum", new Document("$cond", java.util.Arrays.asList(
                            new Document("$ne", java.util.Arrays.asList(
                                    new Document("$ifNull", java.util.Arrays.asList(ref, null)), null)),
                            1,
                            0))));
                }
                case AVG -> groupDoc.append(alias, new Document("$avg", "$" + m.field()));
                case MIN -> groupDoc.append(alias, new Document("$min", "$" + m.field()));
                case MAX -> groupDoc.append(alias, new Document("$max", "$" + m.field()));
            }
        }
        pipeline.add(new Document("$group", groupDoc));

        // 3) $project to flatten _id dimensions and finalize COUNT_DISTINCT / null-safe SUM
        Document projectDoc = new Document("_id", 0);
        for (int i = 0; i < groups.size(); i++) {
            GroupDimension g = groups.get(i);
            String alias = (g.alias() == null || g.alias().isBlank()) ? g.field() : g.alias();
            projectDoc.append(aliasToStageKey.get(alias), "$_id.__g" + i);
        }
        for (MeasureSpec m : measures) {
            String alias = m.alias();
            if (m.op() == AggregateOp.COUNT_DISTINCT) {
                projectDoc.append(alias, new Document("$size", new Document("$filter", new Document()
                        .append("input", "$__cd_" + alias)
                        .append("as", "v")
                        .append("cond", new Document("$ne", java.util.Arrays.asList("$$v", null))))));
            } else if (m.op() == AggregateOp.SUM) {
                projectDoc.append(alias, new Document("$cond", java.util.Arrays.asList(
                        new Document("$gt", List.of("$__nn_" + alias, 0)),
                        "$__sum_" + alias,
                        null)));
            } else {
                projectDoc.append(alias, "$" + alias);
            }
        }
        pipeline.add(new Document("$project", projectDoc));

        // 4) Optional post-group HAVING ($match over declared aliases)
        if (!havings.isEmpty()) {
            List<Document> clauses = new ArrayList<>(havings.size());
            for (HavingSpec h : havings) {
                if (h == null || h.op() == null || h.alias() == null) {
                    throw new IllegalArgumentException("Each having predicate requires alias and op");
                }
                String stageKey = aliasToStageKey.get(h.alias());
                if (stageKey == null) {
                    throw new IllegalArgumentException("having references unknown alias: '" + h.alias() + "'");
                }
                String mongoOp = switch (h.op()) {
                    case EQ -> "$eq";
                    case NE -> "$ne";
                    case GT -> "$gt";
                    case GTE -> "$gte";
                    case LT -> "$lt";
                    case LTE -> "$lte";
                };
                clauses.add(new Document(stageKey, new Document(mongoOp, h.value())));
            }
            Document havingMatch = clauses.size() == 1 ? clauses.get(0) : new Document("$and", clauses);
            pipeline.add(new Document("$match", havingMatch));
        }

        // 5) Deterministic $sort (explicit sort terms followed by remaining groupBy stage keys ASC)
        Document sortDoc = new Document();
        for (GroupSortField s : sorts) {
            if (s == null || s.alias() == null) {
                throw new IllegalArgumentException("sort entry requires an alias");
            }
            String stageKey = aliasToStageKey.get(s.alias());
            if (stageKey == null) {
                throw new IllegalArgumentException("sort references unknown alias: '" + s.alias() + "'");
            }
            if (!sortDoc.containsKey(stageKey)) {
                sortDoc.append(stageKey, s.asc() ? 1 : -1);
            }
        }
        for (int i = 0; i < groups.size(); i++) {
            GroupDimension g = groups.get(i);
            String alias = (g.alias() == null || g.alias().isBlank()) ? g.field() : g.alias();
            String stageKey = aliasToStageKey.get(alias);
            if (!sortDoc.containsKey(stageKey)) {
                sortDoc.append(stageKey, 1);
            }
        }
        if (!sortDoc.isEmpty()) {
            pipeline.add(new Document("$sort", sortDoc));
        }

        // 6) $skip and $limit
        if (spec.skip() != null) {
            if (spec.skip() < 0) {
                throw new IllegalArgumentException("skip must be >= 0");
            }
            if (spec.skip() > 0) {
                pipeline.add(new Document("$skip", spec.skip()));
            }
        }
        if (spec.limit() != null) {
            if (spec.limit() <= 0) {
                throw new IllegalArgumentException("limit must be >= 1");
            }
            pipeline.add(new Document("$limit", spec.limit()));
        }

        return pipeline;
    }

    /**
     * Remaps any internal {@code __out_gN} keys (used when an output groupBy alias contains dots)
     * back to their external alias names, preserving insertion order.
     */
    public static List<java.util.Map<String, Object>> remapOutputAliases(
            List<Document> docs, GroupAggregateSpec spec) {
        List<GroupDimension> groups = spec.groupBy() == null ? List.of() : spec.groupBy();
        List<MeasureSpec> measures = spec.measures() == null ? List.of() : spec.measures();
        List<java.util.Map<String, Object>> out = new ArrayList<>(docs.size());
        for (Document doc : docs) {
            java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
            for (int i = 0; i < groups.size(); i++) {
                GroupDimension g = groups.get(i);
                String alias = (g.alias() == null || g.alias().isBlank()) ? g.field() : g.alias();
                String stageKey = alias.contains(".") ? "__out_g" + i : alias;
                row.put(alias, doc.get(stageKey));
            }
            for (MeasureSpec m : measures) {
                row.put(m.alias(), doc.get(m.alias()));
            }
            out.add(row);
        }
        return out;
    }

    private Document toMatch(Filter filter) {
        if (filter == null) return null;
        String name = filter.getName();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Morphia filter has no operator; aggregation denied");
        }
        if (filter instanceof LogicalFilter logical) {
            List<Document> children = logical.filters().stream().map(this::toMatch).toList();
            if (children.isEmpty()) {
                throw new IllegalArgumentException("Logical filter " + name + " has no operands");
            }
            return new Document(name, children);
        }

        String field = datastore == null ? filter.getField() : filter.path(datastore.getMapper());
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("Morphia filter " + name + " has no field; aggregation denied");
        }
        if (filter instanceof RegexFilter regex) {
            Pattern pattern = regex.pattern();
            if (pattern == null) {
                throw new IllegalArgumentException("Regex filter for " + field + " has no pattern");
            }
            Document expression = new Document("$regex", pattern.pattern());
            String options = regexOptions(pattern.flags());
            if (!options.isEmpty()) {
                expression.append("$options", options);
            }
            return new Document(field, filter.isNot() ? new Document("$not", expression) : expression);
        }

        Object value = datastore == null ? filter.getValue() : filter.getValue(datastore);
        Document expression;
        switch (name) {
            case "$eq":
                if (!filter.isNot()) {
                    return new Document(field, value);
                }
                expression = new Document("$eq", value);
                break;
            case "$ne", "$gt", "$gte", "$lt", "$lte", "$in", "$nin", "$exists", "$size", "$all":
                expression = new Document(name, value);
                break;
            default:
                throw new IllegalArgumentException(
                    "Unsupported Morphia filter operator '" + name + "' for aggregation; denied");
        }
        return new Document(field, filter.isNot() ? new Document("$not", expression) : expression);
    }

    private String regexOptions(int flags) {
        StringBuilder options = new StringBuilder();
        if ((flags & Pattern.CASE_INSENSITIVE) != 0) options.append('i');
        if ((flags & Pattern.MULTILINE) != 0) options.append('m');
        if ((flags & Pattern.DOTALL) != 0) options.append('s');
        if ((flags & Pattern.COMMENTS) != 0) options.append('x');
        return options.toString();
    }

    private static String tempAlias(String path) {
        return "__exp_" + stripArrayMarkers(path).replace('.', '_');
    }

    private static String stripArrayMarkers(String path) {
        return path.replace("[*]", "");
    }

    private static String firstSegment(String path) {
        String p = stripArrayMarkers(path);
        int i = p.indexOf('.');
        return i < 0 ? p : p.substring(0, i);
    }

    private static String lastSegment(String path) {
        String p = stripArrayMarkers(path);
        int i = p.lastIndexOf('.');
        return i < 0 ? p : p.substring(i + 1);
    }
}
