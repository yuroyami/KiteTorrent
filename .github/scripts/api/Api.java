import java.io.File;
import java.io.InputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.AttributedElement;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import kotlin.Metadata;
import kotlin.metadata.KmClass;
import kotlin.metadata.KmConstructor;
import kotlin.metadata.KmDeclarationContainer;
import kotlin.metadata.KmFunction;
import kotlin.metadata.KmValueParameter;
import kotlin.metadata.jvm.JvmExtensionsKt;
import kotlin.metadata.jvm.JvmMethodSignature;
import kotlin.metadata.jvm.KotlinClassMetadata;
import org.jetbrains.kotlin.abi.tools.AbiFilters;
import org.jetbrains.kotlin.abi.tools.AbiTools;
import org.jetbrains.kotlin.abi.tools.KlibDump;
import org.jetbrains.kotlin.abi.tools.KlibTarget;

/**
 * Writes the public API of a build with the tools that JetBrains makes for it. api.py runs this.
 *
 * jvm OUT MARKER JAR LIBRARY...
 * klib OUT MARKER TARGET=KLIB...
 *
 * What is annotated with MARKER is left out. The tools leave out some more that somebody depends on, so the
 * JVM dump gets it at the end of the lines: the names of the parameters, with a ? after those that have a
 * default, the value of a constant, which the compiler copies into the code that uses it, and what is
 * experimental, deprecated, sealed, an operator or infix.
 */
public class Api {
    public static void main(String[] args) throws Exception {
        AbiTools tools = AbiTools.Companion.getInstance(Api.class.getClassLoader());
        StringBuilder text = new StringBuilder();
        List<String> rest = List.of(args).subList(3, args.length);
        AbiFilters filters = new AbiFilters(Set.of(), Set.of(), Set.of(), Set.of(args[2]));
        if (args[0].equals("jvm")) {
            tools.printJvmDump(text, List.of(new File(rest.get(0))), filters);
            text = withMore(text.toString(), rest, args[2]);
        } else {
            KlibDump dump = tools.createKlibDump();
            for (String one : rest) {
                String[] parts = one.split("=", 2);
                dump.merge(tools.extractKlibAbi(new File(parts[1]), KlibTarget.Companion.parse(parts[0]), filters));
            }
            dump.print(text);
        }
        Files.writeString(Path.of(args[1]), text.toString());
    }

