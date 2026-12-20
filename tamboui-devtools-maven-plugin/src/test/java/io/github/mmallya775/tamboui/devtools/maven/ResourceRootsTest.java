package io.github.mmallya775.tamboui.devtools.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.maven.model.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResourceRootsTest {

    @TempDir
    Path tmp;

    private final List<String> warnings = new ArrayList<>();

    @Test
    void plainRootsAreWatched() throws Exception {
        Path main = dir("res");
        assertEquals(List.of(main), ResourceRoots.watchable(List.of(resource(main)), warnings::add));
        assertEquals(List.of(), warnings);
    }

    @Test
    void missingRootsAreLeftOutSilently() {
        assertEquals(List.of(), ResourceRoots.watchable(List.of(resource(tmp.resolve("none"))), warnings::add));
        assertEquals(List.of(), warnings);
    }

    @Test
    void filteredRootsAreNotCopiedRaw() throws Exception {
        Path plain = dir("plain");
        Path filtered = dir("filtered");
        Resource f = resource(filtered);
        f.setFiltering(true);

        assertEquals(List.of(plain), ResourceRoots.watchable(List.of(resource(plain), f), warnings::add));
        assertEquals(1, warnings.size());
        assertEquals(
                "Resources in " + filtered + " are filtered; changes there are not applied in dev mode "
                        + "(restart the goal to pick them up).",
                warnings.get(0));
    }

    @Test
    void aDirectoryThatIsAlsoFilteredElsewhereIsLeftOut() throws Exception {
        // the common split: <filtering> for a few files, a second entry for the rest of the directory
        Path res = dir("res");
        Resource filtered = resource(res);
        filtered.setFiltering(true);
        filtered.addInclude("app.properties");
        Resource rest = resource(res);
        rest.addExclude("app.properties");

        assertEquals(List.of(), ResourceRoots.watchable(List.of(filtered, rest), warnings::add));
        assertEquals(1, warnings.size());
    }

    @Test
    void rootsWithATargetPathAreLeftOut() throws Exception {
        Path assets = dir("assets");
        Resource r = resource(assets);
        r.setTargetPath("static");

        assertEquals(List.of(), ResourceRoots.watchable(List.of(r), warnings::add));
        assertEquals(
                List.of("Resources in " + assets + " go to targetPath 'static'; changes there are not applied in "
                        + "dev mode (restart the goal to pick them up)."),
                warnings);
    }

    @Test
    void duplicatesAreWatchedOnce() throws Exception {
        Path res = dir("res");
        assertEquals(List.of(res), ResourceRoots.watchable(List.of(resource(res), resource(res)), warnings::add));
    }

    private Path dir(String name) throws Exception {
        return Files.createDirectories(tmp.resolve(name));
    }

    private static Resource resource(Path dir) {
        Resource r = new Resource();
        r.setDirectory(dir.toString());
        return r;
    }
}
