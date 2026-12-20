package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import io.github.mmallya775.tamboui.devtools.watch.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Saves in a library module of the build, next to the app module. */
class MultiModuleCompileTest {

    @TempDir
    Path project;

    private Path appSrc;
    private Path appClasses;
    private Path libSrc;
    private Path libResources;
    private Path libClasses;
    private DevSession session;

    @BeforeEach
    void setUp() throws Exception {
        appSrc = project.resolve("app/src");
        appClasses = Files.createDirectories(project.resolve("app/classes"));
        libSrc = project.resolve("lib/src");
        libResources = Files.createDirectories(project.resolve("lib/resources"));
        libClasses = Files.createDirectories(project.resolve("lib/classes"));
        DevConfig config = DevConfig.builder()
                .mainClass("app.View")
                .classesDir(appClasses)
                .sourceDirs(List.of(appSrc))
                .runtimeClasspath(List.of(appClasses, libClasses))
                .module(List.of(libSrc), List.of(libResources), libClasses)
                .sessionDir(Files.createDirectories(project.resolve("session")))
                .build();
        session = new DevSession(config, new PrintStream(new ByteArrayOutputStream()));

        write(libSrc, "lib/Lib.java", """
            package lib;
            public class Lib {
                public static final String NAME = "one";
                public static String greet() { return "hello"; }
                public static class Part { }
            }
            """);
        write(appSrc, "app/View.java", """
            package app;
            public class View {
                public static String show() { return lib.Lib.greet() + " " + lib.Lib.NAME; }
            }
            """);
        save(libSrc, "lib/Lib.java");
        save(appSrc, "app/View.java");
        assertTrue(status().startsWith("OK"), status());
    }

    @Test
    void classesGoToTheirOwnModule() throws Exception {
        assertTrue(Files.exists(libClasses.resolve("lib/Lib.class")));
        assertTrue(Files.exists(libClasses.resolve("lib/Lib$Part.class")));
        assertTrue(Files.exists(appClasses.resolve("app/View.class")));
        assertFalse(Files.exists(appClasses.resolve("lib")), "library classes copied into the app module");
        assertEquals("hello one", show());
    }

    @Test
    void libraryEditsAreCompiled() throws Exception {
        write(libSrc, "lib/Lib.java", """
            package lib;
            public class Lib {
                public static final String NAME = "two";
                public static String greet() { return "hi"; }
                public static class Part { }
            }
            """);
        save(libSrc, "lib/Lib.java");

        assertTrue(status().startsWith("OK"), status());
        assertEquals("hi two", show(), "the app must see the new body and the new inlined constant");
        assertFalse(Files.exists(appClasses.resolve("lib")));
    }

    @Test
    void libraryApiChangesReportBrokenAppCode() throws Exception {
        write(libSrc, "lib/Lib.java", """
            package lib;
            public class Lib {
                public static final String NAME = "one";
                public static String welcome() { return "hello"; }
            }
            """);
        save(libSrc, "lib/Lib.java");

        assertTrue(status().startsWith("ERROR") && status().contains("View.java"), status());
        assertTrue(Files.exists(libClasses.resolve("lib/Lib$Part.class")), "nothing is published from a failed batch");
    }

    @Test
    void removedLibraryClassesAreDeletedFromTheLibraryModule() throws Exception {
        write(libSrc, "lib/Lib.java", """
            package lib;
            public class Lib {
                public static final String NAME = "one";
                public static String greet() { return "hello"; }
            }
            """);
        save(libSrc, "lib/Lib.java");

        assertTrue(status().startsWith("OK"), status());
        assertFalse(Files.exists(libClasses.resolve("lib/Lib$Part.class")));
    }

    @Test
    void libraryResourcesAreCopiedToTheLibraryModule() throws Exception {
        Files.writeString(libResources.resolve("lib.properties"), "a=1");
        session.onSourcesChanged(
                List.of(new FileChange(libResources, Path.of("lib.properties"), FileChange.Kind.ADDED)));
        assertEquals("a=1", Files.readString(libClasses.resolve("lib.properties")));
        assertFalse(Files.exists(appClasses.resolve("lib.properties")));
    }

    private static void write(Path root, String rel, String content) throws Exception {
        Path file = root.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 2_000));
    }

    private void save(Path root, String rel) {
        session.onSourcesChanged(List.of(new FileChange(root, Path.of(rel), FileChange.Kind.MODIFIED)));
    }

    private String status() throws Exception {
        return Files.readString(project.resolve("session").resolve(SessionLayout.STATUS_FILE));
    }

    private String show() throws Exception {
        try (URLClassLoader loader = new URLClassLoader(
                new URL[] {appClasses.toUri().toURL(), libClasses.toUri().toURL()}, null)) {
            return (String) loader.loadClass("app.View").getMethod("show").invoke(null);
        }
    }
}
