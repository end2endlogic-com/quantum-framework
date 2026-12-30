package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.general.MenuHierarchyModel;
import com.e2eq.framework.model.general.MenuItemModel;
import com.e2eq.framework.model.general.MenuItemStaticDynamicList;
import com.e2eq.framework.model.security.intent.PolicyIntent;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.security.page.PermissionExpr;
import com.e2eq.framework.security.runtime.PolicyTestHarness;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class MenuHierarchyPolicyFilterTest {

    @Test
    void filtersMenuTreeByPageIntentionAndPrunesEmptyFolders() {
        PageIntention ordersPage = PageIntention.builder("orders.review", "/orders/review")
                .entry("sales/order/LIST")
                .build();
        PageIntention adminPage = PageIntention.builder("admin.settings", "/admin/settings")
                .entry("system/settings/UPDATE")
                .build();

        PolicyIntent intent = new PolicyIntent();
        intent.setPrincipalId("reviewer");
        PolicyIntent.Grant grant = new PolicyIntent.Grant();
        grant.setPages(List.of("orders.review:entry"));
        intent.setGrants(List.of(grant));

        PolicyTestHarness harness = PolicyTestHarness.create()
                .withPages(List.of(ordersPage, adminPage))
                .withIntent(intent);

        MenuHierarchyModel allowedLeaf = menuNode("Orders Review", itemWithPage("orders.review"));
        MenuHierarchyModel deniedLeaf = menuNode("Admin Settings", itemWithPage("admin.settings"));
        MenuHierarchyModel unknownPageLeaf = menuNode("Unknown Page", itemWithPage("does.not.exist"));
        MenuHierarchyModel inlineAllowedLeaf = menuNode("Inline Direct", itemWithExpr("sales/order/LIST"));

        MenuHierarchyModel emptyAdminFolder = menuNode("Admin Folder", new MenuItemModel());
        emptyAdminFolder.setDescendants(List.of(deniedLeaf.getId(), unknownPageLeaf.getId()));

        MenuHierarchyModel root = menuNode("Root", new MenuItemModel());
        root.setDescendants(List.of(allowedLeaf.getId(), inlineAllowedLeaf.getId(), emptyAdminFolder.getId()));

        Map<ObjectId, MenuHierarchyModel> store = new LinkedHashMap<>();
        for (MenuHierarchyModel m : List.of(root, allowedLeaf, deniedLeaf, unknownPageLeaf, inlineAllowedLeaf, emptyAdminFolder)) {
            store.put(m.getId(), m);
        }

        MenuHierarchyRepo repo = new MenuHierarchyRepo() {
            @Override
            public Optional<MenuHierarchyModel> findById(String id) {
                return Optional.ofNullable(store.get(new ObjectId(id)));
            }

            @Override
            protected List<MenuHierarchyModel> loadChildren(List<ObjectId> childIds) {
                return childIds.stream().map(store::get).filter(java.util.Objects::nonNull).toList();
            }
        };
        repo.ruleContext = harness.ruleContext();

        MenuHierarchyModel filtered = repo.getFilteredMenu(
                root.getId().toHexString(),
                harness.asRole("reviewer").inTenant("acme").principalContext(),
                List.of(ordersPage, adminPage),
                List.of());

        assertNotNull(filtered);
        // Only allowedLeaf and inlineAllowedLeaf survive; emptyAdminFolder is pruned automatically!
        assertEquals(List.of(allowedLeaf.getId(), inlineAllowedLeaf.getId()), filtered.getDescendants());

        // Role with no permissions sees nothing (root pruned too!)
        MenuHierarchyModel noneFiltered = repo.getFilteredMenu(
                root.getId().toHexString(),
                harness.asRole("guest").inTenant("acme").principalContext(),
                List.of(ordersPage, adminPage),
                List.of());
        assertNull(noneFiltered);
    }

    private static MenuItemModel itemWithPage(String pageId) {
        MenuItemModel item = new MenuItemModel();
        item.setPageIntentionId(pageId);
        return item;
    }

    private static MenuItemModel itemWithExpr(String triple) {
        MenuItemModel item = new MenuItemModel();
        item.setRequiredPermission(PermissionExpr.parse(triple));
        return item;
    }

    private static MenuHierarchyModel menuNode(String name, MenuItemModel item) {
        MenuHierarchyModel node = new MenuHierarchyModel();
        node.setId(new ObjectId());
        node.setDisplayName(name);
        MenuItemStaticDynamicList list = new MenuItemStaticDynamicList();
        list.setItems(List.of(item));
        node.setStaticDynamicList(list);
        return node;
    }
}
