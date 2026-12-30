package com.e2eq.framework.model.security.page;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Boolean permission requirement expression over Quantum {@code (area, functionalDomain, action)} triples.
 *
 * <p>JSON forms supported symmetrically by Java Jackson and {@code acl-client.js}:
 * <ul>
 *   <li>String shorthand: {@code "sales/order/LIST"}</li>
 *   <li>Leaf object: {@code {"area":"sales","functionalDomain":"order","action":"LIST"}} (also accepts {@code "domain"} alias)</li>
 *   <li>Conjunction: {@code {"allOf":[ ... ]}}</li>
 *   <li>Disjunction: {@code {"anyOf":[ ... ]}}</li>
 * </ul>
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class PermissionExpr {

    @RegisterForReflection
    public record ActionRef(String area, String functionalDomain, String action) {
        public ActionRef {
            area = normalize(area, "area");
            functionalDomain = normalize(functionalDomain, "functionalDomain");
            action = normalize(action, "action");
        }

        public String key() {
            return area.toLowerCase(Locale.ROOT) + "/"
                    + functionalDomain.toLowerCase(Locale.ROOT) + "/"
                    + action.toLowerCase(Locale.ROOT);
        }

        public String canonicalString() {
            return area + "/" + functionalDomain + "/" + action;
        }

        public static ActionRef parse(String triple) {
            if (triple == null || triple.isBlank()) {
                throw new IllegalArgumentException("Permission triple must not be blank");
            }
            String[] parts = triple.trim().split("/");
            if (parts.length != 3) {
                throw new IllegalArgumentException(
                        "Permission triple must have form 'area/functionalDomain/action', got: " + triple);
            }
            return new ActionRef(parts[0], parts[1], parts[2]);
        }

        private static String normalize(String value, String field) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(field + " must not be blank");
            }
            return value.trim();
        }
    }

    private String area;

    @JsonAlias("domain")
    private String functionalDomain;

    private String action;
    private List<PermissionExpr> allOf;
    private List<PermissionExpr> anyOf;

    public PermissionExpr() {
    }

    /** Allows concise JSON string shorthand: {@code "billing/invoice/LIST"}. */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static PermissionExpr fromString(String triple) {
        return parse(triple);
    }

    /** Standard JSON object creator supporting leaf objects, {@code allOf}, and {@code anyOf}. */
    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    public static PermissionExpr fromProperties(
            @JsonProperty("area") String area,
            @JsonProperty("functionalDomain") @JsonAlias("domain") String functionalDomain,
            @JsonProperty("action") String action,
            @JsonProperty("allOf") List<PermissionExpr> allOf,
            @JsonProperty("anyOf") List<PermissionExpr> anyOf) {
        PermissionExpr expr = new PermissionExpr();
        expr.area = area;
        expr.functionalDomain = functionalDomain;
        expr.action = action;
        expr.allOf = allOf == null ? null : new ArrayList<>(allOf);
        expr.anyOf = anyOf == null ? null : new ArrayList<>(anyOf);
        return expr;
    }

    public static PermissionExpr action(String area, String functionalDomain, String action) {
        ActionRef ref = new ActionRef(area, functionalDomain, action);
        PermissionExpr expr = new PermissionExpr();
        expr.area = ref.area();
        expr.functionalDomain = ref.functionalDomain();
        expr.action = ref.action();
        return expr;
    }

    public static PermissionExpr parse(String triple) {
        ActionRef ref = ActionRef.parse(triple);
        return action(ref.area(), ref.functionalDomain(), ref.action());
    }

    public static PermissionExpr allOf(PermissionExpr... children) {
        return allOf(children == null ? List.of() : List.of(children));
    }

    public static PermissionExpr allOf(List<PermissionExpr> children) {
        if (children == null || children.isEmpty()) {
            throw new IllegalArgumentException("allOf requires at least one child expression");
        }
        PermissionExpr expr = new PermissionExpr();
        expr.allOf = new ArrayList<>(children);
        return expr;
    }

    public static PermissionExpr anyOf(PermissionExpr... children) {
        return anyOf(children == null ? List.of() : List.of(children));
    }

    public static PermissionExpr anyOf(List<PermissionExpr> children) {
        if (children == null || children.isEmpty()) {
            throw new IllegalArgumentException("anyOf requires at least one child expression");
        }
        PermissionExpr expr = new PermissionExpr();
        expr.anyOf = new ArrayList<>(children);
        return expr;
    }

    public boolean isLeaf() {
        return area != null && functionalDomain != null && action != null
                && (allOf == null || allOf.isEmpty())
                && (anyOf == null || anyOf.isEmpty());
    }

    public ActionRef toActionRef() {
        if (!isLeaf()) {
            throw new IllegalStateException("Expression is not a leaf action");
        }
        return new ActionRef(area, functionalDomain, action);
    }

    public boolean evaluate(Predicate<ActionRef> allowCheck) {
        Objects.requireNonNull(allowCheck, "allowCheck");
        if (allOf != null && !allOf.isEmpty()) {
            for (PermissionExpr child : allOf) {
                if (child == null || !child.evaluate(allowCheck)) {
                    return false;
                }
            }
            return true;
        }
        if (anyOf != null && !anyOf.isEmpty()) {
            for (PermissionExpr child : anyOf) {
                if (child != null && child.evaluate(allowCheck)) {
                    return true;
                }
            }
            return false;
        }
        if (isLeaf()) {
            return allowCheck.test(toActionRef());
        }
        return false;
    }

    public List<ActionRef> missingFor(Predicate<ActionRef> allowCheck) {
        Objects.requireNonNull(allowCheck, "allowCheck");
        if (evaluate(allowCheck)) {
            return List.of();
        }
        Set<ActionRef> missing = new LinkedHashSet<>();
        collectMissing(allowCheck, missing);
        return List.copyOf(missing);
    }

    private void collectMissing(Predicate<ActionRef> allowCheck, Set<ActionRef> out) {
        if (allOf != null && !allOf.isEmpty()) {
            for (PermissionExpr child : allOf) {
                if (child != null && !child.evaluate(allowCheck)) {
                    child.collectMissing(allowCheck, out);
                }
            }
            return;
        }
        if (anyOf != null && !anyOf.isEmpty()) {
            if (!evaluate(allowCheck)) {
                for (PermissionExpr child : anyOf) {
                    if (child != null) {
                        child.collectMissing(allowCheck, out);
                    }
                }
            }
            return;
        }
        if (isLeaf()) {
            ActionRef ref = toActionRef();
            if (!allowCheck.test(ref)) {
                out.add(ref);
            }
        }
    }

    public List<ActionRef> referencedActions() {
        Set<ActionRef> refs = new LinkedHashSet<>();
        collectAll(refs);
        return List.copyOf(refs);
    }

    private void collectAll(Set<ActionRef> out) {
        if (allOf != null) {
            for (PermissionExpr child : allOf) {
                if (child != null) child.collectAll(out);
            }
        }
        if (anyOf != null) {
            for (PermissionExpr child : anyOf) {
                if (child != null) child.collectAll(out);
            }
        }
        if (isLeaf()) {
            out.add(toActionRef());
        }
    }

    public String getArea() {
        return area;
    }

    public void setArea(String area) {
        this.area = area;
    }

    public String getFunctionalDomain() {
        return functionalDomain;
    }

    public void setFunctionalDomain(String functionalDomain) {
        this.functionalDomain = functionalDomain;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public List<PermissionExpr> getAllOf() {
        return allOf == null ? null : Collections.unmodifiableList(allOf);
    }

    public void setAllOf(List<PermissionExpr> allOf) {
        this.allOf = allOf == null ? null : new ArrayList<>(allOf);
    }

    public List<PermissionExpr> getAnyOf() {
        return anyOf == null ? null : Collections.unmodifiableList(anyOf);
    }

    public void setAnyOf(List<PermissionExpr> anyOf) {
        this.anyOf = anyOf == null ? null : new ArrayList<>(anyOf);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PermissionExpr that)) return false;
        return Objects.equals(area, that.area)
                && Objects.equals(functionalDomain, that.functionalDomain)
                && Objects.equals(action, that.action)
                && Objects.equals(allOf, that.allOf)
                && Objects.equals(anyOf, that.anyOf);
    }

    @Override
    public int hashCode() {
        return Objects.hash(area, functionalDomain, action, allOf, anyOf);
    }
}
