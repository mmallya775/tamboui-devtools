package it.preview;

import java.nio.file.Files;
import java.nio.file.Path;

/** Starts only with preview features enabled; edits a source and reports the session's compile. */
public class App {
    public static void main(String[] args) throws Exception {
        System.out.println("IT preview app started: " + Text.value());
        Path source = Path.of("src/main/java/it/preview/Text.java");
        Path status = Path.of("target/tamboui-dev/compile.status");
        Files.writeString(source, Files.readString(source).replace("\"v1 \"", "\"v2 \""));
        long deadline = System.currentTimeMillis() + 30_000;
        while (!Files.exists(status) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        String result = Files.exists(status) ? Files.readString(status).strip() : "no compile";
        System.out.println("IT compile status: " + result.lines().findFirst().orElse(""));
    }
}
