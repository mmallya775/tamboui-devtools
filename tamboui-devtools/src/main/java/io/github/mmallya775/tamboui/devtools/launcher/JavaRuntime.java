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

    private JavaRuntime() {}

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
        Properties p = release(javaExecutable);
        return p != null && p.getProperty("IMPLEMENTOR", "").contains("JetBrains");
    }

    /**
     * Whether the runtime is HotSpot, which the standby JVM relies on ({@code -Xlog:class+init}):
     * {@code JVM_VARIANT} in the {@code release} file, or else a HotSpot {@code libjvm} and no
     * OpenJ9 one. When unsure, no.
     */
    static boolean isHotSpot(Path javaExecutable) {
        Properties p = release(javaExecutable);
        if (p == null) {
            return false;
        }
        String variant = p.getProperty("JVM_VARIANT");
        if (variant != null) {
            return variant.replace("\"", "").equalsIgnoreCase("Hotspot");
        }
        try {
            Path home = javaExecutable.toRealPath().getParent().getParent();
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

    /** The {@code release} file of the runtime's home directory, or null. */
    private static Properties release(Path javaExecutable) {
        try {
            Path home = javaExecutable.toRealPath().getParent().getParent();
            Path release = home.resolve("release");
            if (!Files.isRegularFile(release)) {
                return null;
            }
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(release)) {
                p.load(in);
            }
            return p;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
