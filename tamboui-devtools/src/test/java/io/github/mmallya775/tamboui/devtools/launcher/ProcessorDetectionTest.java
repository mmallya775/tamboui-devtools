package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which classpath entries hold annotation processors that javac won't run without being asked. */
class ProcessorDetectionTest {

    private static final String SERVICE = "META-INF/services/javax.annotation.processing.Processor";

    @TempDir
    Path project;

    @Test
    void processorJarsAreFoundAndOtherEntriesIgnored() throws Exception {
        Path lombok = jar("lombok.jar", SERVICE);
        Path plain = jar("plain.jar", "a/B.class");
        Path notAZip = Files.writeString(project.resolve("broken.jar"), "not a zip");
        Path missing = project.resolve("missing.jar");
        Path emptyDir = Files.createDirectories(project.resolve("dir"));

        assertEquals(
                List.of("lombok.jar"),
                compiler(List.of(), lombok, plain, notAZip, missing, emptyDir).processorsNotRun());
    }

    @Test
    void nothingIsReportedWhenProcessingIsConfigured() throws Exception {
        Path lombok = jar("lombok.jar", SERVICE);
        for (String arg : List.of(
                "-proc:full",
                "-proc:only",
                "-processor",
                "-processorpath",
                "--processor-path",
                "--processor-module-path")) {
            assertEquals(List.of(), compiler(List.of(arg), lombok).processorsNotRun(), arg);
        }
    }

    @Test
    void anUnreadableJarIsSkipped() throws Exception {
        Path lombok = jar("lombok.jar", SERVICE);
        Files.setPosixFilePermissions(lombok, java.util.Set.of());
        try {
            assertEquals(List.of(), compiler(List.of(), lombok).processorsNotRun());
        } finally {
            Files.setPosixFilePermissions(lombok, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
    }

    private SourceCompiler compiler(List<String> compilerArgs, Path... classpath) {
        return new SourceCompiler(DevConfig.builder()
                .mainClass("p.App")
                .classesDir(project.resolve("classes"))
                .compileClasspath(List.of(classpath))
                .compilerArgs(compilerArgs)
                .sessionDir(project.resolve("session"))
                .build());
    }

    private Path jar(String name, String entry) throws Exception {
        Path jar = project.resolve(name);
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry(entry));
            out.write("x\n".getBytes());
            out.closeEntry();
        }
        return jar;
    }
}
