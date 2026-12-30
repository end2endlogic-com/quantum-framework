package com.e2eq.framework.rest.security;

import com.e2eq.framework.annotations.FunctionalAction;
import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.model.persistent.base.UnversionedBaseModel;
import com.e2eq.framework.rest.core.BaseResource;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import org.eclipse.microprofile.openapi.annotations.Operation;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Runtime discovery of functional vocabulary ({@code area -> functionalDomain -> actions}) and
 * JAX-RS endpoint permission mappings directly from compiled classes and CDI beans.
 *
 * <p>Replaces the compile-time {@code vocabulary.json} / annotation-processor pipeline now that
 * policies and authorization evaluation live inside the application server itself.
 */
public final class RuntimeVocabularyDiscovery {

    private static final List<String> DEFAULT_CRUD_ACTIONS = List.of("CREATE", "DELETE", "LIST", "UPDATE", "VIEW");

    public record EndpointPermission(
            String httpMethod,
            String path,
            String operationId,
            String resourceClass,
            String methodName,
            String area,
            String functionalDomain,
            String action) {

        public String permissionKey() {
            return area + "/" + functionalDomain + "/" + action;
        }
    }

    public record DiscoveredVocabulary(
            Map<String, Map<String, List<String>>> vocabulary,
            List<EndpointPermission> endpoints) {
    }

    private RuntimeVocabularyDiscovery() {
    }

    /**
     * Discovers all REST resource classes registered with the active CDI container.
     * Safe to call outside a CDI container (returns an empty collection).
     */
    public static List<Class<?>> discoverCdiResourceClasses() {
        try {
            BeanManager beanManager = CDI.current().getBeanManager();
            Set<Bean<?>> beans = beanManager.getBeans(Object.class, Any.Literal.INSTANCE);
            List<Class<?>> classes = new ArrayList<>();
            for (Bean<?> bean : beans) {
                Class<?> clazz = bean.getBeanClass();
                if (clazz == null || Modifier.isAbstract(clazz.getModifiers())) {
                    continue;
                }
                if (findAnnotation(clazz, Path.class) != null || findAnnotation(clazz, FunctionalMapping.class) != null) {
                    classes.add(clazz);
                }
            }
            return classes;
        } catch (IllegalStateException ignored) {
            return List.of();
        }
    }

