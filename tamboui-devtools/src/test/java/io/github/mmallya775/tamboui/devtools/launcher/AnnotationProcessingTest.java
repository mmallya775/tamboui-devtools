package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.testsupport.Javac;
import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Annotation processors that the user enabled for dev mode (e.g. with -proc:full). */
class AnnotationProcessingTest {

    /** Generates p.Generated for every class annotated with @p.Gen, as a source file. */
    private static final String PROCESSOR = """
        package proc;
        import java.util.Set;
        import javax.annotation.processing.*;
        import javax.lang.model.SourceVersion;
        import javax.lang.model.element.*;
        @SupportedAnnotationTypes("p.Gen")
        public class GenProcessor extends AbstractProcessor {
            @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
            @Override public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
                for (Element e : round.getElementsAnnotatedWith(processingEnv.getElementUtils().getTypeElement("p.Gen"))) {
                    String name = e.getSimpleName() + "Generated";
                    try (var w = processingEnv.getFiler().createSourceFile("p." + name, e).openWriter()) {
                        w.write("package p; public class " + name + " { public static String hello() { return \\"hi\\"; } }");
                    } catch (java.io.IOException ex) {
                        throw new RuntimeException(ex);
                    }
                }
                return true;
            }
        }
        """;

    @TempDir
    Path project;

    @Test
    void generatedSourcesStayOutOfTheClassesDirectory() throws Exception {
        Path processorDir = project.resolve("processor");
        Javac.compile(project.resolve("processor-src"), processorDir, "proc.GenProcessor", PROCESSOR);
        Path src = project.resolve("src");
        Path classes = project.resolve("classes");
        Files.createDirectories(src.resolve("p"));
        Files.writeString(src.resolve("p/Gen.java"), "package p; public @interface Gen { }");
        Files.writeString(
                src.resolve("p/View.java"),
                "package p; @Gen public class View { static String s() { return ViewGenerated.hello(); } }");
        DevConfig config = DevConfig.builder()
                .mainClass("p.View")
                .classesDir(classes)
                .sourceDirs(List.of(src))
                .compilerArgs(List.of(
                        "-proc:full", "-processorpath", processorDir.toString(), "-processor", "proc.GenProcessor"))
                .sessionDir(Files.createDirectories(project.resolve("session")))
                .build();
        DevSession session = new DevSession(config, new PrintStream(new ByteArrayOutputStream()));

        session.onSourcesChanged(List.of(
                new FileChange(src, Path.of("p/Gen.java"), FileChange.Kind.MODIFIED),
                new FileChange(src, Path.of("p/View.java"), FileChange.Kind.MODIFIED)));

        String status = Files.readString(project.resolve("session").resolve(SessionLayout.STATUS_FILE));
        assertTrue(status.startsWith("OK"), status);
        assertTrue(Files.exists(classes.resolve("p/ViewGenerated.class")));
        try (Stream<Path> files = Files.walk(classes)) {
            // a .java file there counts as a changed resource: the agent would restart on every save
            assertEquals(
                    List.of(), files.filter(f -> f.toString().endsWith(".java")).toList());
        }
    }

