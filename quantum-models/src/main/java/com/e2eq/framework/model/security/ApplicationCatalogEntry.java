package com.e2eq.framework.model.security;

import io.quarkus.runtime.annotations.RegisterForReflection;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Objects;

/**
 * The public, signed-out view of an {@link Application}: what a launch pad shows before sign-in.
 * It is a separate type so nothing else on the record (roles, tenancy, owner, packs, callback
 * allowlist, launch addresses, data domain, audit) can reach an unauthenticated caller by
 * accident. Launch addresses name every environment an application runs in, and the framework
 * has no key that says which environment the serving instance is, so they are not public; the
 * sign-in route's entry URL is where a launch pad sends the user.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@RegisterForReflection
public class ApplicationCatalogEntry {

   protected String refName;
   protected String displayName;
   protected String appVersion;
   protected String description;
   /** Only an absolute {@code https}/{@code http} URL with a host: a launch pad renders it as a link. */
   protected String documentationUrl;
   protected ApplicationLifecycleState lifecycleState;
   protected SignIn signIn;

   /** The sign-in route without its callback allowlist. */
   @Data
   @Builder
   @NoArgsConstructor
   @AllArgsConstructor
   @RegisterForReflection
   public static class SignIn {
      protected String clientId;
      protected String applicationEntryUrl;
      protected String authorizationPath;
   }

   /** Whether the application belongs in the public catalog: a lifecycle state that is catalogued. */
   public static boolean catalogued(Application application) {
      return application != null && application.getRefName() != null
         && application.getLifecycleState() != null && application.getLifecycleState().catalogued();
   }

   /**
    * {@code url} when it is an absolute {@code https} or {@code http} URL with a host, else null. The entry is
    * served to signed-out visitors and rendered as a link, so a {@code javascript:}, {@code data:}, relative or
    * malformed value never reaches it.
    */
   static String linkOrNull(String url) {
      if (url == null || url.isBlank()) {
         return null;
      }
      try {
         java.net.URI uri = new java.net.URI(url.trim());
         String scheme = uri.getScheme();
         boolean web = "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme);
         return web && uri.getHost() != null && !uri.getHost().isBlank() ? uri.toString() : null;
      } catch (java.net.URISyntaxException e) {
         return null;
      }
   }

   public static ApplicationCatalogEntry of(Application application) {
      Objects.requireNonNull(application, "application");
      ApplicationSignInRoute route = application.getSignInRoute();
      return ApplicationCatalogEntry.builder()
         .refName(application.getRefName())
         .displayName(application.getDisplayName())
         .appVersion(application.getAppVersion())
         .description(application.getDescription())
         .documentationUrl(linkOrNull(application.getDocumentationUrl()))
         .lifecycleState(application.getLifecycleState())
         .signIn(route == null ? null : SignIn.builder()
            .clientId(route.getClientId())
            .applicationEntryUrl(route.getApplicationEntryUrl())
            .authorizationPath(route.getAuthorizationPath())
            .build())
         .build();
   }
}
