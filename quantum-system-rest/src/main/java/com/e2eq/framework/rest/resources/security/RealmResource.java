package com.e2eq.framework.rest.resources.security;


import com.e2eq.framework.model.persistent.morphia.BaseMorphiaRepo;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.rest.filters.PermissionCheck;
import com.e2eq.framework.rest.models.RestError;
import com.e2eq.framework.model.security.Realm;
import com.e2eq.framework.model.persistent.morphia.RealmRepo;
import com.e2eq.framework.rest.core.BaseResource;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;

import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;
import java.util.Optional;

import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.arc.properties.IfBuildProperty;


@Path("/security/realm")
@Tag(name = "security", description = "Operations related to security")
@IfBuildProperty(name = "quantum.system-rest.enabled", stringValue = "true", enableIfMissing = true) // control-plane admin surface; one-switch opt-out (CONTROL_PLANE_SPLIT_DESIGN.md Phase B, wp3 tier 1)
public class RealmResource extends BaseResource<Realm, BaseMorphiaRepo<Realm>> {
   @Inject
   CredentialRepo credentialRepo;

   @Inject
   EnvConfigUtils envConfigUtils;

   protected RealmResource (RealmRepo repo) {
      super(repo);
   }



   @Path("byTenantId")
   @GET
   @PermissionCheck(
      area = "Security",
      functionalDomain="Realm",
      action="view"
   )
   @Produces({ "application/json"})
   @Consumes({"application/json"})
   public Response byTenantId(@QueryParam("tenantId") String tenantId) {
        RealmRepo rrepo = (RealmRepo) this.repo;
        Optional<Realm> orealm = rrepo.findByTenantId(tenantId, false);
        if (orealm.isPresent()) {
           return Response.ok(orealm.get()).build();
        } else {
           RestError error = RestError.builder()
                   .status(Response.Status.NOT_FOUND.getStatusCode())
                   .statusMessage("Could not find realm for tenantId:" + tenantId).build();
           return Response.status(Response.Status.NOT_FOUND).entity(error).build();
        }
   }

   @Path("possibleImpersonations/realms")
   @Produces({ "application/json"})
   @Consumes({"application/json"})
   @GET
   @com.e2eq.framework.annotations.FunctionalAction(value = "VIEW", bypassDataScoping = true)
   @io.quarkus.security.Authenticated
   public Response possibleImpersonationRealms() {
      PrincipalContext pContext;
      if (!SecurityContext.getPrincipalContext().isPresent()) {
         RestError error = RestError.builder()
                .status(Response.Status.PRECONDITION_FAILED .getStatusCode())
                .statusMessage("possibleImpersonations/realms requires an authenticated user, get the SecurityContext PrincipalContext is not present, this indicates a logic error in the server.").build();
         return Response.status(Response.Status.UNAUTHORIZED).entity(error).build();
      } else {
         pContext = SecurityContext.getPrincipalContext().get();
      }

      Optional<CredentialUserIdPassword> ocredential = credentialRepo.findByUserId(
              pContext.getUserId(),
              envConfigUtils.getSystemRealm(),
              true);
      if (ocredential.isEmpty()) {
         RestError error = RestError.builder()
                .status(Response.Status.PRECONDITION_FAILED .getStatusCode())
                .statusMessage("possibleImpersonations/realms requires an authenticated user, get the SecurityContext PrincipalContext is not present, this indicates a logic error in the server.").build();
         return Response.status(Response.Status.UNAUTHORIZED).entity(error).build();
      }

      List<Realm> realms = ((RealmRepo) repo).computeAllowedRealms(ocredential.get());
      return Response.ok(realms).build();
   }

   @Path("accessible")
   @GET
   @Produces({ "application/json"})
   @Consumes({"application/json"})
   @RolesAllowed("system")
   public Response accessible(@QueryParam("userId") String userId, @QueryParam("subjectId") String subjectId) {
      if ((userId == null || userId.isBlank()) && (subjectId == null || subjectId.isBlank())) {
         RestError error = RestError.builder()
                 .status(Response.Status.BAD_REQUEST.getStatusCode())
                 .statusMessage("Either userId or subjectId must be provided").build();
         return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
      }
      if (userId != null && !userId.isBlank() && subjectId != null && !subjectId.isBlank()) {
         RestError error = RestError.builder()
                 .status(Response.Status.BAD_REQUEST.getStatusCode())
                 .statusMessage("Specify only one of userId or subjectId, not both").build();
         return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
      }

      String systemRealm = envConfigUtils.getSystemRealm();
      Optional<CredentialUserIdPassword> ocred;
      if (subjectId != null && !subjectId.isBlank()) {
         ocred = credentialRepo.findBySubject(subjectId, systemRealm, true);
      } else {
         ocred = credentialRepo.findByUserId(userId, systemRealm, true);
      }

      if (ocred.isEmpty()) {
         RestError error = RestError.builder()
                 .status(Response.Status.NOT_FOUND.getStatusCode())
                 .statusMessage("Credential not found for provided identifier").build();
         return Response.status(Response.Status.NOT_FOUND).entity(error).build();
      }

      return Response.ok(((RealmRepo) repo).computeAllowedRealms(ocred.get())).build();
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
   public Response deleteByRefName(jakarta.ws.rs.core.HttpHeaders headers, String value)
           throws com.e2eq.framework.exceptions.ReferentialIntegrityViolationException {
      return super.deleteByRefName(headers, value);
   }

   /** Platform catalog deletion; scoped reads and updates remain policy-controlled. */
   @Override
   @RolesAllowed("system")
   public Response deleteByPathRefName(jakarta.ws.rs.core.HttpHeaders headers, String value)
           throws com.e2eq.framework.exceptions.ReferentialIntegrityViolationException {
      return super.deleteByPathRefName(headers, value);
   }
}
