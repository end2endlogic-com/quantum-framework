// Run: java -cp <javaparser-core.jar> scripts/SystemApiInventory.java <repo-root>
// Source-only inventory: production JAX-RS classes, including inherited endpoints.
import com.github.javaparser.*;
import com.github.javaparser.ast.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

class SystemApiInventory {
    record Type(ClassOrInterfaceDeclaration node, Path file, CompilationUnit unit) {}
    record Endpoint(MethodDeclaration method, MethodDeclaration route, Type owner) {}
    static Map<String,Type> types = new TreeMap<>();
    static List<String> verbs = List.of("GET","POST","PUT","DELETE","PATCH","HEAD","OPTIONS");
    static Optional<AnnotationExpr> ann(NodeWithAnnotations<?> n, String name) { return n.getAnnotationByName(name); }
    static String value(NodeWithAnnotations<?> n, String name) {
        return ann(n,name).filter(a -> a.isSingleMemberAnnotationExpr())
            .map(a -> a.asSingleMemberAnnotationExpr().getMemberValue().toString().replace("\"", "")).orElse("");
    }
    static Type parent(Type t) {
        if(t.node.getExtendedTypes().isEmpty()) return null;
        String n=t.node.getExtendedTypes().get(0).getNameWithScope();
        if(types.containsKey(n)) return types.get(n);
        for(var i:t.unit.getImports()) if(i.getNameAsString().endsWith("."+n) && types.containsKey(i.getNameAsString())) return types.get(i.getNameAsString());
        String same=t.unit.getPackageDeclaration().map(p->p.getNameAsString()+".").orElse("")+n;
        return types.get(same);
    }
    static String key(MethodDeclaration m) { return m.getNameAsString()+"/"+m.getParameters().size(); }
    static Map<String,Endpoint> methods(Type t) {
        Type p=parent(t);
        Map<String,Endpoint> result=p==null?new LinkedHashMap<>():new LinkedHashMap<>(methods(p));
        for(var m:t.node.getMethods()) {
            if(!m.isPublic()) continue;
            String k=key(m); Endpoint old=result.get(k);
            boolean routed=verbs.stream().anyMatch(v->ann(m,v).isPresent());
            if(routed) result.put(k,new Endpoint(m,m,t));
            else if(old!=null) result.put(k,new Endpoint(m,old.route,t));
        }
        return result;
    }
    static String classRoles(Type t) {
        String roles=value(t.node,"RolesAllowed");
        return !roles.isEmpty()?roles:parent(t)==null?"":classRoles(parent(t));
    }
    static String reason(String cls,String method,boolean system,String roles) {
        if(system) {
            if(method.startsWith("delete")) return "Platform catalog deletion (all aliases).";
            if(method.equals("ensureIndexes")) return "Operator index maintenance in an arbitrary realm.";
            if(method.equals("accessible")) return "Discovers arbitrary users' realm access across the catalog.";
            if(method.equals("setAccountType")) return "Changes platform identity classification, including SYSTEM.";
            if(method.equals("privilegedList")) return "Unscoped cross-tenant organization directory.";
            return "Platform provisioning or lifecycle maintenance across selectable realms.";
        }
        if(cls.equals("UserRealmRoleResource")) return "Selected-realm policy and row filters; omitted realm means caller realm.";
        if(cls.equals("PolicyResource")) return "Mixed scoped/platform policy API; application/realm admission and row policy remain authoritative.";
        if((cls.equals("ApplicationResource")||cls.equals("RealmResource")) && method.equals("save")) return "Mixed create/update route retained under policy to preserve own-application/realm updates.";
        if(cls.equals("RealmResource")&&method.equals("possibleImpersonationRealms")) return "Self-service enumeration of the authenticated caller's allowed realms.";
        if(!roles.isEmpty()) return "Existing coarse roles ("+roles+"); no new system gate on this scoped or protocol surface.";
        return "Scoped data, self-service, protocol or metadata operation; existing policy/authentication contract retained.";
    }
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]);
        StaticJavaParser.getParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        try(var paths=Files.walk(root)) {
            for(Path f:paths.filter(f->f.toString().contains("/src/main/java/")&&f.toString().endsWith(".java")&&!f.toString().contains("/target/")).toList()) {
                CompilationUnit u=StaticJavaParser.parse(f);
                for(var n:u.findAll(ClassOrInterfaceDeclaration.class)) {
                    if(n.isInterface()||!n.isTopLevelType()) continue;
                    types.put(u.getPackageDeclaration().map(p->p.getNameAsString()+".").orElse("")+n.getNameAsString(), new Type(n,root.relativize(f),u));
                }
            }
        }
        var lines=new ArrayList<String>(); int count=0, gated=0;
        for(Type t:types.values()) {
            if(ann(t.node,"Path").isEmpty()||t.node.isAbstract()) continue;
            String base=value(t.node,"Path");
            for(Endpoint e:methods(t).values()) {
                String roles=value(e.method,"RolesAllowed");
                if(roles.isEmpty()) roles=classRoles(t);
                boolean system=roles.replaceAll("[{}\\s]","").equals("system");
                String route=("/"+base+"/"+value(e.route,"Path")).replaceAll("/+","/").replaceAll("/$", "");
                for(String verb:verbs) if(ann(e.route,verb).isPresent()) {
                    count++; if(system) gated++;
                    lines.add("| "+verb+" `"+route+"` | "+(system?"yes":"no")+" | "+reason(t.node.getNameAsString(),e.method.getNameAsString(),system,roles)+" | `"+t.file+"` / `"+e.method.getNameAsString()+"` |");
                }
            }
        }
        Collections.sort(lines);
        System.out.println("<!-- Generated endpoint table; regenerate with scripts/SystemApiInventory.java. -->\n");
        System.out.println(count+" endpoint bindings; "+gated+" effective system-only bindings (including inherited index routes).\n");
        System.out.println("| Method + path | System annotation | Reason | Resource / method |\n|---|---|---|---|");
        lines.forEach(System.out::println);
    }
}
