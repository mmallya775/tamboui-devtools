package it.preview;

public class Text {
    static String value() {
        Object n = 42;
        // a primitive type pattern: a preview language feature in Java 25 (JEP 507)
        return n instanceof int i ? "v1 " + i : "none";
    }
}
