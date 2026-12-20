package io.github.mmallya775.tamboui.devtools.maven;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * The javac settings maven-compiler-plugin uses for the main sources, so that classes recompiled
 * in dev mode are compiled like the ones from the normal build.
 * <p>
 * Read in the same order as the compiler plugin: the {@code default-compile} execution's
 * configuration, then the plugin-level configuration, then the {@code maven.compiler.*}
 * properties.
 *
 * @param release       --release, or null
 * @param source        -source (only used without release), or null
 * @param target        -target (only used without release), or null
 * @param enablePreview whether preview features are enabled
 * @param args          other javac options (-parameters, -proc, -processor, compilerArgs,
 *                      compilerArgument)
 * @param encoding      source encoding, or null
 * @param processorPaths            annotationProcessorPaths, still to be resolved
 * @param generatedSourcesDirectory where processors write sources, or null for the default
 * @param annotationProcessing      whether javac is asked to run annotation processors
 */
record CompilerSettings(
        String release,
        String source,
        String target,
        boolean enablePreview,
        List<String> args,
        String encoding,
        List<ProcessorPath> processorPaths,
        String generatedSourcesDirectory,
        boolean annotationProcessing) {

    static final String COMPILER_PLUGIN = "org.apache.maven.plugins:maven-compiler-plugin";

    /**
     * One entry of {@code annotationProcessorPaths}.
     *
     * @param version    null if it should come from dependencyManagement
     * @param classifier null if none
     * @param exclusions "groupId:artifactId" of excluded transitive dependencies
     */
    record ProcessorPath(
            String groupId,
            String artifactId,
            String version,
            String classifier,
            String type,
            List<String> exclusions) {}

    static CompilerSettings from(Plugin compilerPlugin, Properties properties) {
        List<Xpp3Dom> configs = new ArrayList<>();
        if (compilerPlugin != null) {
            for (PluginExecution execution : compilerPlugin.getExecutions()) {
                if ("default-compile".equals(execution.getId())
                        && execution.getConfiguration() instanceof Xpp3Dom dom) {
                    configs.add(dom);
                }
            }
            if (compilerPlugin.getConfiguration() instanceof Xpp3Dom dom) {
                configs.add(dom);
            }
        }
        String release = value(configs, "release", properties, "maven.compiler.release");
        String source = value(configs, "source", properties, "maven.compiler.source");
        String target = value(configs, "target", properties, "maven.compiler.target");
        boolean preview =
                Boolean.parseBoolean(value(configs, "enablePreview", properties, "maven.compiler.enablePreview"));
        boolean parameters =
                Boolean.parseBoolean(value(configs, "parameters", properties, "maven.compiler.parameters"));

        String encoding = value(configs, "encoding", properties, "maven.compiler.encoding");
        if (encoding == null && properties != null && usable(properties.getProperty("project.build.sourceEncoding"))) {
            encoding = properties.getProperty("project.build.sourceEncoding").strip();
        }
        String proc = value(configs, "proc", properties, "maven.compiler.proc");
        List<ProcessorPath> processorPaths = processorPaths(configs);
        List<String> processors = list(configs, "annotationProcessors");
        boolean processing = !"none".equals(proc)
                && (!processorPaths.isEmpty() || !processors.isEmpty() || "full".equals(proc) || "only".equals(proc));

        List<String> args = new ArrayList<>();
        if (parameters) {
            args.add("-parameters");
        }
        if (proc != null) {
            args.add("-proc:" + proc);
        }
        if (!processors.isEmpty()) {
            args.add("-processor");
            args.add(String.join(",", processors));
        }
        for (Xpp3Dom config : configs) {
            Xpp3Dom list = config.getChild("compilerArgs");
            if (list != null) {
                for (Xpp3Dom arg : list.getChildren()) {
                    if (usable(arg.getValue())) {
                        args.add(arg.getValue().strip());
                    }
                }
                break; // the most specific compilerArgs wins, as in Maven's configuration merge
            }
        }
        String single = value(configs, "compilerArgument", null, null);
        if (single != null) {
            args.addAll(Arrays.asList(single.strip().split("\\s+")));
        }
        if (preview) {
            args.add("--enable-preview");
            if (release == null && source == null) {
                // javac only accepts --enable-preview together with --release or -source
                release = Integer.toString(Runtime.version().feature());
            }
        }
        return new CompilerSettings(
                release,
                source,
                target,
                preview,
                List.copyOf(args),
                encoding,
                processorPaths,
                value(configs, "generatedSourcesDirectory", null, null),
                processing);
    }

    private static List<ProcessorPath> processorPaths(List<Xpp3Dom> configs) {
        for (Xpp3Dom config : configs) {
            Xpp3Dom paths = config.getChild("annotationProcessorPaths");
            if (paths == null) {
                continue;
            }
            List<ProcessorPath> result = new ArrayList<>();
            for (Xpp3Dom path : paths.getChildren()) {
                String groupId = text(path, "groupId");
                String artifactId = text(path, "artifactId");
                if (groupId == null || artifactId == null) {
                    continue;
                }
                List<String> exclusions = new ArrayList<>();
                Xpp3Dom excl = path.getChild("exclusions");
                if (excl != null) {
                    for (Xpp3Dom e : excl.getChildren()) {
                        exclusions.add(text(e, "groupId") + ":" + text(e, "artifactId"));
                    }
                }
                String type = text(path, "type");
                result.add(new ProcessorPath(
                        groupId,
                        artifactId,
                        text(path, "version"),
                        text(path, "classifier"),
                        type != null ? type : "jar",
                        List.copyOf(exclusions)));
            }
            return List.copyOf(result); // the most specific list wins, as for compilerArgs
        }
        return List.of();
    }

    private static List<String> list(List<Xpp3Dom> configs, String name) {
        for (Xpp3Dom config : configs) {
            Xpp3Dom list = config.getChild(name);
            if (list != null) {
                List<String> values = new ArrayList<>();
                for (Xpp3Dom item : list.getChildren()) {
                    if (usable(item.getValue())) {
                        values.add(item.getValue().strip());
                    }
                }
                return values;
            }
        }
        return List.of();
    }

    private static String text(Xpp3Dom parent, String child) {
        Xpp3Dom node = parent.getChild(child);
        return node != null && usable(node.getValue()) ? node.getValue().strip() : null;
    }

    /** All javac options except --release. */
    List<String> javacArgs() {
        List<String> all = new ArrayList<>();
        if (release == null) {
            if (source != null) {
                all.add("-source");
                all.add(source);
            }
            if (target != null) {
                all.add("-target");
                all.add(target);
            }
        }
        all.addAll(args);
        return all;
    }

    private static String value(List<Xpp3Dom> configs, String name, Properties properties, String property) {
        for (Xpp3Dom config : configs) {
            Xpp3Dom child = config.getChild(name);
            if (child != null && usable(child.getValue())) {
                return child.getValue().strip();
            }
        }
        if (properties != null && property != null) {
            String value = properties.getProperty(property);
            if (usable(value)) {
                return value.strip();
            }
        }
        return null;
    }

    private static boolean usable(String value) {
        return value != null && !value.isBlank() && !value.contains("${");
    }
}
