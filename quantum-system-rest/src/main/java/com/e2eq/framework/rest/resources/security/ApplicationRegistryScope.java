package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.util.SecurityUtils;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.function.Supplier;

/**
 * The application collection is one global, system-plane registry: every row lives in the
 * system data domain, and a refName names one application. A caller's own data domain is
 * where its tenant rows live, not a filter on (or a placement for) registry rows.
 *
 * <p>{@link #run} keeps the caller's identity, roles, scope, domain context and data-domain
 * policy, so the caller's rules still decide what it may do, and only swaps the data domain
 * for the system one. Every registry read or write that would otherwise use the caller's
 * domain (list, read by refName, create, delete by refName, and the vocabulary endpoints'
 * "is this application registered" check) goes through here, so they all agree.</p>
 *
 * <p>With no principal or resource context (startup, bootstrap) the supplier runs as is.</p>
 */
@ApplicationScoped
public class ApplicationRegistryScope {

   @Inject
   SecurityUtils securityUtils;

   /** Registry work that may throw a checked exception (delete's referential-integrity refusal). */
   @FunctionalInterface
   public interface Work<R, E extends Exception> {
      R get() throws E;
   }

   /** Runs {@code work} in the caller's security context with the system data domain. */
   public <R> R run(Supplier<R> work) {
      return run(SecurityContext.getResourceContext().orElse(null), work);
   }

   /** As {@link #run(Supplier)}, under the given resource context. */
   public <R> R run(ResourceContext resource, Supplier<R> work) {
      return runChecked(resource, work::get);
   }

   /** As {@link #run(Supplier)}, for work that throws a checked exception. */
   public <R, E extends Exception> R runChecked(Work<R, E> work) throws E {
      return runChecked(SecurityContext.getResourceContext().orElse(null), work);
   }

   private <R, E extends Exception> R runChecked(ResourceContext resource, Work<R, E> work) throws E {
      PrincipalContext current = SecurityContext.getPrincipalContext().orElse(null);
      if (current == null || resource == null) {
         return work.get();
      }
      PrincipalContext registryPrincipal = new PrincipalContext.Builder()
         .withDefaultRealm(current.getDefaultRealm())
         .withApplicationId(current.getApplicationId())
         .withDomainContext(current.getDomainContext())
         .withDataDomain(securityUtils.getSystemDataDomain())
         .withUserId(current.getUserId())
         .withSubjectId(current.getSubjectId())
         .withRoles(current.getRoles())
         .withScope(current.getScope())
         .withDataDomainPolicy(current.getDataDomainPolicy())
         .build();
      try (SecurityCallScope.Scope ignored = SecurityCallScope.open(registryPrincipal, resource)) {
         return work.get();
      }
   }
}
