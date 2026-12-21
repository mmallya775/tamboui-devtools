package io.github.mmallya775.tamboui.devtools.launcher;

import java.io.Console;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/**
 * The terminal as it was before the app took it over. An app normally puts it back itself, but one
 * that is killed (kill -9, the kernel's out-of-memory killer, a JVM crash) can't. The session goes
 * on after a crash, and in raw mode the terminal wouldn't even turn Ctrl+C into a signal any more,
 * so there would be no way left to stop it from there.
 */
final class TerminalModes {

    /** Exit codes above this one mean "ended by signal (code - 128)". */
    private static final int SIGNAL_EXIT = 128;

    private static final int MAX_SIGNAL = 64;

    /**
     * What a TUI may have switched on: keyboard protocol, mouse reporting, bracketed paste, hidden
     * cursor, alternate screen (last: leaving it also puts the cursor back where the app started).
     */
    private static final String LEAVE_TUI =
            "\033[<u\033[?1000l\033[?1002l\033[?1003l\033[?1006l\033[?2004l\033[0m\033[?25h\033[?1049l";

    private static final Path TTY = Path.of("/dev/tty");

    private final String saved;

    private TerminalModes(String saved) {
        this.saved = saved;
    }

    /** Remembers the terminal's modes; without a terminal (or {@code stty}), restoring does nothing. */
    static TerminalModes save() {
        Console console = System.console();
        if (DevConfig.isWindows() || console == null || !console.isTerminal()) {
            return new TerminalModes(null);
        }
        return new TerminalModes(stty("-g"));
    }

    /**
     * Puts the terminal back after an app run that failed. Nothing may have been printed since.
     *
     * @param exitCode the run's exit code
     */
    void restore(int exitCode) {
        if (saved == null || exitCode == 0) {
            return;
        }
        // Only for an app that was killed: one that failed early, before using the terminal, has
        // printed a stack trace, and leaving a screen never entered would move the cursor over it.
        if (exitCode > SIGNAL_EXIT && exitCode <= SIGNAL_EXIT + MAX_SIGNAL) {
            try {
                Files.writeString(TTY, LEAVE_TUI, StandardOpenOption.WRITE);
            } catch (IOException e) {
                return; // the terminal is gone
            }
        }
        stty(saved);
    }

    private static String stty(String argument) {
        try {
            Process process = new ProcessBuilder("stty", argument)
                    .redirectInput(TTY.toFile())
                    .redirectError(new File("/dev/null"))
                    .start();
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            return process.exitValue() == 0 && !output.isEmpty() ? output : null;
        } catch (IOException e) {
            return null; // no stty, or no terminal any more
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
