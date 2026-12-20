package it.lombok;

import lombok.Getter;

@Getter
public class Greeter {
    private final String name;

    public Greeter(String name) {
        this.name = name;
    }

    public String greet() {
        return "v1 " + getName();
    }
}
