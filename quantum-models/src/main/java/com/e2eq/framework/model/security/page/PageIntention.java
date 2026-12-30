package com.e2eq.framework.model.security.page;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * First-class UI / Page permission contract mapping a page, route, and its controls to Quantum's
 * {@code (area, functionalDomain, action)} + {@code DataDomain} security model.
 *
 * <p>Explicitly separates two levels that differ under mixed-{@code DataDomain} collections:
 * <ul>
 *   <li><strong>Page / Navigation entry ({@link DataDomainMode#ANY_ACCESSIBLE_DOMAIN} by default):</strong>
 *       answers <em>"Does the user have permission on at least one accessible DataDomain?"</em>
 *       so mixed-domain list/browse pages stay reachable when the user can see rows in a shared
 *       or secondary DataDomain even if their own default DataDomain is denied.</li>
 *   <li><strong>Per-row controls ({@link #rowAffordances}):</strong> because a collection query
 *       may return rows from mixed DataDomains where the user has different permissions per row,
 *       row-level buttons bind to the server-populated {@code row.actionList} ({@code UIActionList})
 *       computed by {@code repo.fillUIActions(collection)}—while page-level evaluation tells the
 *       UI whether the action column could ever apply on at least one DataDomain.</li>
 * </ul>
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class PageIntention {

    public enum ContextScope {
        ANY,
        SYSTEM,
        APPLICATION,
        TENANT
    }

    /**
     * How {@code DataDomain} is evaluated for page entry and page-level affordances.
     */
    public enum DataDomainMode {
        /**
         * Page is reachable if the principal is allowed on <strong>at least 1</strong>
         * DataDomain (active {@code PrincipalContext.dataDomain}, any candidate DataDomain, or
         * any DataDomain scope present in the identity's {@code RuleIndexSnapshot}).
         * Default for list, queue, dashboard, and mixed-DataDomain collection pages.
         */
        ANY_ACCESSIBLE_DOMAIN,
        /**
         * Page is reachable only if the principal is allowed in their currently active
         * {@code PrincipalContext.dataDomain} (e.g., create-in-active-tenant or settings forms).
         */
        ACTIVE_DATA_DOMAIN
    }

    private String id;
    private String route;
    private String displayName;
    private String description;
    private String menuGroup;
    private String icon;
    private ContextScope contextScope = ContextScope.ANY;
    private DataDomainMode dataDomainMode = DataDomainMode.ANY_ACCESSIBLE_DOMAIN;
    private PermissionExpr entry;
    /** Page-level controls (header buttons, tabs, drawers) evaluated at page/DataDomain scope. */
    private Map<String, PermissionExpr> affordances = new LinkedHashMap<>();
    /**
     * Row-level controls inside mixed-DataDomain collections: maps affordance name -> UI action
     * name checked per row against {@code row.actionList} (populated by {@code repo.fillUIActions}).
     * If the same name is also in {@link #affordances}, page evaluation reports whether the user
     * has that permission on at least one DataDomain (e.g. whether to show the column at all).
     */
    private Map<String, String> rowAffordances = new LinkedHashMap<>();
    private List<String> tags = new ArrayList<>();

    public PageIntention() {
    }

    public static Builder builder(String id, String route) {
        return new Builder(id, route);
    }

    public List<PermissionExpr.ActionRef> allReferencedPermissions() {
        Set<PermissionExpr.ActionRef> refs = new LinkedHashSet<>();
        if (entry != null) {
            refs.addAll(entry.referencedActions());
        }
        if (affordances != null) {
            for (PermissionExpr expr : affordances.values()) {
                if (expr != null) {
                    refs.addAll(expr.referencedActions());
                }
            }
        }
        return List.copyOf(refs);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRoute() {
        return route;
    }

    public void setRoute(String route) {
        this.route = route;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getMenuGroup() {
        return menuGroup;
    }

    public void setMenuGroup(String menuGroup) {
        this.menuGroup = menuGroup;
    }

    public String getIcon() {
        return icon;
    }

    public void setIcon(String icon) {
        this.icon = icon;
    }

    public ContextScope getContextScope() {
        return contextScope == null ? ContextScope.ANY : contextScope;
    }

    public void setContextScope(ContextScope contextScope) {
        this.contextScope = contextScope == null ? ContextScope.ANY : contextScope;
    }

    public DataDomainMode getDataDomainMode() {
        return dataDomainMode == null ? DataDomainMode.ANY_ACCESSIBLE_DOMAIN : dataDomainMode;
    }

    public void setDataDomainMode(DataDomainMode dataDomainMode) {
        this.dataDomainMode = dataDomainMode == null ? DataDomainMode.ANY_ACCESSIBLE_DOMAIN : dataDomainMode;
    }

    public PermissionExpr getEntry() {
        return entry;
    }

    public void setEntry(PermissionExpr entry) {
        this.entry = entry;
    }

    public Map<String, PermissionExpr> getAffordances() {
        return affordances == null ? Map.of() : Collections.unmodifiableMap(affordances);
    }

    public void setAffordances(Map<String, PermissionExpr> affordances) {
        this.affordances = affordances == null ? new LinkedHashMap<>() : new LinkedHashMap<>(affordances);
    }

    public Map<String, String> getRowAffordances() {
        return rowAffordances == null ? Map.of() : Collections.unmodifiableMap(rowAffordances);
    }

    public void setRowAffordances(Map<String, String> rowAffordances) {
        this.rowAffordances = rowAffordances == null ? new LinkedHashMap<>() : new LinkedHashMap<>(rowAffordances);
    }

    public List<String> getTags() {
        return tags == null ? List.of() : Collections.unmodifiableList(tags);
    }

    public void setTags(List<String> tags) {
        this.tags = tags == null ? new ArrayList<>() : new ArrayList<>(tags);
    }

    public static final class Builder {
        private final PageIntention page = new PageIntention();

        private Builder(String id, String route) {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("PageIntention id is required");
            }
            if (route == null || route.isBlank()) {
                throw new IllegalArgumentException("PageIntention route is required");
            }
            page.id = id.trim();
            page.route = route.trim();
            page.displayName = id.trim();
        }

        public Builder displayName(String displayName) {
            page.displayName = displayName;
            return this;
        }

        public Builder description(String description) {
            page.description = description;
            return this;
        }

        public Builder menuGroup(String menuGroup) {
            page.menuGroup = menuGroup;
            return this;
        }

        public Builder icon(String icon) {
            page.icon = icon;
            return this;
        }

        public Builder contextScope(ContextScope scope) {
            page.contextScope = scope == null ? ContextScope.ANY : scope;
            return this;
        }

        public Builder dataDomainMode(DataDomainMode mode) {
            page.dataDomainMode = mode == null ? DataDomainMode.ANY_ACCESSIBLE_DOMAIN : mode;
            return this;
        }

        public Builder entry(PermissionExpr entry) {
            page.entry = Objects.requireNonNull(entry, "entry");
            return this;
        }

        public Builder entry(String triple) {
            page.entry = PermissionExpr.parse(triple);
            return this;
        }

        public Builder affordance(String name, PermissionExpr expr) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("affordance name is required");
            }
            page.affordances.put(name.trim(), Objects.requireNonNull(expr, "expr"));
            return this;
        }

        public Builder affordance(String name, String triple) {
            return affordance(name, PermissionExpr.parse(triple));
        }

        /**
         * Declares a row-level affordance in a mixed-DataDomain collection.
         * Links {@code name} both to its backend permission (for column/capability presence check)
         * and to the {@code row.actionList} action name emitted by {@code repo.fillUIActions}.
         */
        public Builder rowAffordance(String name, String permissionTriple, String rowActionName) {
            affordance(name, permissionTriple);
            if (rowActionName != null && !rowActionName.isBlank()) {
                page.rowAffordances.put(name.trim(), rowActionName.trim());
            }
            return this;
        }

        public Builder tag(String tag) {
            if (tag != null && !tag.isBlank()) {
                page.tags.add(tag.trim());
            }
            return this;
        }

        public PageIntention build() {
            if (page.entry == null) {
                throw new IllegalStateException("PageIntention '" + page.id + "' requires an entry PermissionExpr");
            }
            return page;
        }
    }
}
