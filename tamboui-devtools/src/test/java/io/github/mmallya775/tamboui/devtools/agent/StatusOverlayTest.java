package io.github.mmallya775.tamboui.devtools.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.tamboui.buffer.Buffer;
import dev.tamboui.layout.Rect;
import dev.tamboui.terminal.Frame;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StatusOverlayTest {

    @TempDir
    Path session;

    @Test
    void showsReloadBadgeBottomRight() {
        StatusOverlay overlay = StatusOverlay.forTesting(session.resolve("compile.status"));
        overlay.notifySwap(2, false);

        String last = render(overlay, 40, 5);
        assertTrue(last.endsWith(" ⟳ reloaded 2 classes "), "[" + last + "]");
    }

    @Test
    void compileErrorStaysUntilFixed() throws Exception {
        Path status = session.resolve("compile.status");
        StatusOverlay overlay = StatusOverlay.forTesting(status);

        Files.writeString(status, "ERROR\nApp.java:12: cannot find symbol\n");
        overlay.pollStatus();
        assertTrue(render(overlay, 60, 3).contains("compile error: App.java:12: cannot find symbol"));

        java.nio.file.attribute.FileTime stamp = Files.getLastModifiedTime(status);
        Files.writeString(status, "OK\n");
        Files.setLastModifiedTime(status, stamp); // same timestamp, as on coarse file systems
        overlay.pollStatus();
        assertEquals("", render(overlay, 60, 3).strip());
    }

    @Test
    void longMessagesAreTruncatedToTheWidth() throws Exception {
        Path status = session.resolve("compile.status");
        Files.writeString(status, "ERROR\n" + "x".repeat(200) + "\n");
        StatusOverlay overlay = StatusOverlay.forTesting(status);
        overlay.pollStatus();
        String last = render(overlay, 20, 2);
        assertEquals(20, last.length());
        assertTrue(last.endsWith("…"));
    }

    private static String render(StatusOverlay overlay, int width, int height) {
        Buffer buffer = Buffer.empty(Rect.of(width, height));
        overlay.process(Frame.forTesting(buffer));
        StringBuilder row = new StringBuilder();
        for (int x = 0; x < width; x++) {
            row.append(buffer.get(x, height - 1).symbol());
        }
        return row.toString();
    }
}
