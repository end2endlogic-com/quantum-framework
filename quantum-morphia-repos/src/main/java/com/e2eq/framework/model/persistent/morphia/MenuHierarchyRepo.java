package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.general.MenuHierarchyModel;
import com.e2eq.framework.model.general.MenuItemModel;
import com.e2eq.framework.model.general.MenuItemStaticDynamicList;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.security.runtime.PageIntentionEvaluator;
import jakarta.enterprise.context.ApplicationScoped;
import org.bson.types.ObjectId;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@ApplicationScoped
public class MenuHierarchyRepo extends HierarchicalRepo<
        MenuHierarchyModel,
        MenuItemModel,
        MenuItemStaticDynamicList,
        MenuItemRepo,
        MenuItemStaticDynamicListRepo
        > {

   /**
    * @deprecated Prefer {@link #getFilteredMenu(String, PrincipalContext, Collection, Collection)}
    *             so menu filtering derives from Quantum policies and {@link PageIntention}s
    *             instead of raw {@code allowedIdentities} lists.
    */
   @Deprecated
   public MenuHierarchyModel getFilteredMenu(String rootId, List<String> identities) {
      Objects.requireNonNull(rootId, "rootId must not be null");

      MenuHierarchyModel root = findById(rootId).orElse(null);
      if (root == null) return null;

      return filterHierarchy(root, identities);
   }

   /**
    * Policy-aware menu filtering backed by {@link PageIntentionEvaluator} and Quantum's
    * {@code RuleContext}. Evaluates each node's {@link MenuItemModel} in precedence order:
    * <ol>
    *   <li>{@code pageIntentionId} — fails closed if the referenced page is unknown or denied.</li>
    *   <li>{@code requiredPermission} — evaluated via {@code PageIntentionEvaluator} under
    *       {@code ANY_ACCESSIBLE_DOMAIN} (at least 1 accessible DataDomain).</li>
    *   <li>Legacy {@code allowedIdentities} — retained for backward compatibility during migration.</li>
    *   <li>Folder/group nodes with no own permission — kept only if at least one child survives.</li>
    * </ol>
    */
   public MenuHierarchyModel getFilteredMenu(
           String rootId,
           PrincipalContext principalContext,
           Collection<PageIntention> registeredPages,
           Collection<DataDomain> candidateDataDomains) {
      Objects.requireNonNull(rootId, "rootId must not be null");
      Objects.requireNonNull(principalContext, "principalContext must not be null");

      MenuHierarchyModel root = findById(rootId).orElse(null);
      if (root == null) return null;

      Map<String, Boolean> pageAccessById = evaluatePagesById(principalContext, registeredPages, candidateDataDomains);
      Set<String> legacyIdentities = principalIdentities(principalContext);
      return filterHierarchyByPolicy(root, principalContext, pageAccessById, candidateDataDomains, legacyIdentities);
   }

   Map<String, Boolean> evaluatePagesById(
           PrincipalContext principalContext,
           Collection<PageIntention> registeredPages,
           Collection<DataDomain> candidateDataDomains) {
      Map<String, Boolean> out = new HashMap<>();
      if (registeredPages == null || registeredPages.isEmpty() || ruleContext == null) {
         return out;
      }
      List<PageIntentionEvaluator.PageEvaluationResult> results = PageIntentionEvaluator.evaluateAll(
              ruleContext, principalContext, registeredPages, candidateDataDomains, false);
      for (PageIntentionEvaluator.PageEvaluationResult res : results) {
         if (res.pageId() != null) {
            out.put(res.pageId().trim().toLowerCase(Locale.ROOT), res.accessible());
         }
      }
      return out;
   }

   boolean isMenuItemAllowed(
           MenuItemModel menuItem,
           PrincipalContext principalContext,
           Map<String, Boolean> pageAccessById,
           Collection<DataDomain> candidateDataDomains,
           Set<String> legacyIdentities) {
      if (menuItem == null) {
         return true;
      }
      if (menuItem.getPageIntentionId() != null && !menuItem.getPageIntentionId().isBlank()) {
         String key = menuItem.getPageIntentionId().trim().toLowerCase(Locale.ROOT);
         return Boolean.TRUE.equals(pageAccessById.get(key)); // fail closed if unknown
      }
      if (menuItem.getRequiredPermission() != null) {
         if (ruleContext == null) {
            return false;
         }
         PageIntention inline = PageIntention.builder(
                         menuItem.getRefName() != null ? menuItem.getRefName() : "menu-item",
                         "/menu")
                 .entry(menuItem.getRequiredPermission())
                 .build();
         return PageIntentionEvaluator.evaluate(
                 ruleContext, principalContext, inline, candidateDataDomains, false).accessible();
      }
      if (menuItem.getAllowedIdentities() != null && !menuItem.getAllowedIdentities().isEmpty()) {
         return !Collections.disjoint(menuItem.getAllowedIdentities(), legacyIdentities);
      }
      return true;
   }

   private MenuHierarchyModel filterHierarchyByPolicy(
           MenuHierarchyModel node,
           PrincipalContext principalContext,
           Map<String, Boolean> pageAccessById,
           Collection<DataDomain> candidateDataDomains,
           Set<String> legacyIdentities) {
      if (node == null) {
         return null;
      }
      MenuItemModel menuItem = getMenuItemFromHierarchy(node);
      if (!isMenuItemAllowed(menuItem, principalContext, pageAccessById, candidateDataDomains, legacyIdentities)) {
         return null;
      }

      boolean hasDeclaredChildren = node.getDescendants() != null && !node.getDescendants().isEmpty();
      List<ObjectId> filteredDescendantIds = new ArrayList<>();
      if (hasDeclaredChildren) {
         List<MenuHierarchyModel> children = loadChildren(node.getDescendants());
         for (MenuHierarchyModel child : children) {
            MenuHierarchyModel filteredChild = filterHierarchyByPolicy(
                    child, principalContext, pageAccessById, candidateDataDomains, legacyIdentities);
            if (filteredChild != null) {
               filteredDescendantIds.add(filteredChild.getId());
            }
         }
         // Prune ungated folder/group nodes when none of their children are accessible.
         boolean isUngatedFolder = menuItem == null
                 || ((menuItem.getPageIntentionId() == null || menuItem.getPageIntentionId().isBlank())
                 && menuItem.getRequiredPermission() == null
                 && (menuItem.getAllowedIdentities() == null || menuItem.getAllowedIdentities().isEmpty()));
         if (isUngatedFolder && filteredDescendantIds.isEmpty()) {
            return null;
         }
      }

      MenuHierarchyModel filteredNode = new MenuHierarchyModel();
      filteredNode.setId(node.getId());
      filteredNode.setDisplayName(node.getDisplayName());
      filteredNode.setStaticDynamicList(node.getStaticDynamicList());
      filteredNode.setParent(node.getParent());
      if (hasDeclaredChildren) {
         filteredNode.setDescendants(filteredDescendantIds);
      }
      return filteredNode;
   }

   protected List<MenuHierarchyModel> loadChildren(List<ObjectId> childIds) {
      return morphiaDataStoreWrapper.getDataStore(getSecurityContextRealmId()).find(MenuHierarchyModel.class)
              .filter(dev.morphia.query.filters.Filters.in("_id", childIds))
              .iterator().toList();
   }

   private static Set<String> principalIdentities(PrincipalContext pc) {
      Set<String> ids = new LinkedHashSet<>();
      if (pc.getUserId() != null && !pc.getUserId().isBlank()) {
         ids.add(pc.getUserId());
      }
      if (pc.getRoles() != null) {
         ids.addAll(Arrays.asList(pc.getRoles()));
      }
      return ids;
   }

   private MenuHierarchyModel filterHierarchy(MenuHierarchyModel node, List<String> identities) {
      if (node == null) {
         return null;
      }

      MenuItemModel menuItem = getMenuItemFromHierarchy(node);
      if (menuItem != null && !menuItem.getAllowedIdentities().isEmpty() && Collections.disjoint(menuItem.getAllowedIdentities(), identities)) {
         return null;
      }

      MenuHierarchyModel filteredNode = new MenuHierarchyModel();
      filteredNode.setId(node.getId());
      filteredNode.setDisplayName(node.getDisplayName());
      filteredNode.setStaticDynamicList(node.getStaticDynamicList());
      filteredNode.setParent(node.getParent());

      if (node.getDescendants() != null && !node.getDescendants().isEmpty()) {
         List<MenuHierarchyModel> children = loadChildren(node.getDescendants());
         List<ObjectId> filteredDescendantIds = new ArrayList<>();
         for (MenuHierarchyModel child : children) {
            MenuHierarchyModel filteredChild = filterHierarchy(child, identities);
            if (filteredChild != null) {
               filteredDescendantIds.add(filteredChild.getId());
            }
         }
         filteredNode.setDescendants(filteredDescendantIds);
      }

      return filteredNode;
   }

   private MenuItemModel getMenuItemFromHierarchy(MenuHierarchyModel hierarchyNode) {
      if (hierarchyNode != null && hierarchyNode.getStaticDynamicList() != null &&
             !hierarchyNode.getStaticDynamicList().getItems().isEmpty()) {
         return hierarchyNode.getStaticDynamicList().getItems().get(0);
      }
      return null;
   }
}
