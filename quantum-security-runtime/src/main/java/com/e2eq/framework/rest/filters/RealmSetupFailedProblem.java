package com.e2eq.framework.rest.filters;

import com.e2eq.framework.realmsetup.RealmSetupFailedException;
import io.quarkus.logging.Log;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The typed 503 {@code REALM_SETUP_FAILED}: this service tried to set the request's realm up and
 * could not. Nothing was recorded, so a retry runs setup again. The body names the realm and the
 * failed step; the cause is logged, never returned.
 */
final class RealmSetupFailedProblem {

    static final String REALM_SETUP_FAILED = "REALM_SETUP_FAILED";

    private RealmSetupFailedProblem() {
    }

    static WebApplicationException of(RealmSetupFailedException failure) {
        Log.warnf(failure, "Setting up realm %s failed at step %s: %s",
                failure.getRealm(), failure.getStep(), failure.getMessage());
        Map<String, String> body = new LinkedHashMap<>();
        body.put("code", REALM_SETUP_FAILED);
        body.put("message", "Realm " + failure.getRealm() + " could not be set up in this service; retry the request");
        body.put("realm", failure.getRealm());
        body.put("step", failure.getStep());
        Response response = Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header("Cache-Control", "no-store")
                .header("Retry-After", "5")
                .entity(body)
                .build();
        return new WebApplicationException("Realm " + failure.getRealm() + " could not be set up", failure, response);
    }
}
