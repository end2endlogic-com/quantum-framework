package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import java.util.List;
import java.util.Map;

/** The explicit platform boundary for credential-wide cross-realm authority. */
@Path("/security/credential-access")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@FunctionalMapping(area = "SECURITY", domain = "CREDENTIAL_USERID_PASSWORD")
@Tag(name = "credentials")
public class CredentialAccessResource {
    @Inject CredentialRepo repo;

    public static class Request {
        public String userId;
        public String refName;
        public String realmRegEx;
        public List<CredentialUserIdPassword.RealmEntry> authorizedRealms;
        @JsonAlias("superUser")
        public Boolean superuser;
        public String impersonateFilterScript;
        public List<String> impersonateFilterScriptParams;
        public List<CredentialUserIdPassword.ImpersonateEntry> authorizedImpersonateIds;
        public Map<String, String> area2RealmOverrides;
    }

    @PUT
    @RolesAllowed("system")
    @Operation(summary = "Replace a credential's cross-realm access",
        description = "System-only platform operation. Supply exactly one of userId or refName. Replaces realmRegEx, "
            + "authorizedRealms, superuser, impersonateFilterScript, impersonateFilterScriptParams, "
            + "authorizedImpersonateIds and area2RealmOverrides; omitted or null fields clear the corresponding value. "
            + "All other persisted fields, including roles and password metadata, are preserved. General credential "
            + "writes refuse non-empty access fields with CREDENTIAL_ACCESS_DEDICATED_ENDPOINT.")
    @APIResponse(responseCode = "204", description = "Access fields replaced")
    @APIResponse(responseCode = "400", description = "Exactly one of userId or refName is required")
    @APIResponse(responseCode = "403", description = "System role required")
    @APIResponse(responseCode = "404", description = "Credential not found")
    public Response put(Request request) {
        if (request == null || present(request.userId) == present(request.refName))
            throw new BadRequestException("Supply exactly one of userId or refName");
        CredentialUserIdPassword credential = (present(request.userId)
                ? repo.findByUserId(request.userId) : repo.findByRefName(request.refName))
                .orElseThrow(() -> new NotFoundException("Credential not found"));
        credential.setRealmRegEx(request.realmRegEx);
        credential.setAuthorizedRealms(request.authorizedRealms);
        credential.setSuperUser(request.superuser);
        credential.setImpersonateFilterScript(request.impersonateFilterScript);
        credential.setImpersonateFilterScriptParams(request.impersonateFilterScriptParams);
        credential.setAuthorizedImpersonateIds(request.authorizedImpersonateIds);
        credential.setArea2RealmOverrides(request.area2RealmOverrides);
        repo.save(credential);
        return Response.noContent().build();
    }
    private static boolean present(String value) { return value != null && !value.isBlank(); }
}
