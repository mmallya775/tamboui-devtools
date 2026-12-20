package io.github.mmallya775.tamboui.devtools.maven;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.apache.maven.model.Resource;

/**
 * Picks the resource directories whose files the dev session may copy into the classes directory
 * as they are. The session copies a changed file to the same relative path, unfiltered, so a
 * directory is left out (with a warning) when the build does anything else with it: filtering, or
 * a {@code targetPath}. Copying those raw would replace the build's output with a wrong file.
 */
final class ResourceRoots {

    private ResourceRoots() {}

    static List<Path> watchable(List<Resource> resources, Consumer<String> warn) {
        Map<Path, List<Resource>> byDirectory = new LinkedHashMap<>();
        for (Resource resource : resources) {
            if (resource.getDirectory() == null) {
                continue;
            }
            Path dir = Path.of(resource.getDirectory()).toAbsolutePath().normalize();
            byDirectory.computeIfAbsent(dir, d -> new ArrayList<>()).add(resource);
        }
        List<Path> result = new ArrayList<>();
        for (Map.Entry<Path, List<Resource>> entry : byDirectory.entrySet()) {
            Path dir = entry.getKey();
            if (!Files.isDirectory(dir)) {
                continue;
            }
            String reason = null;
            for (Resource resource : entry.getValue()) {
                if (resource.isFiltering()) {
                    reason = "are filtered";
                    break;
                }
                String target = resource.getTargetPath();
                if (target != null && !target.isBlank() && !target.equals(".")) {
                    reason = "go to targetPath '" + target + "'";
                    break;
                }
            }
            if (reason == null) {
                result.add(dir);
            } else {
                warn.accept("Resources in " + dir + " " + reason
                        + "; changes there are not applied in dev mode (restart the goal to pick them up).");
            }
        }
        return result;
    }
}
