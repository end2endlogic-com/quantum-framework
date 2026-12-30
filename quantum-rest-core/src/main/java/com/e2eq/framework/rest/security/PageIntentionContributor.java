package com.e2eq.framework.rest.security;

import com.e2eq.framework.model.security.page.PageIntention;

import java.util.List;

/**
 * SPI for application modules to register their UI {@link PageIntention} contracts with the
 * runtime {@link PageIntentionRegistry}.
 *
 * <p>Applications may also declare page intentions declaratively via classpath JSON at
 * {@code META-INF/quantum/page-intentions.json}.
 */
public interface PageIntentionContributor {

    List<PageIntention> pageIntentions();
}
