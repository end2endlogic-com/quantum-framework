package com.e2eq.framework.model.security;

import com.e2eq.framework.annotations.CanonicalRefName;
import dev.morphia.annotations.Entity;
import io.quarkus.runtime.annotations.RegisterForReflection;
import com.e2eq.framework.model.persistent.base.FullBaseModel;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.NotNull;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.util.ArrayList;
import java.util.List;

@Entity("policy")
@RegisterForReflection
@Data
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@CanonicalRefName(legacy = {"defaultAnonymousPolicy"})
public class Policy extends FullBaseModel {
   public enum PrincipalType {
      ROLE,
      USER;
      String value;
      PrincipalType() {
         this.value = this.name();
      }
      public String toString() {
         return this.value;
      }
   }

   /** Application whose authorization vocabulary this policy targets; {@code *} means every application. */
   protected String applicationId;
   /** Operating realm this policy targets; {@code *} means every realm. Policies remain centrally stored. */
   protected String realmRefName;
   /** Null preserves legacy persisted policies as RULES. */
   protected PolicyKind kind;
   protected PolicyBaseline baseline;

   public PolicyKind getKind() { return kind == null ? PolicyKind.RULES : kind; }

   @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
   @JsonProperty(value = "warnings", access = JsonProperty.Access.READ_ONLY)
   protected transient List<PolicyFinding> warnings;

   protected @NotNull String principalId;
   protected PrincipalType principalType = PrincipalType.ROLE;
   protected String description;
   protected List<Rule> rules = new ArrayList<>();

   // Non-persistent response metadata: policy source remains invisible to Morphia
   // persistence, but must be visible to API clients so built-in policies are
   // auditable instead of looking like hidden fail-open behavior.
   @JsonProperty("policySource")
   protected transient String policySource;


   @Override
   public String bmFunctionalArea() {
      return "SECURITY";
   }

   @Override
   public String bmFunctionalDomain() {
      return "POLICY";
   }


}
