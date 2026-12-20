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
        try {
            Path home = javaExecutable.toRealPath().getParent().getParent();
            Path release = home.resolve("release");
            if (!Files.isRegularFile(release)) {
                return false;
            }
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(release)) {
                p.load(in);
            }
            return p.getProperty("IMPLEMENTOR", "").contains("JetBrains");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
