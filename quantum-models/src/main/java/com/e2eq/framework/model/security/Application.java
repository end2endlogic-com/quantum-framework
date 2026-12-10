package com.e2eq.framework.model.security;

import com.e2eq.framework.model.persistent.base.FullBaseModel;
import com.e2eq.ontology.annotations.OntologyClass;
import dev.morphia.annotations.Entity;
import io.quarkus.runtime.annotations.RegisterForReflection;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.util.ArrayList;
import java.util.List;

@Entity("application")
@RegisterForReflection
@Data
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@OntologyClass(id = "Application")

public class Application extends FullBaseModel {

   /**
    * The roles a binding for this application may carry. Empty means the application declares
    * none yet and is resolved on the legacy realm-assignment path.
    */
   protected List<ApplicationRole> roles = new ArrayList<>();

   /** Declared roles a tenant's owner receives when the application is installed for the tenant. */
   protected List<String> ownerRoles = new ArrayList<>();

   /** Declared roles an invite grants when it names none. */
   protected List<String> memberRoles = new ArrayList<>();

   /** Where the application's tenants live. */
   protected ApplicationTenancy tenancy;

   /** {@link #authorizationDecisions} value: the issuer holds the policies and decides (the default). */
   public static final String DECISIONS_DELEGATED = "delegated";
   /** {@link #authorizationDecisions} value: the application holds its own policies and decides. */
   public static final String DECISIONS_LOCAL = "local";

   /**
    * Where the application declares its access is decided: {@code delegated} (unset means this) when the
    * issuer holds its policies, {@code local} when the application holds and evaluates them itself
    * ({@code quantum.authorization.decisions=local}). A local declaration's roles need no policy in the
    * issuer. The running application stays the authority on what it does
    * ({@code GET /system/permissions/decisions}).
    */
   protected String authorizationDecisions;

   /** Functional domains borrowed from other applications' vocabularies. */
   protected List<VocabularyReference> uses = new ArrayList<>();

   // Catalog and delivery fields. All optional: rows and packs written before them still load.

   /** Semantic application version (not {@code version}, which BaseModel uses for optimistic locking). */
   protected String appVersion;

   /** What the application does, in a sentence or two, as a launch pad shows it. Public. */
   protected String description;

   /**
    * The application's documentation, an absolute {@code https} or {@code http} URL. Public; the
    * public catalog leaves out any other value (see {@link ApplicationCatalogEntry#of}).
    */
   protected String documentationUrl;

   /** The organization or team that owns the application. Not part of the public catalog. */
   protected String owner;

   /** Unset means not catalogued. */
   protected ApplicationLifecycleState lifecycleState;

   /** The application's pack versions. Not part of the public catalog. */
   protected List<String> packRefs = new ArrayList<>();

   /** Entry URL per deployment environment. */
   protected List<ApplicationLaunchAddress> launchAddresses = new ArrayList<>();

   /** How a signed-out visitor signs in. */
   protected ApplicationSignInRoute signInRoute;

   @Override
   public String bmFunctionalArea() {
      return "SECURITY";
   }

   @Override
   public String bmFunctionalDomain() {
      return "APPLICATION";
   }
}
