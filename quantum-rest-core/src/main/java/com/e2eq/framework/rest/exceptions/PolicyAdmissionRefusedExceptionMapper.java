package com.e2eq.framework.rest.exceptions;

import com.e2eq.framework.model.persistent.morphia.PolicyAdmissionRefusedException;
import com.e2eq.framework.rest.models.RestError;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** Policy vocabulary admission failures are actionable client errors on every save surface. */
@Provider
public class PolicyAdmissionRefusedExceptionMapper implements ExceptionMapper<PolicyAdmissionRefusedException> {
    @Override
    public Response toResponse(PolicyAdmissionRefusedException exception) {
        RestError error = RestError.builder()
            .status(Response.Status.BAD_REQUEST.getStatusCode())
            .statusMessage(exception.code().name())
            .reasonMessage(exception.getMessage())
            .build();
        return Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON).entity(error).build();
    }
}
