package io.github.mmallya775.tamboui.devtools.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import javax.tools.ToolProvider;
import org.apache.maven.model.Plugin;
import org.codehaus.plexus.util.xml.Xpp3DomBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainClassesTest {

    @TempDir
    Path tmp;

    @Test
    void pluginConfigurationWinsOverEverything() throws Exception {
        assertEquals(
                "a.Configured",
                MainClasses.configured(
                        "a.Configured",
                        props("exec.mainClass", "a.User"),
                        props("exec.mainClass", "a.Pom"),
                        null,
                        null));
    }

    @Test
    void execMainClassFromTheCommandLineWinsOverThePom() throws Exception {
        assertEquals(
                "a.User",
                MainClasses.configured(
                        null,
                        props("exec.mainClass", "a.User"),
                        props("exec.mainClass", "a.Pom"),
                        plugin("<configuration><mainClass>a.Exec</mainClass></configuration>"),
                        null));
    }

    @Test
    void execMainClassPropertyThenExecPluginThenJarManifest() throws Exception {
        Plugin exec = plugin("<configuration><mainClass>a.Exec</mainClass></configuration>");
        Plugin jar = plugin(
                "<configuration><archive><manifest><mainClass>a.Jar</mainClass></manifest></archive></configuration>");
        assertEquals(
                "a.Pom", MainClasses.configured(null, new Properties(), props("exec.mainClass", "a.Pom"), exec, jar));
        assertEquals("a.Exec", MainClasses.configured(null, new Properties(), new Properties(), exec, jar));
        assertEquals("a.Jar", MainClasses.configured(null, new Properties(), new Properties(), null, jar));
    }

    @Test
    void ignoresBlankAndUninterpolatedValues() throws Exception {
        Plugin exec = plugin("<configuration><mainClass>${app.main}</mainClass></configuration>");
        assertNull(MainClasses.configured(" ", props("exec.mainClass", ""), new Properties(), exec, null));
    }

    @Test
    void findsLaunchableClasses() throws Exception {
        Path classes = compile(Map.of(
                "a/App.java", "package a; public class App { public static void main(String[] args) {} }",
                "a/Helper.java", "package a; public class Helper { static void main(int x) {} void run() {} }",
                "a/Lib.java", "package a; public class Lib { public static int main(String[] a) { return 0; } }",
                "b/Tool.java", "package b; class Tool { static void main() {} }",
                "b/Hidden.java", "package b; class Hidden { private static void main(String[] a) {} }",
                "c/Abstract.java", "package c; abstract class Abstract { void main() {} }"));

        assertEquals(List.of("a.App", "b.Tool"), MainClasses.find(classes));
    }

    @Test
    void instanceMainNeedsAConstructorTheLauncherCanCall() throws Exception {
        Path classes = compile(Map.of(
                "Hello.java", "void main() { }", // a compact source file (JEP 512)
                "d/Plain.java", "package d; class Plain { void main(String[] args) {} }",
                "d/Single.java", "package d; class Single { private Single() {} void main() {} }",
                "d/Iface.java", "package d; interface Iface { static void main(String[] a) {} }",
                "d/Rec.java", "package d; record Rec(int x) { void main() {} }"));

        assertEquals(List.of("Hello", "d.Iface", "d.Plain"), MainClasses.find(classes));
    }

    @Test
    void filesThatAreNotLaunchableClassesAreSkipped() throws Exception {
        Path classes = compile(Map.of(
                "module-info.java", "module m { }",
                "e/package-info.java", "package e;",
                "e/App.java", "package e; public class App { public static void main(String[] a) {} }"));
        Files.write(classes.resolve("e/Broken.class"), new byte[] {(byte) 0xCA, (byte) 0xFE});
        Files.writeString(classes.resolve("e/notes.class.txt"), "not a class");

        assertEquals(List.of("e.App"), MainClasses.find(classes));
    }

    @Test
    void missingClassesDirectoryHasNoCandidates() throws Exception {
        assertEquals(List.of(), MainClasses.find(tmp.resolve("nope")));
    }

    private Path compile(Map<String, String> sources) throws Exception {
        Path src = tmp.resolve("src");
        Path out = tmp.resolve("classes");
        Files.createDirectories(out);
        for (var e : sources.entrySet()) {
            Path file = src.resolve(e.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, e.getValue());
        }
        List<String> args = new java.util.ArrayList<>(List.of("-d", out.toString()));
        for (String name : sources.keySet()) {
            args.add(src.resolve(name).toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        return out;
    }

    private static Properties props(String key, String value) {
        Properties p = new Properties();
        p.setProperty(key, value);
        return p;
    }

    private static Plugin plugin(String configuration) throws Exception {
        Plugin plugin = new Plugin();
        plugin.setConfiguration(Xpp3DomBuilder.build(new StringReader(configuration)));
        return plugin;
    }
}
