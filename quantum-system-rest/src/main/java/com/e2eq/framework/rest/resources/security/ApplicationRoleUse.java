package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.model.security.Application;
import com.e2eq.framework.model.security.ApplicationRole;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The roles an application actually uses, gathered from the records that give or govern them rather
 * than from its declaration alone:
 * <ul>
 *   <li>{@code DECLARED}: the application's own {@code roles};</li>
 *   <li>{@code ASSIGNMENT}: the roles of active realm assignments that grant the application (an
 *       unaccepted invitation or a suspended membership gives none);</li>
 *   <li>{@code CREDENTIAL}: the flat credential roles of the people those assignments name;</li>
 *   <li>{@code POLICY}: role policies scoped to the application, or to every application, in a realm
 *       where it runs, plus the framework's default policies.</li>
 * </ul>
 * The wildcard {@code *} is never a role. Pure: the caller reads the records.
 */
final class ApplicationRoleUse {

   static final String WILDCARD = "*";

   enum Source { DECLARED, ASSIGNMENT, CREDENTIAL, POLICY }

   /** A policy that names a role, and whether it is the application's own or applies to every application. */
   @org.eclipse.microprofile.openapi.annotations.media.Schema(name = "ApplicationRolePolicy")
   public static class PolicyUse {
      public String refName;
      public String realm;
      /** APPLICATION when scoped to this application, ALL_APPLICATIONS when unscoped or {@code *}, DEFAULT for the framework's built-in policies. */
      public String scope;
      public int rules;
   }

   @org.eclipse.microprofile.openapi.annotations.media.Schema(name = "ApplicationRoleInUse")
   public static class RoleUse {
      public String name;
      public boolean declared;
      public Set<String> sources = new TreeSet<>();
      /** Distinct people holding the role through an assignment or their credential. */
      public int holders;
      public List<PolicyUse> policies = new ArrayList<>();
   }

   @org.eclipse.microprofile.openapi.annotations.media.Schema(name = "ApplicationRoleUse")
   public static class Response {
      public String applicationId;
      /** The realms whose assignments and policies were read. */
      public Set<String> realms = new TreeSet<>();
      public List<RoleUse> roles = new ArrayList<>();
   }

   private ApplicationRoleUse() {}

   /**
    * The assignments that hold today: active, or legacy rows with no status. An invitation not yet
    * accepted and a suspended membership give nobody a role.
    */
   static List<UserRealmRole> active(Collection<UserRealmRole> assignments) {
      List<UserRealmRole> active = new ArrayList<>();
      for (UserRealmRole assignment : assignments) {
         String status = assignment == null ? null : trim(assignment.getStatus());
         if (assignment != null && (status == null || UserRealmRole.STATUS_ACTIVE.equalsIgnoreCase(status))) {
            active.add(assignment);
         }
      }
      return active;
   }

   /**
    * The realms the application runs in: its declared tenancy realms and the realms of the assignments
    * granting it. Compared without case, as the rule engine matches a policy's realm.
    */
   static Set<String> realmsOf(Application application, Collection<UserRealmRole> grantingAssignments) {
      Set<String> realms = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
      if (application.getTenancy() != null && application.getTenancy().getRealms() != null) {
         application.getTenancy().getRealms().forEach(realm -> add(realms, realm));
      }
      grantingAssignments.forEach(assignment -> add(realms, assignment.getRealmRefName()));
      return realms;
   }