    private static StringBuilder withMore(String dump, List<String> jars, String marker) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (String jar : jars) urls.add(new File(jar).toURI().toURL());
        StringBuilder out = new StringBuilder();
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), Api.class.getClassLoader());
             JarFile jar = new JarFile(jars.get(0))) {
            for (String block : dump.split("\n\n")) {
                String type = block.lines().findFirst().orElse("").replaceFirst(".*?(?:class|interface|annotation) (\\S+/\\S+).*", "$1");
                if (type.isEmpty() || isInHidden(jar, type, "L" + marker.replace('.', '/') + ";")) continue;
                Class<?> loaded = Class.forName(type.replace('/', '.'), false, loader);
                Map<String, String> names = namesOf(loaded);
                Map<String, String> kinds = kindsOf(loaded);
                ClassModel model = read(jar, type);
                ClassModel companion = jar.getEntry(type + "$Companion.class") == null ? null : read(jar, type + "$Companion");
                for (String line : block.lines().toList()) {
                    out.append(line);
                    if (line.startsWith("\t")) {
                        String[] words = line.strip().split(" ");
                        String name = words[words.length - 2];
                        String descriptor = words[words.length - 1];
                        if (line.contains(" fun ")) {
                            String found = names.get(name + descriptor);
                            if (found != null) out.append(" // ").append(found);
                        }
                        out.append(more(model, companion, name, descriptor));
                        out.append(kinds.getOrDefault(name + descriptor, ""));
                    } else if (line.endsWith("{")) {
                        out.append(marks(model)).append(kinds.getOrDefault("", ""));
                    }
                    out.append('\n');
                }
                out.append('\n');
            }
        }
        return out;
    }

    private static ClassModel read(JarFile jar, String type) throws Exception {
        try (InputStream in = jar.getInputStream(jar.getEntry(type + ".class"))) {
            return ClassFile.of().parse(in.readAllBytes());
        }
    }

    /** The tools look at the class itself only, but a companion of a hidden class is hidden too. */
    private static boolean isInHidden(JarFile jar, String type, String marker) throws Exception {
        for (int end = type.indexOf('$'); end > 0; end = type.indexOf('$', end + 1)) {
            String outer = type.substring(0, end);
            if (jar.getEntry(outer + ".class") != null && annotations(read(jar, outer)).stream().anyMatch(a -> a.className().equalsString(marker))) return true;
        }
        return false;
    }

    private static List<Annotation> annotations(AttributedElement element) {
        List<Annotation> all = new ArrayList<>();
        element.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent(a -> all.addAll(a.annotations()));
        element.findAttribute(Attributes.runtimeInvisibleAnnotations()).ifPresent(a -> all.addAll(a.annotations()));
        return all;
    }

    /** What stands at a declaration and changes what its users may count on. */
    private static String marks(AttributedElement element) {
        StringBuilder out = new StringBuilder();
        for (Annotation each : annotations(element)) {
            String name = each.className().stringValue();
            if (name.endsWith("/ExperimentalKiteTorrentApi;")) out.append(" @Experimental");
            if (name.equals("Lkotlin/Deprecated;")) {
                String level = "WARNING";
                for (var one : each.elements()) {
                    if (one.name().equalsString("level") && one.value() instanceof AnnotationValue.OfEnum e) level = e.constantName().stringValue();
                }
                out.append(" @Deprecated(").append(level).append(")");
            }
        }
        return out.toString();
    }

    private static String more(ClassModel in, ClassModel companion, String name, String type) {
        StringBuilder out = new StringBuilder();
        for (var field : in.fields()) {
            if (!field.fieldName().equalsString(name) || !field.fieldType().equalsString(type)) continue;
            field.findAttribute(Attributes.constantValue()).ifPresent(v -> out.append(" = ").append(v.constant().constantValue()));
            out.append(marks(field));
        }
        for (var method : in.methods()) {
            if (method.methodName().equalsString(name) && method.methodType().equalsString(type)) out.append(marks(method));
        }
        // Kotlin keeps the annotations of a property at a method that only exists for that
        String getter = name.startsWith("get") || name.startsWith("set") ? "get" + name.substring(3) : "get" + name.substring(0, 1).toUpperCase() + name.substring(1);
        for (ClassModel each : companion == null ? List.of(in) : List.of(in, companion)) {
            for (var method : each.methods()) {
                if (method.methodName().equalsString(getter + "$annotations") && out.indexOf(" @") < 0) out.append(marks(method));
            }
        }
        return out.toString();
    }

    /** The parameter names of each function and constructor of a class, under its name and descriptor. */
    private static Map<String, String> namesOf(Class<?> type) {
        Map<String, String> names = new HashMap<>();
        Metadata metadata = type.getAnnotation(Metadata.class);
        if (metadata == null) return names;
        KotlinClassMetadata read = KotlinClassMetadata.Companion.readStrict(metadata);
        KmDeclarationContainer declared = null;
        if (read instanceof KotlinClassMetadata.Class one) {
            KmClass kmClass = one.getKmClass();
            for (KmConstructor each : kmClass.getConstructors()) add(names, JvmExtensionsKt.getSignature(each), each.getValueParameters());
            declared = kmClass;
        } else if (read instanceof KotlinClassMetadata.FileFacade one) {
            declared = one.getKmPackage();
        }
        if (declared != null) {
            for (KmFunction each : declared.getFunctions()) add(names, JvmExtensionsKt.getSignature(each), each.getValueParameters());
        }
        return names;
    }

    /** What the metadata says about how something can be used: a class under "", a function like in [namesOf]. */
    private static Map<String, String> kindsOf(Class<?> type) {
        Map<String, String> kinds = new HashMap<>();
        Metadata metadata = type.getAnnotation(Metadata.class);
        if (metadata == null) return kinds;
        KotlinClassMetadata read = KotlinClassMetadata.Companion.readStrict(metadata);
        KmDeclarationContainer declared = null;
        if (read instanceof KotlinClassMetadata.Class one) {
            declared = one.getKmClass();
            if (kotlin.metadata.Attributes.getModality(one.getKmClass()) == kotlin.metadata.Modality.SEALED) kinds.put("", " @Sealed");
        } else if (read instanceof KotlinClassMetadata.FileFacade one) {
            declared = one.getKmPackage();
        }
        if (declared != null) {
            for (KmFunction each : declared.getFunctions()) {
                String kind = (kotlin.metadata.Attributes.isOperator(each) ? " @Operator" : "") + (kotlin.metadata.Attributes.isInfix(each) ? " @Infix" : "");
                JvmMethodSignature signature = JvmExtensionsKt.getSignature(each);
                if (signature != null && !kind.isEmpty()) kinds.put(signature.toString(), kind);
            }
        }
        return kinds;
    }

    private static void add(Map<String, String> names, JvmMethodSignature signature, List<KmValueParameter> parameters) {
        if (signature == null || parameters.isEmpty()) return;
        List<String> all = new ArrayList<>();
        for (KmValueParameter each : parameters) all.add(each.getName() + (kotlin.metadata.Attributes.getDeclaresDefaultValue(each) ? "?" : ""));
        names.put(signature.toString(), String.join(", ", all));
    }
}
