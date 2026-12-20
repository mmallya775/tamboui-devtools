package com.example.chaos;

import dev.tamboui.widgets.list.ListState;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** All state of the widgets app: collections, records, enums, and a clock fed by a background thread. */
final class Model {

    enum Screen {
        LIST,
        FORM,
        CLOCK
    }

    enum Priority {
        LOW,
        MID,
        HIGH
    }

    record Task(int id, String title, Priority priority, boolean done) {
        Task toggled() {
            return new Task(id, title, priority, !done);
        }
    }

    final List<Task> tasks = new ArrayList<>();
    final Map<Priority, Integer> perPriority = new EnumMap<>(Priority.class);
    final ListState list = new ListState();
    Screen screen = Screen.LIST;
    int counter;
    String input = "";
    long ticks;
    int progress;

    Model() {
        for (int i = 1; i <= 150; i++) {
            Priority p = Priority.values()[i % 3];
            tasks.add(new Task(i, "Task %03d".formatted(i), p, false));
            perPriority.merge(p, 1, Integer::sum);
        }
        list.select(0);
    }

    /** Called on the render thread every 100 ms. */
    void tick() {
        ticks++;
        progress = (int) (ticks % 101);
    }

    int selected() {
        return list.selected() == null ? 0 : list.selected();
    }

    void move(int delta) {
        list.select(Math.max(0, Math.min(selected() + delta, tasks.size() - 1)));
    }

    void toggle() {
        int i = selected();
        tasks.set(i, tasks.get(i).toggled());
    }

    long done() {
        return tasks.stream().filter(Task::done).count();
    }
}
