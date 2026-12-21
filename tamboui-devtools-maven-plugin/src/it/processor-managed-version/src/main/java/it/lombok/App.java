package it.lombok;

import java.nio.file.Files;
import java.nio.file.Path;

/** Edits a Lombok-using source while the dev session runs, then reports what the session did. */
public class App {
    public static void main(String[] args) throws Exception {
        System.out.println("IT app started"); // from here on the app owns the terminal
        Path source = Path.of("src/main/java/it/lombok/Greeter.java");
        Path status = Path.of("target/tamboui-dev/compile.status");
        Files.writeString(source, Files.readString(source).replace("\"v1 \"", "\"v2 \""));

        long deadline = System.currentTimeMillis() + 30_000;
        while (!Files.exists(status) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        String result = Files.exists(status) ? Files.readString(status).strip() : "no compile";
        System.out.println("IT compile status: " + result.lines().findFirst().orElse(""));

        Greeter greeter = new Greeter("lombok");
        while (!greeter.greet().startsWith("v2") && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        System.out.println("IT greet: " + greeter.greet());
    }
}
