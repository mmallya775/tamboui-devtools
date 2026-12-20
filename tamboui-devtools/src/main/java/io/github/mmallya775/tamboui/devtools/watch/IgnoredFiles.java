package io.github.mmallya775.tamboui.devtools.watch;

import java.nio.file.Path;
import java.util.Set;

/**
 * Files that editors, IDEs, operating systems and atomic writers create next to real files.
 * They are never sources or resources: copying them into the classes directory, or treating them
 * as changes, would restart the app while a file is merely being edited.
 */
public final class IgnoredFiles {

    private static final Set<String> NAMES =
            Set.of(".DS_Store", "Thumbs.db", "desktop.ini", "4913" /* vim's write-permission probe */);
    private static final String[] SUFFIXES = {
        "~", ".swp", ".swo", ".swx", ".tmp", ".bak", "___jb_tmp___", "___jb_old___" /* IntelliJ safe write */
    };

    private IgnoredFiles() {}

    /**
     * @param file a file path
     * @return whether the file is editor or system noise
     */
    public static boolean isIgnored(Path file) {
        Path fileName = file.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        if (NAMES.contains(name)
                || name.startsWith(".#") /* emacs lock */
                || (name.length() > 1 && name.startsWith("#") && name.endsWith("#")) /* emacs autosave */) {
            return true;
        }
        for (String suffix : SUFFIXES) {
            if (name.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }
}
