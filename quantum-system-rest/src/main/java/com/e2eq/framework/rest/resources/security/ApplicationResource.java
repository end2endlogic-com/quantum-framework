package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.exceptions.ReferentialIntegrityViolationException;
import com.e2eq.framework.model.persistent.morphia.ApplicationRepo;
import com.e2eq.framework.model.security.Application;
import com.e2eq.framework.rest.core.BaseResource;
import com.e2eq.framework.util.SecurityUtils;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponses;
import org.eclipse.microprofile.openapi.annotations.security.SecurityRequirement;

@Path("/api/security/application")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@FunctionalMapping(area = "security", domain = "application")
public class ApplicationResource extends BaseResource<Application, ApplicationRepo> {
   @Inject
   ApplicationRegistryScope registry;

   @Inject
   SecurityUtils securityUtils;

   protected ApplicationResource (ApplicationRepo repo) {
      super(repo);
   }

   @Override
   @Path("refName")
   @GET
   @Operation(summary = "Get The entity by refName", description = "Will get the entity or return a 404 if not found")
   @SecurityRequirement(name = "bearerAuth")
   @APIResponses({
         @APIResponse(responseCode = "200", description = "Entity found", content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = Application.class))),
         @APIResponse(responseCode = "404", description = "Entity not found")
   })
   public Response byRefName(@Context HttpHeaders headers,
         @Parameter(description = "Reference name of the entity", required = true) @QueryParam("refName") String refName) {
      return registryByRefName(headers, refName);
   }

   /**
    * The application collection is a global system-plane registry. A caller's omitted X-Realm
    * means "use my default realm", not "filter (or place) global registry rows using my tenant
    * domain". Headerless registry calls keep the authenticated identity, roles and policy context
    * and resolve rows against the system data domain ({@link ApplicationRegistryScope}).
    */
   @Override
   public com.e2eq.framework.rest.models.Collection<Application> getList(
         HttpHeaders headers, int skip, int limit, String filter, String sort,
         String projection, Boolean uiActions) {
      if (explicitRealm(headers)) {
         return super.getList(headers, skip, limit, filter, sort, projection, uiActions);
      }
      return registry.run(() -> super.getList(headers, skip, limit, filter, sort, projection, uiActions));
   }

   /** Reads by refName see the same rows the list does, whatever the caller's own data domain. */
   private Response registryByRefName(HttpHeaders headers, String refName) {
      if (explicitRealm(headers)) {
         return super.byRefName(headers, refName);
      }
      return registry.run(() -> super.byRefName(headers, refName));
   }

   /** Saves run in the registry scope; placement and the twin refusal are in {@link #governDataDomainForSave}. */
   @Override
   public Application save(HttpHeaders headers, Application model) {
      if (explicitRealm(headers)) {
         return super.save(headers, model);
      }
      return registry.run(() -> super.save(headers, model));
   }

   /**
    * A headerless create places the row in the system data domain itself (system owner included),
    * not the caller-owned variant the generic governance derives from the principal: the unique
    * refName-in-domain index only refuses a second registration when both rows share that domain.
    * A refName already registered is refused on every create (409 APPLICATION_ALREADY_REGISTERED),
    * whatever domain the existing row is in and whatever realm the caller named, so no create makes
    * a twin. Updates keep the stored row's domain,
    * as the generic governance decides.
    */
   @Override
   protected void governDataDomainForSave(String realmId, Application model) {
      boolean create = model.getId() == null || repo.findById(model.getId().toHexString(), true).isEmpty();
      super.governDataDomainForSave(realmId, model);
      if (!create) {
         return;
      }
      if (model.getRefName() != null && repo.findByRefNameWithIgnoreRules(model.getRefName()).isPresent()) {
         throw new WebApplicationException(Response.status(Response.Status.CONFLICT)
            .type(MediaType.APPLICATION_JSON)
            .entity(java.util.Map.of("code", "APPLICATION_ALREADY_REGISTERED",
               "message", "application '" + model.getRefName().trim() + "' is already registered; update it by id"))
            .build());
      }
      if (realmId == null) {
         model.setDataDomain(securityUtils.getSystemDataDomain());
      }
   }

   @Override
   @RolesAllowed("system")
   public Response deleteByRefName(HttpHeaders headers, String refName) throws ReferentialIntegrityViolationException {
      if (explicitRealm(headers)) {
         return super.deleteByRefName(headers, refName);
      }
      return registry.runChecked(() -> super.deleteByRefName(headers, refName));
   }

   private static boolean explicitRealm(HttpHeaders headers) {
      return headers != null && headers.getHeaderString("X-Realm") != null;
   }

   /** Platform catalog deletion; scoped reads and updates remain policy-controlled. */
   @Override
   @RolesAllowed("system")
   public Response delete(jakarta.ws.rs.core.HttpHeaders headers, String value)
           throws com.e2eq.framework.exceptions.ReferentialIntegrityViolationException {
      return super.delete(headers, value);
   }

   /** Platform catalog deletion; scoped reads and updates remain policy-controlled. */
   @Override
   @RolesAllowed("system")
   public Response deleteByPathId(jakarta.ws.rs.core.HttpHeaders headers, String value)
           throws com.e2eq.framework.exceptions.ReferentialIntegrityViolationException {
      return super.deleteByPathId(headers, value);
   }

   /** Platform catalog deletion; scoped reads and updates remain policy-controlled. */
   @Override
   @RolesAllowed("system")
   public Response deleteByPathRefName(jakarta.ws.rs.core.HttpHeaders headers, String value)
           throws com.e2eq.framework.exceptions.ReferentialIntegrityViolationException {
      return super.deleteByPathRefName(headers, value);
   }
}
