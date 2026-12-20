package io.github.mmallya775.tamboui.devtools.internal;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.function.BooleanSupplier;

/**
 * Minimal logger for the dev session. Always appends to the session log file; echoes to a console
 * stream only when allowed, because while the app runs the terminal belongs to the app.
 */
public final class DevLog {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final Path file;
    private final String source;
    private final PrintStream console;
    private final BooleanSupplier consoleAllowed;

    /**
     * @param file           the log file (created on first write), or null for console only
     * @param source         short tag, e.g. "agent" or "dev"
     * @param console        where to echo, or null for never
     * @param consoleAllowed whether echoing is allowed right now
     */
    public DevLog(Path file, String source, PrintStream console, BooleanSupplier consoleAllowed) {
        this.file = file;
        this.source = source;
        this.console = console;
        this.consoleAllowed = consoleAllowed;
    }

    /**
     * Logs a line.
     *
     * @param message the message
     */
    public synchronized void info(String message) {
        if (file != null) {
            String line = LocalTime.now().format(TIME) + " [" + source + "] " + message + System.lineSeparator();
            try {
                Files.writeString(
                        file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
                // logging must never break the app
            }
        }
        if (console != null && consoleAllowed.getAsBoolean()) {
            console.println("[tamboui-dev] " + message);
            console.flush();
        }
    }

    /**
     * @param file the log file
     * @return a logger that only writes to the file
     */
    public static DevLog fileOnly(Path file, String source) {
        return new DevLog(file, source, null, () -> false);
    }
}
