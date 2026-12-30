package com.e2eq.framework.rest.security;

import com.e2eq.framework.annotations.FunctionalAction;
import com.e2eq.framework.annotations.FunctionalMapping;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import org.eclipse.microprofile.openapi.OASFactory;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.Operation;
import org.eclipse.microprofile.openapi.models.PathItem;
import org.eclipse.microprofile.openapi.models.Paths;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FunctionalPermissionOpenApiFilterTest {

    @Path("/orders")
    @FunctionalMapping(area = "sales", domain = "order")
    static class SampleOrderResource {

        @GET
        @Path("/list")
        public String listOrders() {
            return "[]";
        }

        @POST
        @Path("/{id}/approve")
        @FunctionalAction("APPROVE")
        public String approveOrder() {
            return "ok";
        }

        @DELETE
        @Path("/{id}")
        public void deleteOrder() {
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void projectsFunctionalPermissionsOntoOperationsAndRootVocabulary() {
        FunctionalPermissionOpenApiFilter filter =
                new FunctionalPermissionOpenApiFilter(List.of(SampleOrderResource.class));

        Operation listOp = OASFactory.createOperation().operationId("listOrders");
        Operation approveOp = OASFactory.createOperation().operationId("approveOrder");
        Operation deleteOp = OASFactory.createOperation().operationId("deleteOrder");

        Paths paths = OASFactory.createPaths();
        paths.addPathItem("/orders/list", OASFactory.createPathItem().GET(listOp));
        paths.addPathItem("/orders/{orderId}/approve", OASFactory.createPathItem().POST(approveOp));
        paths.addPathItem("/orders/{orderId}", OASFactory.createPathItem().DELETE(deleteOp));

        OpenAPI openAPI = OASFactory.createOpenAPI().paths(paths);
        filter.filterOpenAPI(openAPI);

        Map<String, Object> listPerm = (Map<String, Object>) listOp.getExtensions()
                .get(FunctionalPermissionOpenApiFilter.EXTENSION_PERMISSION);
        assertNotNull(listPerm);
        assertEquals("sales", listPerm.get("area"));
        assertEquals("order", listPerm.get("functionalDomain"));
        assertEquals("LIST", listPerm.get("action"));
        assertEquals("sales/order/LIST", listPerm.get("permission"));

        Map<String, Object> approvePerm = (Map<String, Object>) approveOp.getExtensions()
                .get(FunctionalPermissionOpenApiFilter.EXTENSION_PERMISSION);
        assertNotNull(approvePerm);
        assertEquals("APPROVE", approvePerm.get("action"));
        assertEquals("sales/order/APPROVE", approvePerm.get("permission"));

        Map<String, Object> deletePerm = (Map<String, Object>) deleteOp.getExtensions()
                .get(FunctionalPermissionOpenApiFilter.EXTENSION_PERMISSION);
        assertNotNull(deletePerm);
        assertEquals("DELETE", deletePerm.get("action"));

        Map<String, Map<String, List<String>>> vocab = (Map<String, Map<String, List<String>>>) openAPI.getExtensions()
                .get(FunctionalPermissionOpenApiFilter.EXTENSION_VOCABULARY);
        assertNotNull(vocab);
        assertTrue(vocab.containsKey("sales"));
        assertEquals(List.of("APPROVE", "DELETE", "LIST"), vocab.get("sales").get("order"));
    }
}
