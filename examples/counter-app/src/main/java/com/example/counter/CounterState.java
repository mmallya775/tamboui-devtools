package com.example.counter;

import java.io.Serializable;
import java.util.ArrayDeque;
import java.util.Deque;

/** Application state. Serializable so DevState can carry it across restarts. */
public class CounterState implements Serializable {

    private int count;
    private final Deque<String> history = new ArrayDeque<>();

    int count() {
        return count;
    }

    Deque<String> history() {
        return history;
    }

    void increment() {
        count++;
        log("+1 -> " + count);
    }

    void decrement() {
        count--;
        log("-1 -> " + count);
    }

    void reset() {
        count = 0;
        log("reset");
    }

    private void log(String entry) {
        history.addFirst(entry);
        while (history.size() > 50) {
            history.removeLast();
        }
    }
}
