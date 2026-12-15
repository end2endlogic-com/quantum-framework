package com.e2eq.framework.rest.exceptions;

import com.e2eq.framework.model.persistent.morphia.PolicyAdmissionRefusedException;
import com.e2eq.framework.model.security.ApplicationDeclarationValidator.Code;
import com.e2eq.framework.rest.models.RestError;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PolicyAdmissionRefusedExceptionMapperTest {
    @Test void admissionRefusalsAreBadRequestsWithTheOriginalCodeAndReason() {
        for (Code code : new Code[]{Code.POLICY_TRIPLE_UNDECLARED, Code.USES_UNKNOWN,
                Code.POLICY_BORROWED_FOREIGN_ROLE, Code.POLICY_WILDCARD_OUTSIDE_APPLICATION}) {
            var exception = new PolicyAdmissionRefusedException(code, "Invalid policy vocabulary");
            var response = new PolicyAdmissionRefusedExceptionMapper().toResponse(exception);
            assertEquals(400, response.getStatus());
            assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
            var body = assertInstanceOf(RestError.class, response.getEntity());
            assertEquals(400, body.getStatus());
            assertEquals(code.name(), body.getStatusMessage());
            assertEquals(exception.getMessage(), body.getReasonMessage());
        }
    }
}
