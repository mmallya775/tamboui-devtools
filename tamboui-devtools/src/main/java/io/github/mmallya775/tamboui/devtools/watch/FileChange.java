package io.github.mmallya775.tamboui.devtools.watch;

import java.nio.file.Path;

/**
 * One changed file below a watched root.
 *
 * @param root     the watched root directory the file belongs to
 * @param relative the file path relative to {@code root}
 * @param kind     what happened to the file
 */
public record FileChange(Path root, Path relative, Kind kind) {

    /** Kinds of change. */
    public enum Kind {
        ADDED,
        MODIFIED,
        REMOVED
    }

    /**
     * @return the absolute path of the file
     */
    public Path path() {
        return root.resolve(relative);
    }

    /**
     * @return the relative path with '/' separators, e.g. {@code com/acme/App.class}
     */
    public String unixPath() {
        return relative.toString().replace('\\', '/');
    }

    /**
     * @param extension the extension including the dot, e.g. ".class"
     * @return whether the file has the extension
     */
    public boolean hasExtension(String extension) {
        return relative.getFileName().toString().endsWith(extension);
    }
}
