
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import com.sun.source.doctree.DeprecatedTree;
import com.sun.source.doctree.DocCommentTree;
import com.sun.source.doctree.DocTree;
import com.sun.source.doctree.ParamTree;
import com.sun.source.doctree.ReturnTree;
import com.sun.source.doctree.SeeTree;
import com.sun.source.doctree.ThrowsTree;
import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeParameterTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.DocTrees;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.Trees;

public final class ApiDocGenerator {

    private ApiDocGenerator() {
    }

    private static final class LibraryInfo {
        String name = "unknown";
        String version = "unknown";
        String javaTarget = "unknown";
        String gitSha = "unknown";
        String generatedAt = LocalDate.now().toString();
    }

    private static final class DeprecatedInfo {
        String message;
        String since;
        boolean forRemoval;
    }

    private static final class TypeParamInfo {
        String name;
        List<String> bounds = new ArrayList<>();
    }

    private static final class ParamInfo {
        String name;
        String type;
        String javadoc;
        String nullability = "unspecified";
    }

    private static final class ThrowInfo {
        String type;
        String condition;
    }

    private static final class ConstructorInfo {
        String signature;
        String javadocSummary;
        String since;
        DeprecatedInfo deprecated;
        List<ParamInfo> params = new ArrayList<>();
        List<ThrowInfo> throwsList = new ArrayList<>();
    }

    private static final class MethodInfo {
        String name;
        String kind;
        List<String> modifiers = new ArrayList<>();
        String signature;
        String returnType;
        List<TypeParamInfo> typeParams = new ArrayList<>();
        List<ParamInfo> params = new ArrayList<>();
        List<ThrowInfo> throwsList = new ArrayList<>();
        String since;
        DeprecatedInfo deprecated;
        String javadocSummary;
        String returns;
        List<String> contract = new ArrayList<>();
        String performance;
        List<String> examples = new ArrayList<>();
        List<String> seeAlso = new ArrayList<>();
        int order;
    }

    private static final class FieldInfo {
        String name;
        boolean enumConstant;
        List<String> modifiers = new ArrayList<>();
        String type;
        String value;
        String javadocSummary;
    }

    private static final class TypeInfo {
        String fqn;
        String name;
        String kind;
        List<String> modifiers = new ArrayList<>();
        String since;
        DeprecatedInfo deprecated;
        String javadocSummary;
        String threadSafety = "unspecified";
        String nullability = "unspecified";
        List<TypeParamInfo> typeParams = new ArrayList<>();
        List<String> extendsTypes = new ArrayList<>();
        List<String> implementsTypes = new ArrayList<>();
        List<String> permitsTypes = new ArrayList<>();
        // Public types through which a non-public supertype's members are inherited; empty for public types.
        List<String> exposedThrough = new ArrayList<>();
        List<ConstructorInfo> constructors = new ArrayList<>();
        List<MethodInfo> methods = new ArrayList<>();
        List<FieldInfo> fields = new ArrayList<>();
        int order;
    }

    private record TypeDecl(String fqn, UnitData unit, ClassTree tree, String enclosingFqn, boolean visible) {
    }

    private static final class PackageInfoData {
        String name;
        String summary;
        List<TypeInfo> types = new ArrayList<>();
    }

    private static final class UnitData {
        CompilationUnitTree unit;
        Path path;
        String source;
        String packageName;
        Map<String, String> explicitImports = new LinkedHashMap<>();
        List<String> wildcardImports = new ArrayList<>();
    }

    private static final class DocInfo {
        String summary;
        String since;
        String deprecatedMessage;
        String returns;
        Map<String, String> paramDocs = new LinkedHashMap<>();
        Map<String, String> throwsDocs = new LinkedHashMap<>();
        List<String> throwsOrder = new ArrayList<>();
        List<String> seeAlso = new ArrayList<>();
        List<String> contract = new ArrayList<>();
        String performance;
        boolean inheritsDocumentation;
    }

    private static final int MAX_FIELD_VALUE_LENGTH = 160;

    private static int methodOrder;

    // Non-public types (fqn -> public subtypes) whose members are public API inherited by public types,
    // such as the package-private DAO capability interfaces behind CrudDao.
    private static Map<String, List<String>> exposedNonPublicTypes = Map.of();

