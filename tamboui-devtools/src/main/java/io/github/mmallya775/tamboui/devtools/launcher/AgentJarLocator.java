package io.github.mmallya775.tamboui.devtools.launcher;

import io.github.mmallya775.tamboui.devtools.agent.DevAgent;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/**
 * Finds the jar to pass to {@code -javaagent}. That is normally the tamboui-devtools jar this class
 * was loaded from; when running from a classes directory (IDE, tests) an agent jar is packed from it.
 */
public final class AgentJarLocator {

    private AgentJarLocator() {}

    /**
     * @param workDir where to pack a jar if needed
     * @return the agent jar
     * @throws IOException if packing fails
     */
    public static Path locate(Path workDir) throws IOException {
        Path location;
        try {
            location = Path.of(DevAgent.class
                    .getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI());
        } catch (URISyntaxException | NullPointerException e) {
            throw new IOException("cannot locate the tamboui-devtools agent", e);
        }
        if (Files.isRegularFile(location)) {
            return location;
        }
        return pack(location, workDir.resolve("tamboui-devtools-agent.jar"));
    }

    static Path pack(Path classes, Path jar) throws IOException {
        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.putValue("Premain-Class", DevAgent.class.getName());
        attrs.putValue("Can-Redefine-Classes", "true");
        attrs.putValue("Can-Retransform-Classes", "true");
        Files.createDirectories(jar.getParent());
        try (OutputStream file = Files.newOutputStream(jar);
                JarOutputStream out = new JarOutputStream(file, manifest);
                Stream<Path> files = Files.walk(classes)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                String name = classes.relativize(p).toString().replace('\\', '/');
                if (name.equals("META-INF/MANIFEST.MF")) {
                    continue;
                }
                out.putNextEntry(new JarEntry(name));
                Files.copy(p, out);
                out.closeEntry();
            }
        }
        return jar;
    }
}
