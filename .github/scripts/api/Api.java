import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import kotlin.Metadata;
import kotlin.metadata.Attributes;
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
 * retain OUT DUMP TARGET...
 *
 * What is annotated with MARKER is left out. The JVM dump gets the names of the parameters at the end of
 * each line, with a ? after those that have a default: a call with named arguments depends on them, but
 * no compiled code does, so the tools leave them out. `retain` keeps only the named targets of a dump.
 */
public class Api {
    public static void main(String[] args) throws Exception {
        AbiTools tools = AbiTools.Companion.getInstance(Api.class.getClassLoader());
        StringBuilder text = new StringBuilder();
        List<String> rest = List.of(args).subList(3, args.length);
        if (args[0].equals("retain")) {
            KlibDump dump = tools.loadKlibDump(new File(args[2]));
            dump.retain(rest.stream().map(KlibTarget.Companion::parse).toList());
            dump.print(text);
        } else {
            AbiFilters filters = new AbiFilters(Set.of(), Set.of(), Set.of(), Set.of(args[2]));
            if (args[0].equals("jvm")) {
                tools.printJvmDump(text, List.of(new File(rest.get(0))), filters);
                text = withNames(text.toString(), rest);
            } else {
                KlibDump dump = tools.createKlibDump();
                for (String one : rest) {
                    String[] parts = one.split("=", 2);
                    dump.merge(tools.extractKlibAbi(new File(parts[1]), KlibTarget.Companion.parse(parts[0]), filters));
                }
                dump.print(text);
            }
        }
        Files.writeString(Path.of(args[1]), text.toString());
    }

    private static StringBuilder withNames(String dump, List<String> jars) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (String jar : jars) urls.add(new File(jar).toURI().toURL());
        StringBuilder out = new StringBuilder();
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), Api.class.getClassLoader())) {
            Map<String, String> names = Map.of();
            for (String line : dump.lines().toList()) {
                out.append(line);
                if (!line.startsWith("\t") && line.endsWith("{")) {
                    String type = line.replaceFirst(".*?(?:class|interface|annotation) (\\S+/\\S+).*", "$1");
                    names = namesOf(Class.forName(type.replace('/', '.'), false, loader));
                } else if (line.contains(" fun ")) {
                    String found = names.get(line.replaceFirst(".* fun (\\S+) (\\S+)$", "$1$2"));
                    if (found != null) out.append(" // ").append(found);
                }
                out.append('\n');
            }
        }
        return out;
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

    private static void add(Map<String, String> names, JvmMethodSignature signature, List<KmValueParameter> parameters) {
        if (signature == null || parameters.isEmpty()) return;
        List<String> all = new ArrayList<>();
        for (KmValueParameter each : parameters) all.add(each.getName() + (Attributes.getDeclaresDefaultValue(each) ? "?" : ""));
        names.put(signature.toString(), String.join(", ", all));
    }
}
