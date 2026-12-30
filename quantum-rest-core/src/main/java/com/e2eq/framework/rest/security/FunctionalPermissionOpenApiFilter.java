package com.e2eq.framework.rest.security;

import io.quarkus.smallrye.openapi.OpenApiFilter;
import org.eclipse.microprofile.openapi.OASFilter;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.Operation;
import org.eclipse.microprofile.openapi.models.PathItem;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Projects runtime-discovered {@code @FunctionalMapping} / {@code @FunctionalAction} bindings
 * onto OpenAPI operations as {@value #EXTENSION_PERMISSION} and publishes a root
 * {@value #EXTENSION_VOCABULARY} index.
 *
 * <p>This replaces the compile-time {@code vocabulary.json} artifact: frontend SDK generators,
 * UI page-intention validators, and external simulators can read exact API permission requirements
 * directly from the OpenAPI contract.
 */
@OpenApiFilter(OpenApiFilter.RunStage.RUN)
public class FunctionalPermissionOpenApiFilter implements OASFilter {

    public static final String EXTENSION_PERMISSION = "x-quantum-permission";
    public static final String EXTENSION_VOCABULARY = "x-quantum-vocabulary";

    private final Supplier<Collection<Class<?>>> resourceClassesSupplier;

    public FunctionalPermissionOpenApiFilter() {
        this(RuntimeVocabularyDiscovery::discoverCdiResourceClasses);
    }

    FunctionalPermissionOpenApiFilter(Collection<Class<?>> resourceClasses) {
        this(() -> resourceClasses);
    }

    FunctionalPermissionOpenApiFilter(Supplier<Collection<Class<?>>> resourceClassesSupplier) {
        this.resourceClassesSupplier = resourceClassesSupplier;
    }

    @Override
    public void filterOpenAPI(OpenAPI openAPI) {
        if (openAPI == null) {
            return;
        }
        RuntimeVocabularyDiscovery.DiscoveredVocabulary discovered =
                RuntimeVocabularyDiscovery.discover(resourceClassesSupplier.get());

        if (!discovered.vocabulary().isEmpty()) {
            openAPI.addExtension(EXTENSION_VOCABULARY, discovered.vocabulary());
        }

        if (openAPI.getPaths() == null || openAPI.getPaths().getPathItems() == null) {
            return;
        }

        Map<String, RuntimeVocabularyDiscovery.EndpointPermission> byMethodAndPath = new LinkedHashMap<>();
        Map<String, RuntimeVocabularyDiscovery.EndpointPermission> byOperationId = new LinkedHashMap<>();
        for (RuntimeVocabularyDiscovery.EndpointPermission ep : discovered.endpoints()) {
            byMethodAndPath.put(
                    ep.httpMethod().toUpperCase() + " " + RuntimeVocabularyDiscovery.canonicalPathPattern(ep.path()),
                    ep);
            if (ep.operationId() != null && !ep.operationId().isBlank()) {
                byOperationId.putIfAbsent(ep.operationId(), ep);
            }
        }

        for (Map.Entry<String, PathItem> pathEntry : openAPI.getPaths().getPathItems().entrySet()) {
            String path = pathEntry.getKey();
            PathItem pathItem = pathEntry.getValue();
            if (pathItem == null || pathItem.getOperations() == null) {
                continue;
            }
            String canonicalPath = RuntimeVocabularyDiscovery.canonicalPathPattern(path);
            for (Map.Entry<PathItem.HttpMethod, Operation> opEntry : pathItem.getOperations().entrySet()) {
                PathItem.HttpMethod httpMethod = opEntry.getKey();
                Operation operation = opEntry.getValue();
                if (httpMethod == null || operation == null) {
                    continue;
                }
                RuntimeVocabularyDiscovery.EndpointPermission match =
                        byMethodAndPath.get(httpMethod.name().toUpperCase() + " " + canonicalPath);
                if (match == null && operation.getOperationId() != null) {
                    match = byOperationId.get(operation.getOperationId());
                }
                if (match != null) {
                    Map<String, Object> ext = new LinkedHashMap<>();
                    ext.put("area", match.area());
                    ext.put("functionalDomain", match.functionalDomain());
                    ext.put("action", match.action());
                    ext.put("permission", match.permissionKey());
                    operation.addExtension(EXTENSION_PERMISSION, ext);
                }
            }
        }
    }
}
