package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A session directory that can't be used is reported in words, before anything starts. */
class SessionDirectoryErrorsTest {

    @TempDir
    Path project;

    @Test
    void aReadOnlySessionDirectoryIsExplained() throws Exception {
        Path session = Files.createDirectories(project.resolve("session"));
        assertExplained(session, session);
    }

    @Test
    void aSessionDirectoryThatCantBeCreatedIsExplained() throws Exception {
        Path parent = Files.createDirectories(project.resolve("target"));
        assertExplained(parent, parent.resolve("tamboui-dev"));
    }

    @Test
    void aFileInTheWayIsExplained() throws Exception {
        Path session = Files.writeString(project.resolve("tamboui-dev"), "not a directory");
        IOException e = assertThrows(IOException.class, () -> session(session).run());
        assertTrue(e.getMessage().startsWith("Cannot use the session directory " + session), e.getMessage());
    }

    private void assertExplained(Path readOnly, Path session) throws Exception {
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-x------"));
        try {
            IOException e =
                    assertThrows(IOException.class, () -> session(session).run());
            assertTrue(e.getMessage().startsWith("Cannot use the session directory " + session), e.getMessage());
            assertTrue(e.getMessage().contains("permission denied"), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwx------"));
        }
    }

    private DevSession session(Path sessionDir) {
        return new DevSession(
                DevConfig.builder()
                        .mainClass("p.App")
                        .classesDir(project.resolve("classes"))
                        .sessionDir(sessionDir)
                        .build(),
                new PrintStream(new ByteArrayOutputStream()));
    }
}
