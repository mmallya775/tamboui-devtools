package io.github.mmallya775.tamboui.devtools.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

/** What the supervisor needs to know about the JVM it starts the app with. */
final class JavaRuntime {

    /** Lets the JetBrains Runtime redefine classes with added or removed fields and methods. */
    static final String ENHANCED_REDEFINITION = "-XX:+AllowEnhancedClassRedefinition";

    /** Lets the app's code (and the agent) write final fields by reflection without a warning. */
    static final String FINAL_FIELD_MUTATION = "--enable-final-field-mutation=ALL-UNNAMED";

    /** The first JDK that knows {@link #FINAL_FIELD_MUTATION} (JEP 500); earlier ones refuse to start. */
    static final int FINAL_FIELD_MUTATION_SINCE = 26;

    private JavaRuntime() {}

    /**
     * JVM options for writing final fields by reflection, which state restore does: on JDK 26 and
     * later the JVM otherwise prints a warning onto the app's terminal. Nothing when the user chose
     * a setting, or when the runtime's version is unknown (an older JVM would not start with it).
     */
    static List<String> finalFieldOptions(Path javaExecutable, List<String> userJvmArgs) {
        if (userChoseFinalFieldMutation(userJvmArgs)) {
            return List.of();
        }
        return featureVersion(javaExecutable) >= FINAL_FIELD_MUTATION_SINCE ? List.of(FINAL_FIELD_MUTATION) : List.of();
    }

    /** Whether the app's JVM lets unnamed-module code write final fields without a warning. */
    static boolean finalFieldMutationAllowed(Path javaExecutable, List<String> userJvmArgs) {
        if (userChoseFinalFieldMutation(userJvmArgs)) {
            return userJvmArgs.stream()
                    .anyMatch(a -> (a.startsWith("--enable-final-field-mutation=") && a.contains("ALL-UNNAMED"))
                            || a.equals("--illegal-final-field-mutation=allow"));
        }
        return !finalFieldOptions(javaExecutable, userJvmArgs).isEmpty();
    }

    private static boolean userChoseFinalFieldMutation(List<String> userJvmArgs) {
        return userJvmArgs.stream()
                .anyMatch(a -> a.startsWith("--enable-final-field-mutation")
                        || a.startsWith("--illegal-final-field-mutation"));
    }

    /**
     * The runtime's feature version (25 for 25.0.1): from {@code JAVA_VERSION} in its {@code release}
     * file, else this JVM's own if it is the same executable.
     *
     * @return the version, or -1 if unknown
     */
    static int featureVersion(Path javaExecutable) {
        try {
            Path real = javaExecutable.toRealPath();
            String version = release(real).getProperty("JAVA_VERSION", "");
            int feature = parseFeature(version.replace("\"", "").trim());
            if (feature > 0) {
                return feature;
            }
            Path self = Path.of(
                    System.getProperty("java.home"), "bin", real.getFileName().toString());
            if (Files.exists(self) && Files.isSameFile(self, real)) {
                return Runtime.version().feature();
            }
        } catch (IOException | RuntimeException e) {
            // unknown
        }
        return -1;
    }

    /** "25", "25.0.1", "27-ea" → 25, 25, 27; "1.8.0_402" → 8; anything else → -1. */
    static int parseFeature(String version) {
        String[] parts = version.split("[.\\-+_]");
        try {
            int first = Integer.parseInt(parts[0]);
            return first == 1 && parts.length > 1 ? Integer.parseInt(parts[1]) : first;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The {@code release} file of the runtime home ({@code <home>/bin/java}), or empty properties. */
    private static Properties release(Path realJavaExecutable) {
        Properties p = new Properties();
        Path bin = realJavaExecutable.getParent();
        Path home = bin == null ? null : bin.getParent();
        if (home == null) {
            return p;
        }
        Path release = home.resolve("release");
        if (Files.isRegularFile(release)) {
            try (InputStream in = Files.newInputStream(release)) {
                p.load(in);
            } catch (IOException | IllegalArgumentException e) {
                // treated as missing
            }
        }
        return p;
    }

    /**
     * Extra JVM options for hot swap: enhanced class redefinition if the runtime is a JetBrains
     * Runtime (for example IntelliJ IDEA's bundled one) and the user hasn't set the option.
     */
    static List<String> hotSwapOptions(Path javaExecutable, List<String> userJvmArgs) {
        boolean userChose = userJvmArgs.stream().anyMatch(a -> a.contains("AllowEnhancedClassRedefinition"));
        return !userChose && isJetBrainsRuntime(javaExecutable) ? List.of(ENHANCED_REDEFINITION) : List.of();
    }

    /** Reads {@code IMPLEMENTOR} from the {@code release} file of the runtime's home directory. */
    static boolean isJetBrainsRuntime(Path javaExecutable) {
        try {
            return release(javaExecutable.toRealPath())
                    .getProperty("IMPLEMENTOR", "")
                    .contains("JetBrains");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether the runtime is HotSpot, which the standby JVM relies on ({@code -Xlog:class+init}):
     * {@code JVM_VARIANT} in the {@code release} file, or else a HotSpot {@code libjvm} and no
     * OpenJ9 one. When unsure, no.
     */
    static boolean isHotSpot(Path javaExecutable) {
        try {
            Path real = javaExecutable.toRealPath();
            String variant = release(real).getProperty("JVM_VARIANT");
            if (variant != null) {
                return variant.replace("\"", "").equalsIgnoreCase("Hotspot");
            }
            Path home = real.getParent().getParent();
            boolean hotSpotLib =
                    Files.isDirectory(home.resolve("lib/server")) || Files.isDirectory(home.resolve("bin/server"));
            boolean openJ9 = Files.isDirectory(home.resolve("lib/j9vm"))
                    || Files.isDirectory(home.resolve("bin/j9vm"))
                    || Files.isDirectory(home.resolve("lib/default"));
            return hotSpotLib && !openJ9;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
