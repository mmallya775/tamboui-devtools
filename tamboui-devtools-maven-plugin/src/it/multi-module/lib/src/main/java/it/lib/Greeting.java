package it.lib;

public class Greeting {
    public static String text() {
        return "hello from lib";
    }

    public static void main(String[] args) {
        System.out.println("IT lib main must not run");
    }
}
