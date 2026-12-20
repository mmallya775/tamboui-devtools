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
        return runtimeWithRelease(
                name, implementor == null ? null : "JAVA_VERSION=\"25\"\nIMPLEMENTOR=\"" + implementor + "\"\n");
    }

    private Path runtimeWithRelease(String name, String release) throws Exception {
        Path home = Files.createDirectories(tmp.resolve(name));
        Path java = Files.createDirectories(home.resolve("bin")).resolve("java");
        Files.writeString(java, "");
        if (release != null) {
            Files.writeString(home.resolve("release"), release);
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

    @Test
    void readsTheFeatureVersionFromTheReleaseFile() throws Exception {
        assertEquals(25, JavaRuntime.featureVersion(runtimeWithRelease("a", "JAVA_VERSION=\"25.0.5.1\"\n")));
        assertEquals(27, JavaRuntime.featureVersion(runtimeWithRelease("b", "JAVA_VERSION=\"27\"\n")));
        assertEquals(26, JavaRuntime.featureVersion(runtimeWithRelease("c", "JAVA_VERSION=\"26-ea\"\n")));
        assertEquals(8, JavaRuntime.featureVersion(runtimeWithRelease("d", "JAVA_VERSION=\"1.8.0_402\"\n")));
        // Odd or missing release files: unknown, never an exception.
        assertEquals(-1, JavaRuntime.featureVersion(runtimeWithRelease("e", "IMPLEMENTOR=\"x\"\n")));
        assertEquals(-1, JavaRuntime.featureVersion(runtimeWithRelease("f", "JAVA_VERSION=\"\"\n")));
        assertEquals(-1, JavaRuntime.featureVersion(runtimeWithRelease("g", "JAVA_VERSION=\\u00zz\n")));
        assertEquals(-1, JavaRuntime.featureVersion(runtimeWithRelease("h", null)));
        assertEquals(-1, JavaRuntime.featureVersion(tmp.resolve("missing/bin/java")));
        Files.createDirectories(tmp.resolve("i/release"));
        assertEquals(-1, JavaRuntime.featureVersion(runtimeWithRelease("i", null)));
        assertEquals(false, JavaRuntime.isJetBrainsRuntime(runtimeWithRelease("j", "IMPLEMENTOR=\\u00zz\n")));
    }

    @Test
    void theRunningJvmIsRecognisedWithoutAReleaseFile() {
        Path self = Path.of(System.getProperty("java.home"), "bin", "java");
        assertEquals(Runtime.version().feature(), JavaRuntime.featureVersion(self));
    }

    @Test
    void enablesFinalFieldMutationFromJdk26Only() throws Exception {
        Path jdk25 = runtimeWithRelease("25", "JAVA_VERSION=\"25.0.1\"\n");
        Path jdk26 = runtimeWithRelease("26", "JAVA_VERSION=\"26\"\n");
        Path unknown = runtimeWithRelease("unknown", null);
        assertEquals(List.of(), JavaRuntime.finalFieldOptions(jdk25, List.of()));
        assertEquals(List.of(JavaRuntime.FINAL_FIELD_MUTATION), JavaRuntime.finalFieldOptions(jdk26, List.of()));
        // An older JVM would refuse to start with the option.
        assertEquals(List.of(), JavaRuntime.finalFieldOptions(unknown, List.of()));

        assertEquals(false, JavaRuntime.finalFieldMutationAllowed(jdk25, List.of()));
        assertEquals(true, JavaRuntime.finalFieldMutationAllowed(jdk26, List.of()));
        assertEquals(false, JavaRuntime.finalFieldMutationAllowed(unknown, List.of()));
    }

    @Test
    void finalFieldMutationChoiceOfTheUserWins() throws Exception {
        Path jdk26 = runtimeWithRelease("26", "JAVA_VERSION=\"26\"\n");
        List<String> deny = List.of("--illegal-final-field-mutation=deny");
        assertEquals(List.of(), JavaRuntime.finalFieldOptions(jdk26, deny));
        assertEquals(false, JavaRuntime.finalFieldMutationAllowed(jdk26, deny));
        List<String> own = List.of("--enable-final-field-mutation=ALL-UNNAMED,com.acme");
        assertEquals(List.of(), JavaRuntime.finalFieldOptions(jdk26, own));
        assertEquals(true, JavaRuntime.finalFieldMutationAllowed(jdk26, own));
    }
}