    /**
     * Inspects the provided REST resource and/or model classes and produces both the normalized
     * {@code area -> domain -> actions} vocabulary and the exact per-endpoint permission bindings.
     */
    public static DiscoveredVocabulary discover(Collection<Class<?>> classes) {
        Map<String, Map<String, Set<String>>> vocab = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, EndpointPermission> endpointByKey = new LinkedHashMap<>();

        if (classes != null) {
            for (Class<?> rawClass : classes) {
                if (rawClass == null || rawClass.isSynthetic() || Modifier.isAbstract(rawClass.getModifiers())) {
                    continue;
                }
                Class<?> clazz = unwrapProxyClass(rawClass);

                // 1) Model classes contribute their functional mapping + CRUD defaults + explicit actions.
                if (UnversionedBaseModel.class.isAssignableFrom(clazz)) {
                    AreaDomain modelMapping = resolveModelMapping(clazz);
                    if (modelMapping != null) {
                        Set<String> actions = ensureAreaDomain(vocab, modelMapping.area(), modelMapping.domain());
                        actions.addAll(DEFAULT_CRUD_ACTIONS);
                        for (Method method : clazz.getDeclaredMethods()) {
                            FunctionalAction fa = method.getAnnotation(FunctionalAction.class);
                            if (fa != null && !fa.value().isBlank()) {
                                actions.add(fa.value().trim());
                            }
                        }
                    }
                    continue;
                }

                // 2) REST resources contribute endpoint-level (HTTP method, path) -> (area, domain, action).
                Path classPathAnn = findAnnotation(clazz, Path.class);
                AreaDomain classMapping = resolveResourceClassMapping(clazz);
                AreaDomain modelMapping = resolveBaseResourceModelMapping(clazz);

                if (modelMapping != null) {
                    Set<String> actions = ensureAreaDomain(vocab, modelMapping.area(), modelMapping.domain());
                    actions.addAll(DEFAULT_CRUD_ACTIONS);
                }

                String classPath = classPathAnn == null ? "" : classPathAnn.value();
                for (Method method : collectEndpointMethods(clazz)) {
                    String httpMethod = resolveHttpMethod(method);
                    FunctionalAction actionAnn = method.getAnnotation(FunctionalAction.class);
                    if (httpMethod == null && actionAnn == null) {
                        continue;
                    }

                    AreaDomain methodMapping = resolveMethodMapping(method);
                    AreaDomain effective = methodMapping != null
                            ? methodMapping
                            : (modelMapping != null ? modelMapping : classMapping);
                    if (effective == null) {
                        continue;
                    }

                    Path methodPathAnn = method.getAnnotation(Path.class);
                    String fullPath = normalizePath(classPath, methodPathAnn == null ? "" : methodPathAnn.value());
                    String action = resolveAction(actionAnn, fullPath, httpMethod);
                    if (action == null || action.isBlank()) {
                        continue;
                    }

                    ensureAreaDomain(vocab, effective.area(), effective.domain()).add(action);

                    if (httpMethod != null) {
                        Operation opAnn = method.getAnnotation(Operation.class);
                        String operationId = (opAnn != null && opAnn.operationId() != null && !opAnn.operationId().isBlank())
                                ? opAnn.operationId().trim()
                                : method.getName();
                        EndpointPermission ep = new EndpointPermission(
                                httpMethod,
                                fullPath,
                                operationId,
                                clazz.getName(),
                                method.getName(),
                                effective.area(),
                                effective.domain(),
                                action);
                        endpointByKey.putIfAbsent(httpMethod + " " + canonicalPathPattern(fullPath), ep);
                    }
                }
            }
        }

        Map<String, Map<String, List<String>>> sortedVocab = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, Map<String, Set<String>>> areaEntry : vocab.entrySet()) {
            Map<String, List<String>> domMap = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Map.Entry<String, Set<String>> domEntry : areaEntry.getValue().entrySet()) {
                List<String> actions = new ArrayList<>(domEntry.getValue());
                actions.sort(String::compareToIgnoreCase);
                domMap.put(domEntry.getKey(), List.copyOf(actions));
            }
            sortedVocab.put(areaEntry.getKey(), domMap);
        }

        List<EndpointPermission> endpoints = new ArrayList<>(endpointByKey.values());
        endpoints.sort(Comparator.comparing(EndpointPermission::path)
                .thenComparing(EndpointPermission::httpMethod));
        return new DiscoveredVocabulary(sortedVocab, List.copyOf(endpoints));
    }

    /**
     * Normalizes a JAX-RS path so parameter names do not prevent matching
     * (e.g. {@code /orders/{orderId}/approve} -> {@code /orders/{}/approve}).
     */
    public static String canonicalPathPattern(String path) {
        String normalized = normalizePath(path, "");
        return normalized.replaceAll("\\{[^}]+\\}", "{}");
    }

    public static String normalizePath(String base, String sub) {
        String b = base == null ? "" : base.trim();
        String s = sub == null ? "" : sub.trim();
        String combined = (b + "/" + s).replaceAll("/+", "/");
        if (!combined.startsWith("/")) {
            combined = "/" + combined;
        }
        if (combined.length() > 1 && combined.endsWith("/")) {
            combined = combined.substring(0, combined.length() - 1);
        }
        return combined;
    }

    private record AreaDomain(String area, String domain) {
    }

    private static Class<?> unwrapProxyClass(Class<?> clazz) {
        Class<?> current = clazz;
        while (current != null && (current.getName().contains("_ClientProxy") || current.getName().contains("_Subclass"))) {
            current = current.getSuperclass();
        }
        return current == null ? clazz : current;
    }

    private static AreaDomain resolveResourceClassMapping(Class<?> clazz) {
        FunctionalMapping fm = findAnnotation(clazz, FunctionalMapping.class);
        if (fm != null && !fm.area().isBlank() && !fm.domain().isBlank()) {
            return new AreaDomain(fm.area().trim(), fm.domain().trim());
        }
        return null;
    }

    private static AreaDomain resolveMethodMapping(Method method) {
        FunctionalMapping fm = method.getAnnotation(FunctionalMapping.class);
        if (fm != null && !fm.area().isBlank() && !fm.domain().isBlank()) {
            return new AreaDomain(fm.area().trim(), fm.domain().trim());
        }
        return null;
    }

    private static AreaDomain resolveBaseResourceModelMapping(Class<?> clazz) {
        if (!BaseResource.class.isAssignableFrom(clazz)) {
            return null;
        }
        Class<?> modelClass = extractBaseResourceModelType(clazz);
        return modelClass == null ? null : resolveModelMapping(modelClass);
    }

    private static Class<?> extractBaseResourceModelType(Class<?> clazz) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            Type genericSuper = current.getGenericSuperclass();
            if (genericSuper instanceof ParameterizedType pt
                    && pt.getRawType() instanceof Class<?> raw
                    && BaseResource.class.isAssignableFrom(raw)) {
                Type[] args = pt.getActualTypeArguments();
                if (args.length > 0 && args[0] instanceof Class<?> modelCls
                        && UnversionedBaseModel.class.isAssignableFrom(modelCls)) {
                    return modelCls;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static AreaDomain resolveModelMapping(Class<?> modelClass) {
        FunctionalMapping fm = findAnnotation(modelClass, FunctionalMapping.class);
        if (fm != null && !fm.area().isBlank() && !fm.domain().isBlank()) {
            return new AreaDomain(fm.area().trim(), fm.domain().trim());
        }
        try {
            Object instance = modelClass.getDeclaredConstructor().newInstance();
            Method areaMethod = modelClass.getMethod("bmFunctionalArea");
            Method domainMethod = modelClass.getMethod("bmFunctionalDomain");
            Object area = areaMethod.invoke(instance);
            Object domain = domainMethod.invoke(instance);
            if (area != null && domain != null
                    && !area.toString().isBlank() && !domain.toString().isBlank()) {
                return new AreaDomain(area.toString().trim(), domain.toString().trim());
            }
        } catch (Throwable ignored) {
            // Model has no no-arg constructor or legacy mapping methods.
        }
        return null;
    }

    private static List<Method> collectEndpointMethods(Class<?> clazz) {
        Set<Method> seen = new LinkedHashSet<>();
        for (Method m : clazz.getMethods()) {
            if (!m.isSynthetic() && !m.isBridge() && m.getDeclaringClass() != Object.class) {
                seen.add(m);
            }
        }
        for (Method m : clazz.getDeclaredMethods()) {
            if (!m.isSynthetic() && !m.isBridge()) {
                seen.add(m);
            }
        }
        return new ArrayList<>(seen);
    }

    private static String resolveHttpMethod(Method method) {
        if (method.isAnnotationPresent(GET.class)) return HttpMethod.GET;
        if (method.isAnnotationPresent(POST.class)) return HttpMethod.POST;
        if (method.isAnnotationPresent(PUT.class)) return HttpMethod.PUT;
        if (method.isAnnotationPresent(DELETE.class)) return HttpMethod.DELETE;
        if (method.isAnnotationPresent(PATCH.class)) return HttpMethod.PATCH;
        for (Annotation ann : method.getAnnotations()) {
            HttpMethod meta = ann.annotationType().getAnnotation(HttpMethod.class);
            if (meta != null && !meta.value().isBlank()) {
                return meta.value().toUpperCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static String resolveAction(FunctionalAction actionAnn, String fullPath, String httpMethod) {
        if (actionAnn != null && actionAnn.value() != null && !actionAnn.value().isBlank()) {
            String value = actionAnn.value().trim();
            return "list".equalsIgnoreCase(value) ? "LIST" : value;
        }
        String lowerPath = fullPath == null ? "" : fullPath.toLowerCase(Locale.ROOT);
        if (lowerPath.contains("/list")) return "LIST";
        if (lowerPath.contains("/create")) return "CREATE";
        if (lowerPath.contains("/update")) return "UPDATE";
        if (lowerPath.contains("/delete")) return "DELETE";
        if (httpMethod == null) return null;
        return switch (httpMethod.toUpperCase(Locale.ROOT)) {
            case "GET" -> "VIEW";
            case "POST" -> "CREATE";
            case "PUT", "PATCH" -> "UPDATE";
            case "DELETE" -> "DELETE";
            default -> httpMethod.toUpperCase(Locale.ROOT);
        };
    }

    private static <A extends Annotation> A findAnnotation(Class<?> clazz, Class<A> annotationType) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            A ann = current.getAnnotation(annotationType);
            if (ann != null) {
                return ann;
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static Set<String> ensureAreaDomain(Map<String, Map<String, Set<String>>> vocab, String area, String domain) {
        Objects.requireNonNull(area, "area");
        Objects.requireNonNull(domain, "domain");
        return vocab.computeIfAbsent(area, k -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER))
                .computeIfAbsent(domain, k -> new TreeSet<>(String.CASE_INSENSITIVE_ORDER));
    }
}
