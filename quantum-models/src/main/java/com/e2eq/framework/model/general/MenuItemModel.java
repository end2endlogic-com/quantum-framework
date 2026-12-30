package com.e2eq.framework.model.general;

import com.e2eq.framework.model.persistent.base.BaseModel;
import com.e2eq.framework.model.security.page.PermissionExpr;
import dev.morphia.annotations.Entity;
import io.quarkus.runtime.annotations.RegisterForReflection;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.ArrayList;
import java.util.List;

@Data
@Entity
@RegisterForReflection
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class MenuItemModel extends BaseModel {

   /**
    * @deprecated Prefer binding menu visibility via {@link #pageIntentionId} or
    *             {@link #requiredPermission} so UI navigation derives from Quantum policies
    *             instead of hardcoded role/identity names.
    */
   @Deprecated
   protected List<String> allowedIdentities=new ArrayList<>();

   /** Optional link to a registered {@code PageIntention.id} governing this menu item. */
   protected String pageIntentionId;

   /** Optional direct {@link PermissionExpr} evaluated against {@code RuleContext} / access snapshot. */
   protected PermissionExpr requiredPermission;

    @Override
    public String bmFunctionalArea() {
        return "SYSTEM";
    }

    @Override
    public String bmFunctionalDomain() {
        return "MENU";
    }
}
