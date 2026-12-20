package it.app;

import java.nio.file.Path;
import java.util.Arrays;

public class App {
    public static void main(String[] args) throws Exception {
        System.out.println("IT args=" + Arrays.toString(args));
        System.out.println("IT jvm=" + System.getProperty("it.jvm"));
        System.out.println("IT jvm2=" + System.getProperty("it.jvm2"));
        System.out.println("IT env=" + System.getenv("IT_ENV"));
        System.out.println("IT cwd=" + Path.of("").toAbsolutePath().getFileName());
        System.out.println("IT extra=" + Extra.VALUE);
        System.out.println("IT filtered="
                + new String(App.class.getResourceAsStream("/filtered.txt").readAllBytes()).strip());
        System.out.println("IT junit=" + (App.class.getResource("/org/junit/jupiter/api/Test.class") != null));
    }
}
