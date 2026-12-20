package io.github.mmallya775.tamboui.devtools.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JavaRuntimeTest {

    @TempDir
    Path tmp;

    private Path runtime(String name, String implementor) throws Exception {
        Path home = Files.createDirectories(tmp.resolve(name));
        Path java = Files.createDirectories(home.resolve("bin")).resolve("java");
        Files.writeString(java, "");
        if (implementor != null) {
            Files.writeString(home.resolve("release"), "JAVA_VERSION=\"25\"\nIMPLEMENTOR=\"" + implementor + "\"\n");
        }
        return java;
    }

    @Test
    void enablesEnhancedRedefinitionOnTheJetBrainsRuntimeOnly() throws Exception {
        Path jbr = runtime("jbr", "JetBrains s.r.o.");
        assertEquals(List.of(JavaRuntime.ENHANCED_REDEFINITION), JavaRuntime.hotSwapOptions(jbr, List.of()));
        assertEquals(List.of(), JavaRuntime.hotSwapOptions(runtime("temurin", "Eclipse Adoptium"), List.of()));
        assertEquals(List.of(), JavaRuntime.hotSwapOptions(runtime("bare", null), List.of()));
        assertEquals(List.of(), JavaRuntime.hotSwapOptions(tmp.resolve("missing/bin/java"), List.of()));
    }

    @Test
    void userChoiceWins() throws Exception {
        Path jbr = runtime("jbr", "JetBrains s.r.o.");
        assertEquals(List.of(), JavaRuntime.hotSwapOptions(jbr, List.of("-XX:-AllowEnhancedClassRedefinition")));
    }
}
