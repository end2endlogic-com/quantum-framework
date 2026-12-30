package com.e2eq.framework.rest.security;

import com.e2eq.framework.model.security.page.PageIntention;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Runtime registry of {@link PageIntention} definitions discovered from:
 * <ol>
 *   <li>CDI {@link PageIntentionContributor} beans</li>
 *   <li>Classpath {@value #MANIFEST_RESOURCE} JSON manifests (array of {@link PageIntention})</li>
 * </ol>
 *
 * <p>Shared by {@code PermissionResource} ({@code /system/permissions/pages}) and
 * {@code McpSecurityTools} so both HTTP clients/UIs and AI agents observe the exact same
 * page contracts.
 */
@ApplicationScoped
public class PageIntentionRegistry {

    public static final String MANIFEST_RESOURCE = "META-INF/quantum/page-intentions.json";

    private static final TypeReference<List<PageIntention>> PAGE_LIST_TYPE = new TypeReference<>() {};

    @Inject
    Instance<PageIntentionContributor> contributors;

    @Inject
    ObjectMapper objectMapper;

    private final Map<String, PageIntention> programmatic = new LinkedHashMap<>();

    public PageIntentionRegistry() {
    }

    /** Programmatic registration helper (useful for tests or dynamic startup hooks). */
    public void register(PageIntention page) {
        if (page != null && page.getId() != null && !page.getId().isBlank()) {
            programmatic.put(page.getId().trim().toLowerCase(Locale.ROOT), page);
        }
    }

    public List<PageIntention> all() {
        Map<String, PageIntention> merged = new LinkedHashMap<>();
        for (PageIntention page : loadClasspathManifests()) {
            if (page != null && page.getId() != null && !page.getId().isBlank()) {
                merged.put(page.getId().trim().toLowerCase(Locale.ROOT), page);
            }
        }
        if (contributors != null) {
            for (PageIntentionContributor contributor : contributors) {
                if (contributor == null) continue;
                Collection<PageIntention> pages = contributor.pageIntentions();
                if (pages == null) continue;
                for (PageIntention page : pages) {
                    if (page != null && page.getId() != null && !page.getId().isBlank()) {
                        merged.put(page.getId().trim().toLowerCase(Locale.ROOT), page);
                    }
                }
            }
        }
        merged.putAll(programmatic);
        return Collections.unmodifiableList(new ArrayList<>(merged.values()));
    }

    public Optional<PageIntention> findById(String pageId) {
        if (pageId == null || pageId.isBlank()) {
            return Optional.empty();
        }
        String key = pageId.trim().toLowerCase(Locale.ROOT);
        for (PageIntention page : all()) {
            if (page.getId() != null && page.getId().trim().toLowerCase(Locale.ROOT).equals(key)) {
                return Optional.of(page);
            }
        }
        return Optional.empty();
    }

    private List<PageIntention> loadClasspathManifests() {
        List<PageIntention> out = new ArrayList<>();
        ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
        try {
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            if (cl == null) cl = PageIntentionRegistry.class.getClassLoader();
            Enumeration<URL> resources = cl.getResources(MANIFEST_RESOURCE);
            while (resources.hasMoreElements()) {
                URL url = resources.nextElement();
                try (InputStream in = url.openStream()) {
                    List<PageIntention> parsed = mapper.readValue(in, PAGE_LIST_TYPE);
                    if (parsed != null) {
                        out.addAll(parsed);
                    }
                } catch (IOException e) {
                    Log.warnf(e, "Failed to parse %s from %s", MANIFEST_RESOURCE, url);
                }
            }
        } catch (IOException e) {
            Log.warnf(e, "Failed to scan classpath for %s", MANIFEST_RESOURCE);
        }
        return out;
    }
}
