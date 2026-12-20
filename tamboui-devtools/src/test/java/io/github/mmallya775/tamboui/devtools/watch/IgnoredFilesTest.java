package io.github.mmallya775.tamboui.devtools.watch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IgnoredFilesTest {

    @Test
    void recognisesEditorAndSystemFiles() {
        for (String name : List.of(
                ".View.java.swp",
                "View.java~",
                ".#View.java",
                "#View.java#",
                "4913",
                "View.java___jb_tmp___",
                "View.java___jb_old___",
                ".DS_Store",
                "View.class.tmp")) {
            assertTrue(IgnoredFiles.isIgnored(Path.of("src", name)), name);
        }
        for (String name : List.of("View.java", "app.tcss", "View$1.class", "messages.properties", ".env", "#")) {
            assertFalse(IgnoredFiles.isIgnored(Path.of("src", name)), name);
        }
    }

    @Test
    void snapshotsDoNotSeeThem(@TempDir Path dir) throws Exception {
        DirectorySnapshot before = DirectorySnapshot.take(List.of(dir));
        Files.writeString(dir.resolve(".app.tcss.swp"), "x");
        Files.writeString(dir.resolve("app.tcss"), "x");
        List<FileChange> changes = before.changesTo(before.rescan(List.of(dir)));
        assertEquals(1, changes.size());
        assertEquals("app.tcss", changes.getFirst().unixPath());
    }
}