    public static void main(final String[] args) throws Exception {
        final Path sourceRoot = args.length > 0 ? Path.of(args[0]) : Path.of("src/main/java");
        final Path markdownOut = args.length > 1 ? Path.of(args[1]) : Path.of("./docs/ai/API.md");
        final Path jsonOut = args.length > 2 ? Path.of(args[2]) : Path.of("./docs/ai/api-index.json");
        final Path pomPath = args.length > 3 ? Path.of(args[3]) : Path.of("pom.xml");

        final LibraryInfo library = readLibraryInfo(pomPath);
        library.gitSha = readGitSha(pomPath, sourceRoot);
        final List<Path> javaFiles = listJavaFiles(sourceRoot);
        if (javaFiles.isEmpty()) {
            throw new IllegalStateException("No Java source files under " + sourceRoot);
        }

        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("No system Java compiler");
        }

        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        final StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);
        final Iterable<? extends JavaFileObject> files = fileManager.getJavaFileObjectsFromPaths(javaFiles);
        final JavacTask task = (JavacTask) compiler.getTask(new StringWriter(), fileManager, diagnostics, List.of("-proc:none", "-Xlint:none"), null, files);

        final List<CompilationUnitTree> parsedUnits = new ArrayList<>();
        for (final CompilationUnitTree unit : task.parse()) {
            parsedUnits.add(unit);
        }
        try {
            task.analyze();
        } catch (final Throwable ignored) {
        }
        fileManager.close();

        final DocTrees docTrees = DocTrees.instance(task);
        final Trees trees = Trees.instance(task);
        final Elements elements = task.getElements();
        final Types types = task.getTypes();
        final SourcePositions sourcePositions = trees.getSourcePositions();

        final Map<String, PackageInfoData> packageMap = new LinkedHashMap<>();
        final Map<String, Map<String, String>> typesByPackage = new LinkedHashMap<>();
        final Map<String, String> allTypes = new LinkedHashMap<>();
        final List<UnitData> units = new ArrayList<>();

        for (final CompilationUnitTree unit : parsedUnits) {
            final UnitData ud = new UnitData();
            ud.unit = unit;
            ud.path = Path.of(unit.getSourceFile().toUri());
            ud.source = readFile(ud.path);
            ud.packageName = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
            packageMap.computeIfAbsent(ud.packageName, k -> {
                final PackageInfoData p = new PackageInfoData();
                p.name = k;
                return p;
            });

            for (final ImportTree it : unit.getImports()) {
                if (it.isStatic()) {
                    continue;
                }
                final String q = it.getQualifiedIdentifier().toString();
                if (q.endsWith(".*")) {
                    ud.wildcardImports.add(q.substring(0, q.length() - 2));
                } else {
                    final int idx = q.lastIndexOf('.');
                    if (idx > 0) {
                        ud.explicitImports.put(q.substring(idx + 1), q);
                    }
                }
            }

            if ("package-info.java".equals(ud.path.getFileName().toString()) && unit.getPackage() != null) {
                final DocInfo d = readDoc(docTrees, TreePath.getPath(unit, unit.getPackage()));
                if (d != null && !isBlank(d.summary)) {
                    packageMap.get(ud.packageName).summary = d.summary;
                }
            }

            for (final Tree t : unit.getTypeDecls()) {
                if (t instanceof ClassTree ct) {
                    final String simple = ct.getSimpleName().toString();
                    if (!simple.isEmpty()) {
                        final String fqn = ud.packageName.isEmpty() ? simple : ud.packageName + "." + simple;
                        typesByPackage.computeIfAbsent(ud.packageName, k -> new LinkedHashMap<>()).put(simple, fqn);
                        allTypes.put(fqn, fqn);
                    }
                }
            }

            units.add(ud);
        }

        exposedNonPublicTypes = findExposedNonPublicTypes(units, typesByPackage, allTypes);

        int typeOrder = 0;
        methodOrder = 0;
        for (final UnitData ud : units) {
            for (final Tree t : ud.unit.getTypeDecls()) {
                if (t instanceof ClassTree ct) {
                    typeOrder = collectType(TreePath.getPath(ud.unit, ct), ud, null, null, packageMap, typesByPackage, allTypes, docTrees, sourcePositions,
                            elements, types, typeOrder);
                }
            }
        }

        final List<PackageInfoData> packages = new ArrayList<>(packageMap.values());
        packages.sort(Comparator.comparing(p -> p.name));
        for (final PackageInfoData p : packages) {
            p.types.sort(Comparator.comparingInt(t -> t.order));
        }

        Files.writeString(markdownOut, toMarkdown(library, packages), StandardCharsets.UTF_8);
        Files.writeString(jsonOut, toJson(library, packages), StandardCharsets.UTF_8);

        final long errors = diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).count();
        System.out.println("Generated " + markdownOut + " and " + jsonOut + " from " + javaFiles.size() + " files.");
        System.out.println("Diagnostics: " + diagnostics.getDiagnostics().size() + " (" + errors + " errors)");
    }

    private static int collectType(final TreePath typePath, final UnitData unitData, final TypeInfo parentType, final String enclosingFqn,
            final Map<String, PackageInfoData> packageMap, final Map<String, Map<String, String>> typesByPackage, final Map<String, String> allTypes,
            final DocTrees docTrees, final SourcePositions sourcePositions, final Elements elements, final Types types, final int startOrder) {
        int nextOrder = startOrder;
        final ClassTree classTree = (ClassTree) typePath.getLeaf();
        final String simpleName = classTree.getSimpleName().toString();
        final String fqn = typeFqn(unitData, enclosingFqn, simpleName);

        if (!isPublicType(classTree, parentType == null ? null : parentType.kind) && !exposedNonPublicTypes.containsKey(fqn)) {
            return nextOrder;
        }

        allTypes.putIfAbsent(fqn, fqn);

        final TypeInfo type = new TypeInfo();
        type.order = nextOrder++;
        type.fqn = fqn;
        type.name = simpleName;
        type.kind = mapTypeKind(classTree.getKind());
        type.modifiers = sortedModifiers(classTree.getModifiers(), parentType);
        type.typeParams = readTypeParams(classTree.getTypeParameters());
        type.exposedThrough = exposedNonPublicTypes.getOrDefault(fqn, List.of());

        // javac records the supertypes of an interface in its implements clause.
        final List<String> superInterfaces = classTree.getImplementsClause().stream().map(tree -> normalize(tree.toString())).toList();
        if (classTree.getExtendsClause() != null) {
            type.extendsTypes.add(normalize(classTree.getExtendsClause().toString()));
        }
        if (classTree.getKind() == Tree.Kind.INTERFACE || classTree.getKind() == Tree.Kind.ANNOTATION_TYPE) {
            type.extendsTypes.addAll(superInterfaces);
        } else {
            type.implementsTypes.addAll(superInterfaces);
        }
        classTree.getPermitsClause().forEach(tree -> type.permitsTypes.add(normalize(tree.toString())));
        type.nullability = inferNullability(classTree.getModifiers().getAnnotations(), "");

        final DocInfo typeDoc = readDoc(docTrees, typePath);
        if (typeDoc != null) {
            type.javadocSummary = typeDoc.summary;
            type.since = typeDoc.since;
        }
        type.deprecated = readDeprecated(classTree.getModifiers(), typeDoc);

        final List<VariableTree> instanceFields = classTree.getMembers()
                .stream()
                .filter(VariableTree.class::isInstance)
                .map(VariableTree.class::cast)
                .filter(field -> field.getType() != null && !field.getModifiers().getFlags().contains(Modifier.STATIC))
                .toList();

        for (final Tree member : classTree.getMembers()) {
            if (member instanceof VariableTree varTree) {
                if (!isPublicField(varTree, classTree)) {
                    continue;
                }
                final FieldInfo field = new FieldInfo();
                field.name = varTree.getName().toString();
                field.enumConstant = isEnumConstant(varTree, classTree);
                field.type = normalize(varTree.getType() == null ? "" : varTree.getType().toString());
                field.modifiers = sortedModifiers(varTree.getModifiers(), null);
                if ("interface".equals(type.kind) || "annotation".equals(type.kind)) {
                    // Interface fields are implicitly public static final.
                    field.modifiers = List.of("public", "static", "final");
                }
                if (!field.enumConstant) {
                    field.value = readFieldValue(varTree.getInitializer());
                }
                final DocInfo fieldDoc = readDoc(docTrees, new TreePath(typePath, varTree));
                if (fieldDoc != null) {
                    field.javadocSummary = fieldDoc.summary;
                }
                type.fields.add(field);
            } else if (member instanceof MethodTree methodTree) {
                if (isConstructor(methodTree, classTree)) {
                    if (isImplicitConstructor(unitData, sourcePositions, methodTree, classTree)) {
                        continue;
                    }

                    if (!isPublicConstructor(methodTree, classTree)) {
                        continue;
                    }
                    final DocInfo ctorDoc = readDoc(docTrees, new TreePath(typePath, methodTree));
                    final ConstructorInfo ctor = new ConstructorInfo();
                    ctor.signature = readMethodSignature(unitData, sourcePositions, methodTree, classTree.getSimpleName().toString());
                    ctor.javadocSummary = ctorDoc == null ? null : ctorDoc.summary;
                    ctor.since = ctorDoc == null ? null : ctorDoc.since;
                    ctor.deprecated = readDeprecated(methodTree.getModifiers(), ctorDoc);
                    ctor.params = readParams(methodTree, ctorDoc);
                    ctor.throwsList = readThrows(methodTree, ctorDoc, unitData, typesByPackage, allTypes, type);
                    type.constructors.add(ctor);
                } else {
                    if (!isPublicMethod(methodTree, classTree)) {
                        continue;
                    }
                    final DocInfo methodDoc = readMethodDoc(docTrees, new TreePath(typePath, methodTree), elements, types);
                    final MethodInfo method = new MethodInfo();
                    method.order = methodOrder++;
                    method.name = methodTree.getName().toString();
                    method.kind = methodTree.getModifiers().getFlags().contains(Modifier.STATIC) ? "static" : "instance";
                    method.modifiers = sortedModifiers(methodTree.getModifiers(), type);
                    method.signature = readMethodSignature(unitData, sourcePositions, methodTree, classTree.getSimpleName().toString());
                    method.returnType = normalize(methodTree.getReturnType() == null ? "void" : methodTree.getReturnType().toString());
                    method.typeParams = readTypeParams(methodTree.getTypeParameters());
                    method.params = readParams(methodTree, methodDoc);
                    method.throwsList = readThrows(methodTree, methodDoc, unitData, typesByPackage, allTypes, type);
                    if (methodDoc != null) {
                        method.javadocSummary = methodDoc.summary;
                        method.returns = methodDoc.returns;
                        method.since = methodDoc.since;
                        method.contract = methodDoc.contract;
                        method.performance = methodDoc.performance;
                        method.seeAlso = methodDoc.seeAlso;
                    }
                    method.deprecated = readDeprecated(methodTree.getModifiers(), methodDoc);
                    type.methods.add(method);
                }
            } else if (member instanceof ClassTree nested) {
                nextOrder = collectType(new TreePath(typePath, nested), unitData, type, fqn, packageMap, typesByPackage, allTypes, docTrees, sourcePositions,
                        elements, types, nextOrder);
            }
        }

        final boolean hasExplicitConstructor = classTree.getMembers()
                .stream()
                .filter(MethodTree.class::isInstance)
                .map(MethodTree.class::cast)
                .anyMatch(member -> isConstructor(member, classTree) && !isImplicitConstructor(unitData, sourcePositions, member, classTree));

        addGeneratedValueMembers(classTree, type, instanceFields, hasExplicitConstructor);

        final MethodTree builderConstructor = findBuilderConstructor(classTree);

        if (hasAnnotation(classTree.getModifiers(), "Builder") || builderConstructor != null) {
            final String builderName = simpleName + "Builder";
            addGeneratedMethod(type, "builder", "static", builderName, "public static " + builderName + " builder()", List.of());

            TypeInfo builderType = packageMap.get(unitData.packageName).types.stream()
                    .filter(candidate -> candidate.fqn.equals(fqn + "." + builderName))
                    .findFirst()
                    .orElse(null);

            if (builderType == null) {
                builderType = new TypeInfo();
                builderType.order = nextOrder++;
                builderType.fqn = fqn + "." + builderName;
                builderType.name = builderName;
                builderType.kind = "class";
                builderType.modifiers = List.of("public", "static");
                builderType.javadocSummary = "Builder generated by Lombok for {@code " + simpleName + "}.";
                packageMap.get(unitData.packageName).types.add(builderType);
                allTypes.putIfAbsent(builderType.fqn, builderType.fqn);
            }

            // With @Builder on a constructor, Lombok derives the builder properties from that
            // constructor's parameters rather than from the instance fields.
            final List<ParamInfo> builderProperties = builderConstructor == null
                    ? instanceFields.stream().map(field -> generatedParam(field.getName().toString(), normalize(field.getType().toString()))).toList()
                    : builderConstructor.getParameters()
                            .stream()
                            .map(param -> generatedParam(param.getName().toString(), normalize(param.getType().toString())))
                            .toList();

            for (final ParamInfo property : builderProperties) {
                addGeneratedMethod(builderType, property.name, "instance", builderName,
                        "public " + builderName + " " + property.name + "(" + property.type + " " + property.name + ")", List.of(property));
            }

            addGeneratedMethod(builderType, "build", "instance", simpleName, "public " + simpleName + " build()", List.of());
            addGeneratedMethod(builderType, "toString", "instance", "String", "public String toString()", List.of());
        }

        packageMap.get(unitData.packageName).types.add(type);
        return nextOrder;
    }

    private static boolean isPublicType(final ClassTree classTree, final String parentKind) {
        final Set<Modifier> flags = classTree.getModifiers().getFlags();
        if (flags.contains(Modifier.PUBLIC)) {
            return true;
        }
        if (parentKind == null) {
            return false;
        }
        if ("interface".equals(parentKind) || "annotation".equals(parentKind)) {
            return !flags.contains(Modifier.PRIVATE);
        }
        return false;
    }

    private static String typeFqn(final UnitData unitData, final String enclosingFqn, final String simpleName) {
        if (enclosingFqn != null) {
            return enclosingFqn + "." + simpleName;
        }
        return unitData.packageName.isEmpty() ? simpleName : unitData.packageName + "." + simpleName;
    }

    /**
     * Finds the non-public source types whose members are inherited by a visible type, such as a
     * package-private interface extended by a public one. Their public members are callable through
     * the public type, so they belong in the index even though the type itself cannot be named.
     */
    private static Map<String, List<String>> findExposedNonPublicTypes(final List<UnitData> units, final Map<String, Map<String, String>> typesByPackage,
            final Map<String, String> allTypes) {
        final Map<String, TypeDecl> decls = new LinkedHashMap<>();
        for (final UnitData ud : units) {
            for (final Tree t : ud.unit.getTypeDecls()) {
                if (t instanceof ClassTree ct) {
                    collectTypeDecls(ct, ud, null, null, true, decls);
                }
            }
        }
        decls.keySet().forEach(fqn -> allTypes.putIfAbsent(fqn, fqn));

        final Map<String, Set<String>> exposed = new LinkedHashMap<>();
        for (final TypeDecl decl : decls.values()) {
            if (!decl.visible()) {
                continue;
            }
            final Deque<TypeDecl> toVisit = new ArrayDeque<>(directSourceSupertypes(decl, decls, typesByPackage, allTypes));
            final Set<String> visited = new LinkedHashSet<>();
            while (!toVisit.isEmpty()) {
                final TypeDecl supertype = toVisit.removeFirst();
                if (supertype.visible() || !visited.add(supertype.fqn())) {
                    continue;
                }
                exposed.computeIfAbsent(supertype.fqn(), k -> new LinkedHashSet<>()).add(decl.fqn());
                toVisit.addAll(directSourceSupertypes(supertype, decls, typesByPackage, allTypes));
            }
        }

        final Map<String, List<String>> out = new LinkedHashMap<>();
        exposed.forEach((fqn, subtypes) -> out.put(fqn, subtypes.stream().sorted().toList()));
        return out;
    }

    private static void collectTypeDecls(final ClassTree classTree, final UnitData unitData, final String enclosingFqn, final String parentKind,
            final boolean parentVisible, final Map<String, TypeDecl> out) {
        final String simpleName = classTree.getSimpleName().toString();
        if (simpleName.isEmpty()) {
            return;
        }
        final String fqn = typeFqn(unitData, enclosingFqn, simpleName);
        final boolean visible = parentVisible && isPublicType(classTree, parentKind);
        out.put(fqn, new TypeDecl(fqn, unitData, classTree, enclosingFqn, visible));

        for (final Tree member : classTree.getMembers()) {
            if (member instanceof ClassTree nested) {
                collectTypeDecls(nested, unitData, fqn, mapTypeKind(classTree.getKind()), visible, out);
            }
        }
    }

    private static List<TypeDecl> directSourceSupertypes(final TypeDecl decl, final Map<String, TypeDecl> decls,
            final Map<String, Map<String, String>> typesByPackage, final Map<String, String> allTypes) {
        final List<Tree> supertypeTrees = new ArrayList<>(decl.tree().getImplementsClause());
        if (decl.tree().getExtendsClause() != null) {
            supertypeTrees.add(decl.tree().getExtendsClause());
        }

        final List<TypeDecl> out = new ArrayList<>();
        for (final Tree supertypeTree : supertypeTrees) {
            final Tree rawType = supertypeTree instanceof ParameterizedTypeTree parameterized ? parameterized.getType() : supertypeTree;
            final String resolved = resolveSourceType(normalize(rawType.toString()), decl, typesByPackage, allTypes);
            if (resolved != null && decls.containsKey(resolved)) {
                out.add(decls.get(resolved));
            }
        }
        return out;
    }

    private static String resolveSourceType(final String name, final TypeDecl context, final Map<String, Map<String, String>> typesByPackage,
            final Map<String, String> allTypes) {
        if (isBlank(name)) {
            return null;
        }
        if (allTypes.containsKey(name)) {
            return name;
        }

        final int dot = name.indexOf('.');
        final String first = dot < 0 ? name : name.substring(0, dot);
        final String rest = dot < 0 ? "" : name.substring(dot);
        final UnitData ud = context.unit();
        final List<String> candidates = new ArrayList<>();

        for (String enclosing = context.enclosingFqn(); enclosing != null; enclosing = enclosing.lastIndexOf('.') < 0 ? null
                : enclosing.substring(0, enclosing.lastIndexOf('.'))) {
            candidates.add(enclosing + "." + name);
        }
        if (ud.explicitImports.containsKey(first)) {
            candidates.add(ud.explicitImports.get(first) + rest);
        }
        final Map<String, String> inPackage = typesByPackage.get(ud.packageName);
        if (inPackage != null && inPackage.containsKey(first)) {
            candidates.add(inPackage.get(first) + rest);
        }
        for (final String wildcardImport : ud.wildcardImports) {
            candidates.add(wildcardImport + "." + name);
        }

        return candidates.stream().filter(allTypes::containsKey).findFirst().orElse(null);
    }

    private static boolean isEnumConstant(final VariableTree varTree, final ClassTree owner) {
        // An enum cannot be instantiated explicitly, so a field initialized by `new <Enum>(...)` is one of its constants.
        return owner.getKind() == Tree.Kind.ENUM && varTree.getInitializer() instanceof NewClassTree newClass
                && simpleName(normalize(newClass.getIdentifier().toString())).equals(owner.getSimpleName().toString());
    }

    private static String readFieldValue(final ExpressionTree initializer) {
        // Lambdas, anonymous classes and long expressions are implementation, not API.
        if (initializer == null || initializer instanceof LambdaExpressionTree
                || (initializer instanceof NewClassTree newClass && newClass.getClassBody() != null)) {
            return null;
        }
        final String value = normalize(initializer.toString());
        return value == null || value.length() > MAX_FIELD_VALUE_LENGTH ? null : value;
    }

    private static boolean isConstructor(final MethodTree methodTree, final ClassTree owner) {
        return methodTree.getReturnType() == null;
    }

    private static MethodTree findBuilderConstructor(final ClassTree classTree) {
        return classTree.getMembers()
                .stream()
                .filter(MethodTree.class::isInstance)
                .map(MethodTree.class::cast)
                .filter(member -> isConstructor(member, classTree) && hasAnnotation(member.getModifiers(), "Builder"))
                .findFirst()
                .orElse(null);
    }

    private static boolean isImplicitConstructor(final UnitData unitData, final SourcePositions sourcePositions, final MethodTree methodTree,
            final ClassTree owner) {
        if (owner.getKind() == Tree.Kind.RECORD) {
            return false;
        }

        final long methodStart = sourcePositions.getStartPosition(unitData.unit, methodTree);

        if (methodStart < 0) {
            return true;
        }

        final BlockTree body = methodTree.getBody();
        final long bodyStart = body == null ? -1 : sourcePositions.getStartPosition(unitData.unit, body);

        if (bodyStart <= methodStart || bodyStart > unitData.source.length()) {
            return true;
        }

        final String declarationPrefix = unitData.source.substring((int) methodStart, (int) bodyStart)
                .replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("(?m)//.*$", " ");

        return !containsConstructorDeclaration(declarationPrefix, owner.getSimpleName().toString());
    }

    private static boolean containsConstructorDeclaration(final String source, final String ownerSimpleName) {
        for (int index = source.indexOf(ownerSimpleName); index >= 0; index = source.indexOf(ownerSimpleName, index + 1)) {
            final boolean startsAtIdentifierBoundary = index == 0 || !Character.isJavaIdentifierPart(source.charAt(index - 1));
            final int nameEnd = index + ownerSimpleName.length();
            final boolean endsAtIdentifierBoundary = nameEnd == source.length() || !Character.isJavaIdentifierPart(source.charAt(nameEnd));

            if (!startsAtIdentifierBoundary || !endsAtIdentifierBoundary) {
                continue;
            }

            int next = nameEnd;

            while (next < source.length() && Character.isWhitespace(source.charAt(next))) {
                next++;
            }

            if (next < source.length() && source.charAt(next) == '(') {
                return true;
            }
        }

        return false;
    }

    private static void addGeneratedValueMembers(final ClassTree classTree, final TypeInfo type, final List<VariableTree> instanceFields,
            final boolean hasExplicitConstructor) {
        final boolean data = hasAnnotation(classTree.getModifiers(), "Data");
        final boolean value = hasAnnotation(classTree.getModifiers(), "Value");
        final boolean record = classTree.getKind() == Tree.Kind.RECORD;

        if (!(data || value || record)) {
            return;
        }

        final boolean fluent = annotationBooleanValue(classTree.getModifiers(), "Accessors", "fluent");
        final boolean chain = annotationBooleanValue(classTree.getModifiers(), "Accessors", "chain");

        for (final VariableTree field : instanceFields) {
            final String fieldName = field.getName().toString();
            final String fieldType = normalize(field.getType().toString());
            final String getterName;

            if (record || fluent) {
                getterName = fieldName;
            } else if ("boolean".equals(fieldType)) {
                getterName = "is" + capitalize(fieldName);
            } else {
                getterName = "get" + capitalize(fieldName);
            }

            addGeneratedMethod(type, getterName, "instance", fieldType, "public " + fieldType + " " + getterName + "()", List.of());

            if (data && !field.getModifiers().getFlags().contains(Modifier.FINAL)) {
                final String setterName = fluent ? fieldName : "set" + capitalize(fieldName);
                final String setterReturnType = chain ? type.name : "void";
                final ParamInfo param = generatedParam(fieldName, fieldType);
                addGeneratedMethod(type, setterName, "instance", setterReturnType,
                        "public " + setterReturnType + " " + setterName + "(" + fieldType + " " + fieldName + ")", List.of(param));
            }
        }

        if (hasAnnotation(classTree.getModifiers(), "NoArgsConstructor")) {
            addGeneratedConstructor(type, "public " + type.name + "()", List.of());
        }

        // Lombok skips the @Value-implied all-args constructor when the class declares any explicit
        // constructor; an explicit @AllArgsConstructor annotation always generates one.
        if (hasAnnotation(classTree.getModifiers(), "AllArgsConstructor") || (value && !hasExplicitConstructor)) {
            final List<ParamInfo> params = instanceFields.stream()
                    .map(field -> generatedParam(field.getName().toString(), normalize(field.getType().toString())))
                    .toList();
            addGeneratedConstructor(type,
                    "public " + type.name + "(" + params.stream().map(param -> param.type + " " + param.name).collect(Collectors.joining(", ")) + ")", params);
        }

        final ParamInfo equalsParam = generatedParam("other", "Object");
        addGeneratedMethod(type, "equals", "instance", "boolean", "public boolean equals(Object other)", List.of(equalsParam));
        addGeneratedMethod(type, "hashCode", "instance", "int", "public int hashCode()", List.of());
        addGeneratedMethod(type, "toString", "instance", "String", "public String toString()", List.of());
    }

    private static void addGeneratedConstructor(final TypeInfo type, final String signature, final List<ParamInfo> params) {
        if (type.constructors.stream().anyMatch(existing -> sameParameters(existing.params, params))) {
            return;
        }

        final ConstructorInfo constructor = new ConstructorInfo();
        constructor.signature = signature;
        constructor.params = new ArrayList<>(params);
        type.constructors.add(constructor);
    }

    private static void addGeneratedMethod(final TypeInfo type, final String name, final String kind, final String returnType, final String signature,
            final List<ParamInfo> params) {
        if (type.methods.stream().anyMatch(existing -> existing.name.equals(name) && sameParameters(existing.params, params))) {
            return;
        }

        final MethodInfo method = new MethodInfo();
        method.order = methodOrder++;
        method.name = name;
        method.kind = kind;
        method.modifiers = "static".equals(kind) ? List.of("public", "static") : List.of("public");
        method.signature = signature;
        method.returnType = returnType;
        method.params = new ArrayList<>(params);
        type.methods.add(method);
    }

    private static ParamInfo generatedParam(final String name, final String type) {
        final ParamInfo param = new ParamInfo();
        param.name = name;
        param.type = type;
        return param;
    }

    private static boolean sameParameters(final List<ParamInfo> left, final List<ParamInfo> right) {
        if (left.size() != right.size()) {
            return false;
        }

        for (int i = 0; i < left.size(); i++) {
            if (!normalize(left.get(i).type).equals(normalize(right.get(i).type))) {
                return false;
            }
        }

        return true;
    }

    private static boolean hasAnnotation(final ModifiersTree modifiers, final String simpleAnnotationName) {
        return modifiers.getAnnotations().stream().anyMatch(annotation -> simpleName(annotation.getAnnotationType().toString()).equals(simpleAnnotationName));
    }

    private static boolean annotationBooleanValue(final ModifiersTree modifiers, final String simpleAnnotationName, final String argumentName) {
        return modifiers.getAnnotations()
                .stream()
                .filter(annotation -> simpleName(annotation.getAnnotationType().toString()).equals(simpleAnnotationName))
                .flatMap(annotation -> annotation.getArguments().stream())
                .filter(AssignmentTree.class::isInstance)
                .map(AssignmentTree.class::cast)
                .anyMatch(assignment -> assignment.getVariable().toString().equals(argumentName) && assignment.getExpression().toString().equals("true"));
    }

    private static boolean isPublicConstructor(final MethodTree methodTree, final ClassTree owner) {
        final Set<Modifier> flags = methodTree.getModifiers().getFlags();
        if (flags.contains(Modifier.PUBLIC)) {
            return true;
        }
        return owner.getKind() == Tree.Kind.RECORD && !flags.contains(Modifier.PRIVATE) && !flags.contains(Modifier.PROTECTED);
    }

    private static boolean isPublicMethod(final MethodTree methodTree, final ClassTree owner) {
        final Set<Modifier> flags = methodTree.getModifiers().getFlags();
        if (flags.contains(Modifier.PUBLIC)) {
            return true;
        }
        if (flags.contains(Modifier.PRIVATE)) {
            return false;
        }
        return owner.getKind() == Tree.Kind.INTERFACE || owner.getKind() == Tree.Kind.ANNOTATION_TYPE;
    }

    private static boolean isPublicField(final VariableTree variableTree, final ClassTree owner) {
        final Set<Modifier> flags = variableTree.getModifiers().getFlags();
        if (flags.contains(Modifier.PUBLIC)) {
            return true;
        }
        if (flags.contains(Modifier.PRIVATE)) {
            return false;
        }
        return owner.getKind() == Tree.Kind.INTERFACE || owner.getKind() == Tree.Kind.ANNOTATION_TYPE;
    }

    private static List<String> sortedModifiers(final ModifiersTree modifiers, final TypeInfo ownerType) {
        final LinkedHashSet<String> out = new LinkedHashSet<>();
        final List<Modifier> order = List.of(Modifier.PUBLIC, Modifier.PROTECTED, Modifier.PRIVATE, Modifier.ABSTRACT, Modifier.STATIC, Modifier.FINAL,
                Modifier.SEALED, Modifier.NON_SEALED, Modifier.TRANSIENT, Modifier.VOLATILE, Modifier.SYNCHRONIZED, Modifier.NATIVE, Modifier.STRICTFP,
                Modifier.DEFAULT);
        for (final Modifier m : order) {
            if (modifiers.getFlags().contains(m)) {
                out.add(m.toString().toLowerCase(Locale.ROOT));
            }
        }
        if (ownerType != null && ("interface".equals(ownerType.kind) || "annotation".equals(ownerType.kind))) {
            out.add("public");
        }
        return new ArrayList<>(out);
    }

    private static List<TypeParamInfo> readTypeParams(final List<? extends TypeParameterTree> typeParameters) {
        final List<TypeParamInfo> out = new ArrayList<>();
        for (final TypeParameterTree tp : typeParameters) {
            final TypeParamInfo info = new TypeParamInfo();
            info.name = tp.getName().toString();
            if (tp.getBounds() == null || tp.getBounds().isEmpty()) {
                info.bounds.add("java.lang.Object");
            } else {
                for (final Tree bound : tp.getBounds()) {
                    info.bounds.add(normalize(bound.toString()));
                }
            }
            out.add(info);
        }
        return out;
    }

    private static String readMethodSignature(final UnitData unitData, final SourcePositions sourcePositions, final MethodTree methodTree,
            final String ownerSimpleName) {
        final long start = sourcePositions.getStartPosition(unitData.unit, methodTree);
        if (start < 0 || start >= unitData.source.length()) {
            return readTreeMethodSignature(methodTree, ownerSimpleName);
        }
        long end = sourcePositions.getEndPosition(unitData.unit, methodTree);
        final BlockTree body = methodTree.getBody();
        if (body != null) {
            final long bodyStart = sourcePositions.getStartPosition(unitData.unit, body);
            if (bodyStart > start) {
                end = bodyStart;
            }
        }
        if (end < 0 || end > unitData.source.length()) {
            end = unitData.source.length();
        }
        String value = unitData.source.substring((int) start, (int) end).trim();
        if (value.endsWith("{")) {
            value = value.substring(0, value.length() - 1).trim();
        }
        if (value.endsWith(";")) {
            value = value.substring(0, value.length() - 1).trim();
        }

        // javac and annotation processors may synthesize constructors or accessors whose source
        // position is the enclosing type declaration. In that case slicing the source would emit
        // the rest of the class as a bogus method signature; render the method tree instead.
        if (containsTypeDeclaration(value)) {
            return readTreeMethodSignature(methodTree, ownerSimpleName);
        }

        return normalize(value);
    }

    private static boolean containsTypeDeclaration(final String value) {
        final String normalized = " " + normalize(value) + " ";
        return normalized.contains(" class ") || normalized.contains(" interface ") || normalized.contains(" enum ") || normalized.contains(" record ");
    }

    private static String readTreeMethodSignature(final MethodTree methodTree, final String ownerSimpleName) {
        String value = methodTree.toString().trim();
        final BlockTree body = methodTree.getBody();

        if (body != null) {
            final String bodyText = body.toString();
            final int bodyIndex = value.lastIndexOf(bodyText);

            if (bodyIndex >= 0) {
                value = value.substring(0, bodyIndex).trim();
            }
        }

        return normalize(value.replace("<init>", ownerSimpleName));
    }

    private static DocInfo readDoc(final DocTrees docTrees, final TreePath path) {
        if (path == null) {
            return null;
        }
        final DocCommentTree comment = docTrees.getDocCommentTree(path);
        if (comment == null) {
            return null;
        }

        final DocInfo doc = new DocInfo();
        doc.inheritsDocumentation = comment.toString().contains("{@inheritDoc}");
        doc.summary = normalizeDocText(comment.getFirstSentence());
        final String body = normalizeDocText(comment.getFullBody());
        if (!isBlank(body)) {
            for (final String sentence : body.split("(?<=[.!?])\\s+")) {
                final String s = sentence.trim();
                if (s.isEmpty()) {
                    continue;
                }
                final String lower = s.toLowerCase(Locale.ROOT);
                if (lower.contains(" o(") || lower.startsWith("o(") || lower.contains("complexity")) {
                    doc.performance = s;
                } else if (lower.contains("must") || lower.contains("if ") || lower.contains("when ") || lower.contains("should")) {
                    doc.contract.add(s);
                }
            }
        }

        for (final DocTree tag : comment.getBlockTags()) {
            switch (tag.getKind()) {
                case SINCE -> doc.since = normalize(tag.toString().replaceFirst("@since", ""));
                case PARAM -> {
                    final ParamTree p = (ParamTree) tag;
                    doc.paramDocs.put(p.getName().toString(), normalizeDocText(p.getDescription()));
                }
                case RETURN -> {
                    final ReturnTree r = (ReturnTree) tag;
                    doc.returns = normalizeDocText(r.getDescription());
                }
                case THROWS, EXCEPTION -> {
                    final ThrowsTree t = (ThrowsTree) tag;
                    final String key = normalize(t.getExceptionName().toString());
                    final String value = normalizeDocText(t.getDescription());
                    doc.throwsOrder.add(key);
                    doc.throwsDocs.put(key, value);
                    doc.throwsDocs.putIfAbsent(simpleName(key), value);
                }
                case SEE -> {
                    final SeeTree s = (SeeTree) tag;
                    final String ref = normalize(s.getReference().toString());
                    if (!isBlank(ref)) {
                        doc.seeAlso.add(ref);
                    }
                }
                case DEPRECATED -> {
                    final DeprecatedTree d = (DeprecatedTree) tag;
                    doc.deprecatedMessage = normalizeDocText(d.getBody());
                }
                default -> {
                }
            }
        }
        return doc;
    }

    /**
     * Reads the effective Javadoc for a method, including documentation inherited from the
     * nearest overridden declaration. The standard DocTrees API exposes the source comment with
     * {@code {@inheritDoc}} still present, so the generator has to perform this merge explicitly.
     */
    private static DocInfo readMethodDoc(final DocTrees docTrees, final TreePath methodPath, final Elements elements, final Types types) {
        final Element element = docTrees.getElement(methodPath);

        if (!(element instanceof ExecutableElement method) || !(method.getEnclosingElement() instanceof TypeElement owner)) {
            return readDoc(docTrees, methodPath);
        }

        return readEffectiveMethodDoc(docTrees, methodPath, method, owner, elements, types, new LinkedHashSet<>());
    }

    private static DocInfo readEffectiveMethodDoc(final DocTrees docTrees, final TreePath methodPath, final ExecutableElement method, final TypeElement owner,
            final Elements elements, final Types types, final Set<String> visitedMethods) {
        final String methodKey = owner.getQualifiedName() + "#" + method;

        if (!visitedMethods.add(methodKey)) {
            return readDoc(docTrees, methodPath);
        }

        final DocInfo localDoc = readDoc(docTrees, methodPath);
        final ExecutableElement overriddenMethod = findOverriddenMethod(method, owner, docTrees, elements, types);

        if (overriddenMethod == null || !(overriddenMethod.getEnclosingElement() instanceof TypeElement overriddenOwner)) {
            return localDoc;
        }

        final TreePath overriddenPath = docTrees.getPath(overriddenMethod);
        final DocInfo inheritedDoc = readEffectiveMethodDoc(docTrees, overriddenPath, overriddenMethod, overriddenOwner, elements, types, visitedMethods);

        return mergeMethodDocs(localDoc, inheritedDoc, method, overriddenMethod);
    }

    private static ExecutableElement findOverriddenMethod(final ExecutableElement method, final TypeElement owner, final DocTrees docTrees,
            final Elements elements, final Types types) {
        final Deque<TypeElement> typesToVisit = new ArrayDeque<>();
        final Set<String> visitedTypes = new LinkedHashSet<>();
        addDirectSupertypes(owner, types, typesToVisit);

        while (!typesToVisit.isEmpty()) {
            final TypeElement supertype = typesToVisit.removeFirst();

            if (!visitedTypes.add(supertype.getQualifiedName().toString())) {
                continue;
            }

            for (final Element member : supertype.getEnclosedElements()) {
                if (member.getKind() == ElementKind.METHOD && member instanceof ExecutableElement candidate
                        && overrides(method, candidate, owner, docTrees, elements, types)) {
                    return candidate;
                }
            }

            addDirectSupertypes(supertype, types, typesToVisit);
        }

        return null;
    }

    private static void addDirectSupertypes(final TypeElement type, final Types types, final Deque<TypeElement> target) {
        try {
            for (final TypeMirror supertype : types.directSupertypes(type.asType())) {
                final Element element = types.asElement(supertype);

                if (element instanceof TypeElement typeElement) {
                    target.addLast(typeElement);
                }
            }
        } catch (final RuntimeException ignored) {
            // Continue with the documentation available from the current declaration when javac
            // cannot complete an external type on the generator's lightweight source classpath.
        }
    }

    private static boolean overrides(final ExecutableElement method, final ExecutableElement candidate, final TypeElement owner, final DocTrees docTrees,
            final Elements elements, final Types types) {
        if (!method.getSimpleName().contentEquals(candidate.getSimpleName()) || method.getParameters().size() != candidate.getParameters().size()) {
            return false;
        }

        try {
            if (elements.overrides(method, candidate, owner)) {
                return true;
            }
        } catch (final RuntimeException ignored) {
            // Fall through to source-level matching when javac cannot complete a type on the
            // generator's lightweight source classpath.
        }

        boolean hasIncompleteType = false;

        for (int i = 0; i < method.getParameters().size(); i++) {
            final TypeMirror methodParameterType = method.getParameters().get(i).asType();
            final TypeMirror candidateParameterType = candidate.getParameters().get(i).asType();

            if (methodParameterType.getKind() == TypeKind.ERROR || candidateParameterType.getKind() == TypeKind.ERROR) {
                hasIncompleteType = true;
                if (!sameSourceParameterType(method, candidate, i, docTrees)) {
                    return false;
                }
                continue;
            }

            try {
                if (!types.isSameType(types.erasure(methodParameterType), types.erasure(candidateParameterType))) {
                    return false;
                }
            } catch (final RuntimeException ignored) {
                if (!sameSourceParameterType(method, candidate, i, docTrees)) {
                    return false;
                }
            }
        }

        // A complete semantic model already returned false above. Matching source signatures are
        // used only when at least one parameter type could not be completed by javac.
        return hasIncompleteType;
    }

    private static boolean sameSourceParameterType(final ExecutableElement method, final ExecutableElement candidate, final int parameterIndex,
            final DocTrees docTrees) {
        final TreePath methodPath = docTrees.getPath(method);
        final TreePath candidatePath = docTrees.getPath(candidate);

        if (methodPath != null && candidatePath != null && methodPath.getLeaf() instanceof MethodTree methodTree
                && candidatePath.getLeaf() instanceof MethodTree candidateTree) {
            final String methodType = normalize(methodTree.getParameters().get(parameterIndex).getType().toString());
            final String candidateType = normalize(candidateTree.getParameters().get(parameterIndex).getType().toString());
            return Objects.equals(methodType, candidateType);
        }

        return Objects.equals(normalize(method.getParameters().get(parameterIndex).asType().toString()),
                normalize(candidate.getParameters().get(parameterIndex).asType().toString()));
    }

    private static DocInfo mergeMethodDocs(final DocInfo localDoc, final DocInfo inheritedDoc, final ExecutableElement method,
            final ExecutableElement overriddenMethod) {
        if (inheritedDoc == null) {
            return localDoc;
        }

        final DocInfo result = copyDoc(localDoc);
        result.summary = inheritText(result.summary, inheritedDoc.summary);
        result.returns = inheritText(result.returns, inheritedDoc.returns);

        final int parameterCount = Math.min(method.getParameters().size(), overriddenMethod.getParameters().size());
        for (int i = 0; i < parameterCount; i++) {
            final String parameterName = method.getParameters().get(i).getSimpleName().toString();
            final String overriddenParameterName = overriddenMethod.getParameters().get(i).getSimpleName().toString();
            final String localText = result.paramDocs.get(parameterName);
            final String inheritedText = inheritedDoc.paramDocs.get(overriddenParameterName);

            if (isBlank(localText) || containsInheritDoc(localText)) {
                result.paramDocs.put(parameterName, inheritText(localText, inheritedText));
            }
        }

        // Inherited throw descriptions are used only to describe exceptions declared by the
        // overriding method. They are deliberately not added to throwsOrder: an unchecked
        // override must not regain a checked exception merely because its parent documents one.
        inheritedDoc.throwsDocs.forEach(result.throwsDocs::putIfAbsent);

        if ((localDoc == null || localDoc.inheritsDocumentation) && result.contract.isEmpty()) {
            result.contract.addAll(inheritedDoc.contract);
        }
        if ((localDoc == null || localDoc.inheritsDocumentation) && isBlank(result.performance)) {
            result.performance = inheritedDoc.performance;
        }

        return result;
    }

    private static DocInfo copyDoc(final DocInfo source) {
        final DocInfo copy = new DocInfo();

        if (source == null) {
            return copy;
        }

        copy.summary = source.summary;
        copy.since = source.since;
        copy.deprecatedMessage = source.deprecatedMessage;
        copy.returns = source.returns;
        copy.paramDocs.putAll(source.paramDocs);
        copy.throwsDocs.putAll(source.throwsDocs);
        copy.throwsOrder.addAll(source.throwsOrder);
        copy.seeAlso.addAll(source.seeAlso);
        copy.contract.addAll(source.contract);
        copy.performance = source.performance;
        copy.inheritsDocumentation = source.inheritsDocumentation;

        return copy;
    }

    private static String inheritText(final String localText, final String inheritedText) {
        if (isBlank(localText)) {
            return inheritedText;
        }
        if (!containsInheritDoc(localText)) {
            return localText;
        }

        return normalize(localText.replace("{@inheritDoc}", isBlank(inheritedText) ? "" : inheritedText));
    }

    private static boolean containsInheritDoc(final String text) {
        return text != null && text.contains("{@inheritDoc}");
    }

    private static String normalizeDocText(final List<? extends DocTree> trees) {
        if (trees == null || trees.isEmpty()) {
            return null;
        }
        final String raw = trees.stream().map(Objects::toString).collect(Collectors.joining(" "));
        return normalize(raw);
    }

    private static List<ParamInfo> readParams(final MethodTree methodTree, final DocInfo doc) {
        final List<ParamInfo> out = new ArrayList<>();
        for (final VariableTree param : methodTree.getParameters()) {
            final ParamInfo p = new ParamInfo();
            p.name = param.getName().toString();
            final String annotations = param.getModifiers().getAnnotations().stream().map(a -> normalize(a.toString())).collect(Collectors.joining(" "));
            final String type = normalize(param.getType() == null ? "" : param.getType().toString());
            p.type = annotations.isEmpty() ? type : annotations + " " + type;
            p.javadoc = doc == null ? null : doc.paramDocs.get(p.name);
            p.nullability = inferNullability(param.getModifiers().getAnnotations(), p.type);
            out.add(p);
        }
        return out;
    }

    private static List<ThrowInfo> readThrows(final MethodTree methodTree, final DocInfo doc, final UnitData unitData,
            final Map<String, Map<String, String>> typesByPackage, final Map<String, String> allTypes, final TypeInfo ownerType) {
        final List<ThrowInfo> out = new ArrayList<>();
        final Set<String> documentedTypes = new LinkedHashSet<>();
        final Set<String> ownerTypeParams = ownerType.typeParams.stream().map(tp -> tp.name).collect(Collectors.toSet());
        final Set<String> methodTypeParams = methodTree.getTypeParameters().stream().map(tp -> tp.getName().toString()).collect(Collectors.toSet());
        for (final ExpressionTree thrownType : methodTree.getThrows()) {
            final String declared = normalize(thrownType.toString());
            final ThrowInfo t = new ThrowInfo();
            t.type = resolveExceptionType(declared, unitData, typesByPackage, allTypes, ownerTypeParams, methodTypeParams);
            documentedTypes.add(t.type);
            if (doc != null) {
                String condition = doc.throwsDocs.get(declared);
                if (isBlank(condition)) {
                    condition = doc.throwsDocs.get(simpleName(declared));
                }
                t.condition = condition;
            }
            out.add(t);
        }

        if (doc != null) {
            for (final String documented : doc.throwsOrder) {
                final String resolved = resolveExceptionType(documented, unitData, typesByPackage, allTypes, ownerTypeParams, methodTypeParams);

                if (documentedTypes.stream().anyMatch(existing -> sameExceptionType(existing, resolved))) {
                    continue;
                }

                final ThrowInfo t = new ThrowInfo();
                t.type = resolved;
                t.condition = doc.throwsDocs.get(documented);
                out.add(t);
                documentedTypes.add(resolved);
            }
        }

        return out;
    }

    private static boolean sameExceptionType(final String left, final String right) {
        return Objects.equals(left, right) || Objects.equals(simpleName(left), simpleName(right));
    }

    private static String resolveExceptionType(final String declared, final UnitData unitData, final Map<String, Map<String, String>> typesByPackage,
            final Map<String, String> allTypes, final Set<String> ownerTypeParams, final Set<String> methodTypeParams) {
        if (isBlank(declared) || declared.contains(".") || ownerTypeParams.contains(declared) || methodTypeParams.contains(declared)) {
            return declared;
        }
        final String explicit = unitData.explicitImports.get(declared);
        if (explicit != null) {
            return explicit;
        }
        final Map<String, String> inPackage = typesByPackage.get(unitData.packageName);
        if (inPackage != null && inPackage.containsKey(declared)) {
            return inPackage.get(declared);
        }
        for (final String wildcardImport : unitData.wildcardImports) {
            final String candidate = wildcardImport + "." + declared;
            if (allTypes.containsKey(candidate) || "java.lang".equals(wildcardImport)) {
                return candidate;
            }
        }
        if (declared.endsWith("Exception") || declared.endsWith("Error") || "Throwable".equals(declared)) {
            return "java.lang." + declared;
        }
        if (!unitData.packageName.isEmpty()) {
            final String candidate = unitData.packageName + "." + declared;
            if (allTypes.containsKey(candidate)) {
                return candidate;
            }
        }
        return declared;
    }

    private static DeprecatedInfo readDeprecated(final ModifiersTree modifiers, final DocInfo doc) {
        AnnotationTree deprecatedAnn = null;
        for (final AnnotationTree ann : modifiers.getAnnotations()) {
            final String annName = ann.getAnnotationType().toString();
            if ("Deprecated".equals(annName) || "java.lang.Deprecated".equals(annName)) {
                deprecatedAnn = ann;
                break;
            }
        }

        final boolean deprecatedTag = doc != null && !isBlank(doc.deprecatedMessage);
        if (deprecatedAnn == null && !deprecatedTag) {
            return null;
        }

        final DeprecatedInfo d = new DeprecatedInfo();
        if (deprecatedTag) {
            d.message = doc.deprecatedMessage;
        }
        if (deprecatedAnn != null) {
            for (final ExpressionTree arg : deprecatedAnn.getArguments()) {
                if (arg instanceof AssignmentTree assignmentTree) {
                    final String key = assignmentTree.getVariable().toString();
                    final String value = stripQuotes(normalize(assignmentTree.getExpression().toString()));
                    if ("since".equals(key)) {
                        d.since = value;
                    } else if ("forRemoval".equals(key)) {
                        d.forRemoval = Boolean.parseBoolean(value);
                    }
                }
            }
        }
        return d;
    }

    private static String inferNullability(final List<? extends AnnotationTree> annotations, final String typeText) {
        final String anns = annotations.stream().map(a -> a.getAnnotationType().toString().toLowerCase(Locale.ROOT)).collect(Collectors.joining(" "));
        final String txt = (anns + " " + String.valueOf(typeText).toLowerCase(Locale.ROOT)).trim();
        if (txt.contains("nullable") || txt.contains("checkfornull")) {
            return "nullable";
        }
        if (txt.contains("nonnull") || txt.contains("notnull") || txt.contains("non_null")) {
            return "non-null";
        }
        return "unspecified";
    }

    private static LibraryInfo readLibraryInfo(final Path pomPath) {
        final LibraryInfo out = new LibraryInfo();
        if (!Files.exists(pomPath)) {
            return out;
        }
        try {
            final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            final Document doc = factory.newDocumentBuilder().parse(Files.newInputStream(pomPath));
            doc.getDocumentElement().normalize();

            final String name = readProjectElement(doc, "name");
            final String artifactId = readProjectElement(doc, "artifactId");
            final String version = readProjectElement(doc, "version");
            final String javaTarget = readProjectElement(doc, "maven.compiler.target");
            final String javaRelease = readProjectElement(doc, "maven.compiler.release");
            if (!isBlank(name)) {
                out.name = name.trim();
            } else if (!isBlank(artifactId)) {
                out.name = artifactId.trim();
            }
            if (!isBlank(version)) {
                out.version = version.trim();
            }
            if (!isBlank(javaTarget)) {
                out.javaTarget = javaTarget.trim();
            } else if (!isBlank(javaRelease)) {
                out.javaTarget = javaRelease.trim();
            }
        } catch (final Exception ignored) {
        }
        return out;
    }

    /**
     * Returns the abbreviated HEAD commit of the repository holding the POM, suffixed with
     * {@code -dirty} when the sources under {@code sourceRoot} have uncommitted changes, or
     * {@code unknown} when git is unavailable.
     */
    private static String readGitSha(final Path pomPath, final Path sourceRoot) {
        final Path workDir = pomPath.toAbsolutePath().getParent();
        final String sha = runGit(workDir, "rev-parse", "--short=8", "HEAD");
        if (isBlank(sha)) {
            return "unknown";
        }
        final String status = runGit(workDir, "status", "--porcelain", "--untracked-files=no", "--", sourceRoot.toAbsolutePath().toString());
        return status == null || status.isEmpty() ? sha : sha + "-dirty";
    }

    private static String runGit(final Path workDir, final String... args) {
        final List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        try {
            final Process process = new ProcessBuilder(command).directory(workDir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            process.getOutputStream().close();
            final String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return process.waitFor() == 0 ? output : null;
        } catch (final IOException e) {
            return null;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static String readProjectElement(final Document doc, final String key) {
        final NodeList children = doc.getDocumentElement().getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            final Node child = children.item(i);
            if (child.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            if (key.equals(child.getNodeName())) {
                return child.getTextContent();
            }
            if ("properties".equals(child.getNodeName())) {
                final NodeList props = child.getChildNodes();
                for (int j = 0; j < props.getLength(); j++) {
                    final Node prop = props.item(j);
                    if (prop.getNodeType() == Node.ELEMENT_NODE && key.equals(prop.getNodeName())) {
                        return prop.getTextContent();
                    }
                }
            }
        }
        return null;
    }

    private static List<Path> listJavaFiles(final Path root) throws IOException {
        final List<Path> files = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                if (file.toString().endsWith(".java")) {
                    files.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    private static String toMarkdown(final LibraryInfo library, final List<PackageInfoData> packages) {
        final StringBuilder sb = new StringBuilder(1 << 20);
        sb.append("# ").append(md(library.name)).append(" API Index (v").append(md(library.version)).append(")\n");
        sb.append("- Build: ").append(md(library.gitSha)).append('\n');
        sb.append("- Java: ").append(md(library.javaTarget)).append('\n');
        sb.append("- Generated: ").append(md(library.generatedAt)).append("\n\n");
        sb.append("## Packages\n");
        for (final PackageInfoData p : packages) {
            if (isBlank(p.summary)) {
                sb.append("- ").append(md(p.name)).append('\n');
            } else {
                sb.append("- ").append(md(p.name)).append(" — ").append(md(p.summary)).append('\n');
            }
        }
        sb.append('\n');

        for (final PackageInfoData p : packages) {
            sb.append("## ").append(md(p.name)).append('\n');
            for (final TypeInfo t : p.types) {
                sb.append("### ").append(capitalize(md(t.kind))).append(' ').append(md(t.name)).append(" (").append(md(t.fqn)).append(")\n");
                sb.append(isBlank(t.javadocSummary) ? "unspecified" : md(t.javadocSummary)).append("\n\n");
                if (!t.modifiers.isEmpty()) {
                    sb.append("**Modifiers:** `").append(String.join(" ", t.modifiers)).append("`\n");
                }
                if (!t.exposedThrough.isEmpty()) {
                    sb.append("**Visibility:** not public; its members are public API inherited through ").append(codeList(t.exposedThrough)).append('\n');
                }
                if (!t.extendsTypes.isEmpty()) {
                    sb.append("**Extends:** ").append(codeList(t.extendsTypes)).append('\n');
                }
                if (!t.implementsTypes.isEmpty()) {
                    sb.append("**Implements:** ").append(codeList(t.implementsTypes)).append('\n');
                }
                if (!t.permitsTypes.isEmpty()) {
                    sb.append("**Permits:** ").append(codeList(t.permitsTypes)).append('\n');
                }
                if (t.deprecated != null) {
                    sb.append("**Deprecated:** ").append(isBlank(t.deprecated.message) ? "yes" : md(t.deprecated.message)).append('\n');
                }
                if (!isBlank(t.since)) {
                    sb.append("**Since:** ").append(md(t.since)).append('\n');
                }
                sb.append("**Thread-safety:** ").append(md(t.threadSafety)).append('\n');
                sb.append("**Nullability:** ").append(md(t.nullability)).append("\n\n");

                final List<FieldInfo> enumConstants = t.fields.stream().filter(f -> f.enumConstant).toList();
                final List<FieldInfo> fields = t.fields.stream().filter(f -> !f.enumConstant).toList();
                if (!enumConstants.isEmpty()) {
                    sb.append("#### Enum Constants\n");
                    for (final FieldInfo f : enumConstants) {
                        sb.append("- `").append(f.name).append('`');
                        if (!isBlank(f.javadocSummary)) {
                            sb.append(" — ").append(md(f.javadocSummary));
                        }
                        sb.append('\n');
                    }
                    sb.append('\n');
                }
                if (!fields.isEmpty()) {
                    sb.append("#### Public Fields\n");
                    for (final FieldInfo f : fields) {
                        sb.append("- `");
                        if (!f.modifiers.isEmpty()) {
                            sb.append(String.join(" ", f.modifiers)).append(' ');
                        }
                        sb.append(f.type).append(' ').append(f.name);
                        if (!isBlank(f.value)) {
                            sb.append(" = ").append(f.value);
                        }
                        sb.append('`');
                        if (!isBlank(f.javadocSummary)) {
                            sb.append(" — ").append(md(f.javadocSummary));
                        }
                        sb.append('\n');
                    }
                    sb.append('\n');
                }

                sb.append("#### Public Constructors\n");
                if (t.constructors.isEmpty()) {
                    sb.append("- (none)\n\n");
                } else {
                    for (final ConstructorInfo c : t.constructors) {
                        sb.append("- `").append(c.signature).append('`');
                        if (!isBlank(c.javadocSummary)) {
                            sb.append(" — ").append(md(c.javadocSummary));
                        }
                        sb.append('\n');
                    }
                    sb.append('\n');
                }

                sb.append("#### Public Static Methods\n");
                appendMethodGroupsMarkdown(sb, t.methods, "static");
                sb.append('\n');

                sb.append("#### Public Instance Methods\n");
                appendMethodGroupsMarkdown(sb, t.methods, "instance");
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static void appendMethodGroupsMarkdown(final StringBuilder sb, final List<MethodInfo> methods, final String kind) {
        final Map<String, List<MethodInfo>> groups = new LinkedHashMap<>();
        methods.stream()
                .filter(m -> kind.equals(m.kind))
                .sorted(Comparator.comparingInt(m -> m.order))
                .forEach(m -> groups.computeIfAbsent(m.name, k -> new ArrayList<>()).add(m));
        if (groups.isEmpty()) {
            sb.append("- (none)\n");
            return;
        }
        for (final Map.Entry<String, List<MethodInfo>> e : groups.entrySet()) {
            final MethodInfo first = e.getValue().get(0);
            sb.append("##### ").append(md(e.getKey())).append("(...) -> ").append(md(first.returnType)).append('\n');
            for (final MethodInfo m : e.getValue()) {
                sb.append("- **Signature:** `").append(m.signature).append("`\n");
                if (!isBlank(m.javadocSummary)) {
                    sb.append("- **Summary:** ").append(md(m.javadocSummary)).append('\n');
                }
                if (!m.contract.isEmpty()) {
                    sb.append("- **Contract:**\n");
                    for (final String c : m.contract) {
                        sb.append("  - ").append(md(c)).append('\n');
                    }
                }
                sb.append("- **Parameters:**\n");
                if (m.params.isEmpty()) {
                    sb.append("  - (none)\n");
                } else {
                    for (final ParamInfo p : m.params) {
                        sb.append("  - `").append(p.name).append("` (`").append(p.type).append("`)");
                        if (!isBlank(p.javadoc)) {
                            sb.append(" — ").append(md(p.javadoc));
                        }
                        sb.append('\n');
                    }
                }
                if (!"void".equals(m.returnType)) {
                    sb.append("- **Returns:** ").append(isBlank(m.returns) ? "unspecified" : md(m.returns)).append('\n');
                }
                if (!m.throwsList.isEmpty()) {
                    sb.append("- **Throws:**\n");
                    for (final ThrowInfo t : m.throwsList) {
                        sb.append("  - `").append(t.type).append('`');
                        if (!isBlank(t.condition)) {
                            sb.append(" — ").append(md(t.condition));
                        }
                        sb.append('\n');
                    }
                }
                if (!isBlank(m.performance)) {
                    sb.append("- **Performance:** ").append(md(m.performance)).append('\n');
                }
                if (!m.seeAlso.isEmpty()) {
                    sb.append("- **See also:** ").append(md(String.join(", ", m.seeAlso))).append('\n');
                }
            }
        }
    }

    private static String codeList(final List<String> values) {
        return values.stream().map(value -> "`" + value + "`").collect(Collectors.joining(", "));
    }

    private static String toJson(final LibraryInfo library, final List<PackageInfoData> packages) {
        final Map<String, Object> root = new LinkedHashMap<>();
        final Map<String, Object> lib = new LinkedHashMap<>();
        lib.put("name", library.name);
        lib.put("version", library.version);
        lib.put("generated_at", library.generatedAt);
        lib.put("java_target", library.javaTarget);
        final Map<String, Object> source = new LinkedHashMap<>();
        source.put("git_sha", library.gitSha);
        lib.put("source", source);
        root.put("library", lib);

        final List<Object> packageArr = new ArrayList<>();
        for (final PackageInfoData p : packages) {
            final Map<String, Object> pkg = new LinkedHashMap<>();
            pkg.put("name", p.name);
            if (!isBlank(p.summary)) {
                pkg.put("summary", p.summary);
            }
            final List<Object> typeArr = new ArrayList<>();
            for (final TypeInfo t : p.types) {
                final Map<String, Object> type = new LinkedHashMap<>();
                type.put("fqn", t.fqn);
                type.put("name", t.name);
                type.put("kind", t.kind);
                type.put("modifiers", t.modifiers);
                type.put("extends", t.extendsTypes);
                type.put("implements", t.implementsTypes);
                if (!t.permitsTypes.isEmpty()) {
                    type.put("permits", t.permitsTypes);
                }
                if (!t.exposedThrough.isEmpty()) {
                    type.put("exposed_through", t.exposedThrough);
                }
                if (!isBlank(t.since)) {
                    type.put("since", t.since);
                }
                if (t.deprecated != null) {
                    type.put("deprecated", deprecatedJson(t.deprecated));
                }
                if (!isBlank(t.javadocSummary)) {
                    type.put("javadoc_summary", t.javadocSummary);
                }
                type.put("thread_safety", t.threadSafety);
                type.put("nullability", t.nullability);
                type.put("type_params", t.typeParams.stream().map(ApiDocGenerator::typeParamJson).collect(Collectors.toList()));
                type.put("constructors", t.constructors.stream().map(ApiDocGenerator::constructorJson).collect(Collectors.toList()));
                type.put("methods", t.methods.stream().map(ApiDocGenerator::methodJson).collect(Collectors.toList()));
                type.put("fields", t.fields.stream().map(ApiDocGenerator::fieldJson).collect(Collectors.toList()));
                typeArr.add(type);
            }
            pkg.put("types", typeArr);
            packageArr.add(pkg);
        }
        root.put("packages", packageArr);
        return JsonWriter.write(root);
    }

    private static Map<String, Object> typeParamJson(final TypeParamInfo value) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", value.name);
        out.put("bounds", value.bounds);
        return out;
    }

    private static Map<String, Object> constructorJson(final ConstructorInfo value) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("signature", value.signature);
        if (!isBlank(value.javadocSummary)) {
            out.put("javadoc_summary", value.javadocSummary);
        }
        if (!isBlank(value.since)) {
            out.put("since", value.since);
        }
        if (value.deprecated != null) {
            out.put("deprecated", deprecatedJson(value.deprecated));
        }
        out.put("params", value.params.stream().map(ApiDocGenerator::paramJson).collect(Collectors.toList()));
        out.put("throws", value.throwsList.stream().map(ApiDocGenerator::throwJson).collect(Collectors.toList()));
        return out;
    }

    private static Map<String, Object> methodJson(final MethodInfo value) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", value.name);
        out.put("kind", value.kind);
        out.put("modifiers", value.modifiers);
        out.put("signature", value.signature);
        out.put("return_type", value.returnType);
        out.put("type_params", value.typeParams.stream().map(ApiDocGenerator::typeParamJson).collect(Collectors.toList()));
        out.put("params", value.params.stream().map(ApiDocGenerator::paramJson).collect(Collectors.toList()));
        out.put("throws", value.throwsList.stream().map(ApiDocGenerator::throwJson).collect(Collectors.toList()));
        if (!isBlank(value.since)) {
            out.put("since", value.since);
        }
        if (value.deprecated != null) {
            out.put("deprecated", deprecatedJson(value.deprecated));
        }
        if (!isBlank(value.javadocSummary)) {
            out.put("javadoc_summary", value.javadocSummary);
        }
        if (!isBlank(value.returns)) {
            out.put("returns", value.returns);
        }
        out.put("contract", value.contract == null ? List.of() : value.contract);
        if (!isBlank(value.performance)) {
            out.put("performance", value.performance);
        }
        out.put("examples", value.examples == null ? List.of() : value.examples);
        out.put("see_also", value.seeAlso == null ? List.of() : value.seeAlso);
        return out;
    }

    private static Map<String, Object> paramJson(final ParamInfo value) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", value.name);
        out.put("type", value.type);
        if (!isBlank(value.javadoc)) {
            out.put("javadoc", value.javadoc);
        }
        out.put("nullability", value.nullability);
        return out;
    }

    private static Map<String, Object> throwJson(final ThrowInfo value) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", value.type);
        if (!isBlank(value.condition)) {
            out.put("condition", value.condition);
        }
        return out;
    }

    private static Map<String, Object> fieldJson(final FieldInfo value) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", value.name);
        out.put("kind", value.enumConstant ? "enum_constant" : "field");
        out.put("modifiers", value.modifiers);
        out.put("type", value.type);
        if (!isBlank(value.value)) {
            out.put("value", value.value);
        }
        if (!isBlank(value.javadocSummary)) {
            out.put("javadoc_summary", value.javadocSummary);
        }
        return out;
    }

    private static Map<String, Object> deprecatedJson(final DeprecatedInfo value) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("is_deprecated", true);
        if (!isBlank(value.message)) {
            out.put("message", value.message);
        }
        if (!isBlank(value.since)) {
            out.put("since", value.since);
        }
        out.put("for_removal", value.forRemoval);
        return out;
    }

    private static String mapTypeKind(final Tree.Kind kind) {
        return switch (kind) {
            case CLASS -> "class";
            case INTERFACE -> "interface";
            case ENUM -> "enum";
            case RECORD -> "record";
            case ANNOTATION_TYPE -> "annotation";
            default -> "class";
        };
    }

    private static String capitalize(final String value) {
        if (isBlank(value)) {
            return value;
        }
        return Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private static String simpleName(final String value) {
        if (value == null) {
            return null;
        }
        final int idx = value.lastIndexOf('.');
        return idx < 0 ? value : value.substring(idx + 1);
    }

    private static String stripQuotes(final String value) {
        if (value == null) {
            return null;
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String readFile(final Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            return "";
        }
    }

    private static String normalize(final String value) {
        if (value == null) {
            return null;
        }
        final String v = value.replaceAll("\\s+", " ").trim();
        return v.isEmpty() ? null : v;
    }

    private static boolean isBlank(final String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String md(final String text) {
        if (text == null) {
            return "";
        }
        final String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        final StringBuilder out = new StringBuilder(normalized.length() + 16);
        for (int i = 0; i < normalized.length(); i++) {
            final char c = normalized.charAt(i);
            if (c == '[' || c == ']' || c == '\\') {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    private static final class JsonWriter {
        private JsonWriter() {
        }

        static String write(final Object value) {
            final StringBuilder sb = new StringBuilder(1 << 20);
            writeValue(value, sb, 0);
            sb.append('\n');
            return sb.toString();
        }

        @SuppressWarnings("unchecked")
        private static void writeValue(final Object value, final StringBuilder sb, final int indent) {
            if (value == null) {
                sb.append("null");
            } else if (value instanceof String s) {
                sb.append('"').append(escape(s)).append('"');
            } else if (value instanceof Number || value instanceof Boolean) {
                sb.append(value);
            } else if (value instanceof Map<?, ?> map) {
                final List<Map.Entry<String, Object>> entries = ((Map<String, Object>) map).entrySet().stream().toList();
                sb.append("{\n");
                for (int i = 0; i < entries.size(); i++) {
                    final Map.Entry<String, Object> entry = entries.get(i);
                    indent(sb, indent + 2);
                    sb.append('"').append(escape(entry.getKey())).append("\": ");
                    writeValue(entry.getValue(), sb, indent + 2);
                    if (i < entries.size() - 1) {
                        sb.append(',');
                    }
                    sb.append('\n');
                }
                indent(sb, indent);
                sb.append('}');
            } else if (value instanceof List<?> list) {
                sb.append("[");
                if (!list.isEmpty()) {
                    sb.append('\n');
                    for (int i = 0; i < list.size(); i++) {
                        indent(sb, indent + 2);
                        writeValue(list.get(i), sb, indent + 2);
                        if (i < list.size() - 1) {
                            sb.append(',');
                        }
                        sb.append('\n');
                    }
                    indent(sb, indent);
                }
                sb.append(']');
            } else {
                sb.append('"').append(escape(value.toString())).append('"');
            }
        }

        private static void indent(final StringBuilder sb, final int spaces) {
            sb.append(" ".repeat(Math.max(0, spaces)));
        }

        private static String escape(final String s) {
            final StringBuilder out = new StringBuilder(s.length() + 16);
            for (int i = 0; i < s.length(); i++) {
                final char c = s.charAt(i);
                switch (c) {
                    case '\\' -> out.append("\\\\");
                    case '"' -> out.append("\\\"");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    case '\b' -> out.append("\\b");
                    case '\f' -> out.append("\\f");
                    default -> {
                        if (c < 0x20) {
                            out.append(String.format("\\u%04x", (int) c));
                        } else {
                            out.append(c);
                        }
                    }
                }
            }
            return out.toString();
        }
    }
}
