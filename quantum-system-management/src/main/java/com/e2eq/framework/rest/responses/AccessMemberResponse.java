package com.e2eq.framework.rest.responses;

import org.eclipse.microprofile.openapi.annotations.media.Schema;
import lombok.Builder;
import lombok.Data;

import java.util.List;

/** One member of a tenant: a realm assignment that authorizes it. Never carries credentials or tokens. */
@Data
@Builder
@lombok.AllArgsConstructor
public class AccessMemberResponse {
    private String userId;
    private String realmRefName;
    private String tenantId;
    /** active, invited or suspended. */
    private String status;
    /** Realm-scoped roles; they apply in every tenant the assignment authorizes. */
    private List<String> roles;
    private List<String> authorizedApplications;
    private String defaultApplication;
    private String kind;
    private String sponsoringOrgRefName;

    @Schema(description = "Account classification: USER (person), SERVICE (machine identity), or SYSTEM (platform principal). Null means legacy or unclassified.",
        enumeration = {"USER", "SERVICE", "SYSTEM"}, nullable = true)
    private String accountType;

    /** Preserve the previous all-arguments constructor descriptor for existing callers. */
    public AccessMemberResponse(String userId, String realmRefName, String tenantId, String status,
            List<String> roles, List<String> authorizedApplications, String defaultApplication,
            String kind, String sponsoringOrgRefName) {
        this(userId, realmRefName, tenantId, status, roles, authorizedApplications, defaultApplication,
            kind, sponsoringOrgRefName, null);
    }

    /** Preserve the original constructor descriptor for existing callers. */
    public AccessMemberResponse(String userId, String realmRefName, String tenantId, String status,
            List<String> roles, List<String> authorizedApplications, String defaultApplication) {
        this(userId, realmRefName, tenantId, status, roles, authorizedApplications, defaultApplication, null, null, null);
    }

}