    @Test
    void deletingASourceRemovesWhatWasGeneratedFromIt() throws Exception {
        Path processorDir = project.resolve("processor");
        Javac.compile(project.resolve("processor-src"), processorDir, "proc.GenProcessor", PROCESSOR);
        Path src = project.resolve("src");
        Path classes = project.resolve("classes");
        Path generated = Files.createDirectories(project.resolve("generated"));
        Files.createDirectories(src.resolve("p"));
        Files.writeString(src.resolve("p/Gen.java"), "package p; public @interface Gen { }");
        Files.writeString(src.resolve("p/M0.java"), "package p; @Gen public class M0 { }");
        Files.writeString(src.resolve("p/Other.java"), "package p; @Gen public class Other { }");
        DevConfig config = DevConfig.builder()
                .mainClass("p.M0")
                .classesDir(classes)
                .sourceDirs(List.of(src))
                .compilerArgs(List.of(
                        "-processorpath", processorDir.toString(),
                        "-processor", "proc.GenProcessor",
                        "-s", generated.toString()))
                .sessionDir(Files.createDirectories(project.resolve("session")))
                .build();
        DevSession session = new DevSession(config, new PrintStream(new ByteArrayOutputStream()));
        Path status = project.resolve("session").resolve(SessionLayout.STATUS_FILE);
        session.onSourcesChanged(List.of(
                new FileChange(src, Path.of("p/Gen.java"), FileChange.Kind.ADDED),
                new FileChange(src, Path.of("p/M0.java"), FileChange.Kind.ADDED),
                new FileChange(src, Path.of("p/Other.java"), FileChange.Kind.ADDED)));
        assertTrue(Files.exists(classes.resolve("p/M0Generated.class")), Files.readString(status));

        for (int i = 1; i <= 3; i++) {
            Path old = Path.of("p/M" + (i - 1) + ".java");
            Path renamed = Path.of("p/M" + i + ".java");
            Files.delete(src.resolve(old));
            // The second one doesn't compile at first: what it generated must go all the same.
            Files.writeString(
                    src.resolve(renamed),
                    "package p; @Gen public class M" + i + " { " + (i == 2 ? "int x = oops;" : "") + " }");
            session.onSourcesChanged(List.of(
                    new FileChange(src, old, FileChange.Kind.REMOVED),
                    new FileChange(src, renamed, FileChange.Kind.ADDED)));
        }

        assertTrue(Files.readString(status).startsWith("OK"), Files.readString(status));
        assertEquals(List.of("M3Generated.java", "OtherGenerated.java"), names(generated));
        assertEquals(
                List.of("Gen.class", "M3.class", "M3Generated.class", "Other.class", "OtherGenerated.class"),
                names(classes));

        // Code that still uses a generated class must be reported now, not by the next clean build.
        Files.writeString(src.resolve("p/User.java"), "package p; class User { String s = OtherGenerated.hello(); }");
        session.onSourcesChanged(List.of(new FileChange(src, Path.of("p/User.java"), FileChange.Kind.ADDED)));
        Files.delete(src.resolve("p/Other.java"));
        session.onSourcesChanged(List.of(new FileChange(src, Path.of("p/Other.java"), FileChange.Kind.REMOVED)));
        assertTrue(Files.readString(status).contains("User.java"), Files.readString(status));
    }

    private static List<String> names(Path dir) throws Exception {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile)
                    .map(f -> f.getFileName().toString())
                    .sorted()
                    .toList();
        }
    }

    @Test
    void failedCompileMentionsProcessorsThatAreNotRun() throws Exception {
        Path processorDir = project.resolve("processor");
        Javac.compile(project.resolve("processor-src"), processorDir, "proc.GenProcessor", PROCESSOR);
        Files.createDirectories(processorDir.resolve("META-INF/services"));
        Files.writeString(
                processorDir.resolve("META-INF/services/javax.annotation.processing.Processor"), "proc.GenProcessor\n");
        Path src = project.resolve("src");
        Path classes = Files.createDirectories(project.resolve("classes"));
        Files.createDirectories(src.resolve("p"));
        Files.writeString(src.resolve("p/Gen.java"), "package p; public @interface Gen { }");
        Files.writeString(
                src.resolve("p/View.java"),
                "package p; @Gen public class View { static String s() { return ViewGenerated.hello(); } }");
        DevConfig config = DevConfig.builder()
                .mainClass("p.View")
                .classesDir(classes)
                .compileClasspath(List.of(classes, processorDir))
                .sourceDirs(List.of(src))
                .sessionDir(Files.createDirectories(project.resolve("session")))
                .build();
        DevSession session = new DevSession(config, new PrintStream(new ByteArrayOutputStream()));

        session.onSourcesChanged(List.of(
                new FileChange(src, Path.of("p/Gen.java"), FileChange.Kind.MODIFIED),
                new FileChange(src, Path.of("p/View.java"), FileChange.Kind.MODIFIED)));

        String log = Files.readString(project.resolve("session").resolve(SessionLayout.LOG_FILE));
        assertTrue(log.contains("compilation failed"), log);
        assertTrue(log.contains("annotation processors") && log.contains("-proc:full"), log);
    }
}