   /**
    * @param grantingAssignments active assignments that grant the application
    * @param credentialRoles flat credential roles by userId, for the people those assignments name
    * @param storedPolicies stored policies from every realm read (duplicates by realm and refName are ignored)
    * @param defaultPolicies the framework's built-in policies
    */
   static Response of(Application application, Collection<UserRealmRole> grantingAssignments,
                      Map<String, List<String>> credentialRoles, Collection<Policy> storedPolicies,
                      Collection<Policy> defaultPolicies) {
      String applicationId = application.getRefName();
      Response response = new Response();
      response.applicationId = applicationId;
      response.realms = realmsOf(application, grantingAssignments);

      Map<String, RoleUse> roles = new TreeMap<>();
      Map<String, Set<String>> holders = new TreeMap<>();

      if (application.getRoles() != null) {
         for (ApplicationRole declared : application.getRoles()) {
            if (declared == null) continue;
            RoleUse use = role(roles, declared.getName(), Source.DECLARED);
            if (use != null) use.declared = true;
         }
      }
      for (UserRealmRole assignment : grantingAssignments) {
         if (assignment.getRoles() == null) continue;
         for (String name : assignment.getRoles()) {
            if (role(roles, name, Source.ASSIGNMENT) != null) hold(holders, name, assignment.getUserId());
         }
      }
      credentialRoles.forEach((userId, names) -> {
         if (names == null) return;
         for (String name : names) {
            if (role(roles, name, Source.CREDENTIAL) != null) hold(holders, name, userId);
         }
      });

      Set<String> seen = new LinkedHashSet<>();
      for (Policy policy : storedPolicies) {
         if (policy == null || !governs(policy, applicationId, response.realms)) continue;
         if (!seen.add(policy.getRealmRefName() + "\u0000" + policy.getRefName())) continue;
         usePolicy(roles, policy, scopeOf(policy, applicationId));
      }
      for (Policy policy : defaultPolicies) {
         if (policy == null || !scopedTo(policy, applicationId)) continue;
         usePolicy(roles, policy, "DEFAULT");
      }

      roles.forEach((name, use) -> use.holders = holders.getOrDefault(name, Set.of()).size());
      response.roles = new ArrayList<>(roles.values());
      return response;
   }

   /**
    * A role policy for this application (or every application) in a realm it runs in, or in every realm.
    * Application and realm compare without case, as {@code PolicyRepo} matches them at runtime.
    */
   static boolean governs(Policy policy, String applicationId, Set<String> realms) {
      if (!scopedTo(policy, applicationId)) return false;
      String realm = trim(policy.getRealmRefName());
      return realm == null || WILDCARD.equals(realm) || realms.contains(realm);
   }

   private static boolean scopedTo(Policy policy, String applicationId) {
      if (policy.getPrincipalType() != null && policy.getPrincipalType() != Policy.PrincipalType.ROLE) return false;
      String scope = trim(policy.getApplicationId());
      return scope == null || WILDCARD.equals(scope) || scope.equalsIgnoreCase(applicationId);
   }

   private static String scopeOf(Policy policy, String applicationId) {
      return applicationId.equalsIgnoreCase(trim(policy.getApplicationId())) ? "APPLICATION" : "ALL_APPLICATIONS";
   }

   /** The roles a role policy names: its principal, and the identity of each of its rules. */
   private static void usePolicy(Map<String, RoleUse> roles, Policy policy, String scope) {
      Set<String> named = new TreeSet<>();
      add(named, policy.getPrincipalId());
      if (policy.getRules() != null) {
         for (Rule rule : policy.getRules()) {
            if (rule != null && rule.getSecurityURI() != null && rule.getSecurityURI().getHeader() != null) {
               add(named, rule.getSecurityURI().getHeader().getIdentity());
            }
         }
      }
      for (String name : named) {
         RoleUse use = role(roles, name, Source.POLICY);
         if (use == null) continue;
         PolicyUse reference = new PolicyUse();
         reference.refName = policy.getRefName();
         reference.realm = trim(policy.getRealmRefName());
         reference.scope = scope;
         reference.rules = policy.getRules() == null ? 0 : policy.getRules().size();
         use.policies.add(reference);
      }
   }

   private static RoleUse role(Map<String, RoleUse> roles, String name, Source source) {
      String role = trim(name);
      if (role == null || WILDCARD.equals(role)) return null;
      RoleUse use = roles.computeIfAbsent(role, key -> {
         RoleUse created = new RoleUse();
         created.name = key;
         return created;
      });
      use.sources.add(source.name());
      return use;
   }

   private static void hold(Map<String, Set<String>> holders, String role, String userId) {
      String user = trim(userId);
      if (user != null) holders.computeIfAbsent(role.trim(), key -> new TreeSet<>()).add(user);
   }

   private static void add(Set<String> into, String value) {
      String trimmed = trim(value);
      if (trimmed != null && !WILDCARD.equals(trimmed)) into.add(trimmed);
   }

   private static String trim(String value) {
      return value == null || value.isBlank() ? null : value.trim();
   }
}
