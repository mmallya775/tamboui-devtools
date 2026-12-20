package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.mmallya775.tamboui.devtools.internal.SessionLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The badge in the app reads the compile status while the supervisor writes it. */
class StatusFileTest {

    @TempDir
    Path project;

    @Test
    void statusIsNeverSeenHalfWritten() throws Exception {
        Path session = Files.createDirectories(project.resolve("session"));
        DevSession dev = new DevSession(
                DevConfig.builder()
                        .mainClass("p.Main")
                        .classesDir(project.resolve("classes"))
                        .sourceDirs(List.of(project.resolve("src")))
                        .sessionDir(session)
                        .build(),
                new PrintStream(new ByteArrayOutputStream()));
        Path status = session.resolve(SessionLayout.STATUS_FILE);
        dev.compile(List.of(), List.of());

        Set<String> firstLines = ConcurrentHashMap.newKeySet();
        AtomicBoolean done = new AtomicBoolean();
        Thread reader = new Thread(() -> {
            while (!done.get()) {
                try {
                    firstLines.add(Files.readString(status).lines().findFirst().orElse("<empty>"));
                } catch (IOException e) {
                    firstLines.add("<missing>");
                }
            }
        });
        reader.start();
        try {
            for (int i = 0; i < 5_000; i++) {
                dev.compile(List.of(), List.of()); // nothing to compile: writes OK
            }
        } finally {
            done.set(true);
            reader.join();
        }
        assertEquals(Set.of("OK"), firstLines);
    }
}
