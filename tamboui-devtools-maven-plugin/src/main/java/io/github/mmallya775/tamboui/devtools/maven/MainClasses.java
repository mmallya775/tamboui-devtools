package io.github.mmallya775.tamboui.devtools.maven;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.apache.maven.model.Plugin;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/** Finds the main class of the app: from the configuration, or by looking at the compiled classes. */
final class MainClasses {

    static final String EXEC_PLUGIN = "org.codehaus.mojo:exec-maven-plugin";
    static final String JAR_PLUGIN = "org.apache.maven.plugins:maven-jar-plugin";

    private MainClasses() {}

    /**
     * The configured main class, most specific first: this plugin's {@code mainClass}
     * ({@code -Dtamboui.mainClass}), {@code -Dexec.mainClass} given on the command line, the
     * {@code exec.mainClass} property of the pom, exec-maven-plugin's {@code mainClass}, and the
     * {@code Main-Class} that maven-jar-plugin writes into the manifest.
     *
     * @return the class name, or null if none is configured
     */
    static String configured(
            String own, Properties userProperties, Properties projectProperties, Plugin exec, Plugin jar) {
        for (String candidate : new String[] {
            own,
            userProperties.getProperty("exec.mainClass"),
            projectProperties.getProperty("exec.mainClass"),
            child(exec, "mainClass"),
            child(jar, "archive", "manifest", "mainClass")
        }) {
            if (candidate != null && !candidate.isBlank() && !candidate.contains("${")) {
                return candidate.strip();
            }
        }
        return null;
    }

    /**
     * Classes in the directory that the {@code java} launcher can start: a non-private
     * {@code void main(String[])} or {@code void main()}, static, or an instance method of a concrete
     * class with a non-private no-argument constructor (JEP 512).
     *
     * @param classesDir the compiled classes
     * @return the class names, sorted
     */
    static List<String> find(Path classesDir) throws IOException {
        if (!Files.isDirectory(classesDir)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        try (Stream<Path> files = Files.walk(classesDir)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                String name = file.getFileName().toString();
                if (name.equals("module-info.class") || name.equals("package-info.class")) {
                    continue;
                }
                ClassModel model;
                try {
                    model = ClassFile.of().parse(Files.readAllBytes(file));
                } catch (IllegalArgumentException e) {
                    continue; // not a class file we understand
                }
                if (launchable(model)) {
                    result.add(model.thisClass().asInternalName().replace('/', '.'));
                }
            }
        }
        result.sort(null);
        return result;
    }

    private static boolean launchable(ClassModel model) {
        boolean instantiable = !model.flags().has(AccessFlag.ABSTRACT)
                && !model.flags().has(AccessFlag.INTERFACE)
                && model.methods().stream()
                        .anyMatch(m -> m.methodName().equalsString("<init>")
                                && m.methodType().equalsString("()V")
                                && !m.flags().has(AccessFlag.PRIVATE));
        for (MethodModel method : model.methods()) {
            if (!method.methodName().equalsString("main") || method.flags().has(AccessFlag.PRIVATE)) {
                continue;
            }
            String type = method.methodType().stringValue();
            if (!type.equals("([Ljava/lang/String;)V") && !type.equals("()V")) {
                continue;
            }
            if (method.flags().has(AccessFlag.STATIC) || instantiable) {
                return true;
            }
        }
        return false;
    }

    private static String child(Plugin plugin, String... path) {
        if (plugin == null || !(plugin.getConfiguration() instanceof Xpp3Dom dom)) {
            return null;
        }
        for (String name : path) {
            dom = dom.getChild(name);
            if (dom == null) {
                return null;
            }
        }
        return dom.getValue();
    }
}
