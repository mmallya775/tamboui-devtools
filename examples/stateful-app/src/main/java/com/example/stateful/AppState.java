package com.example.stateful;

import dev.tamboui.widgets.list.ListState;
import dev.tamboui.widgets.table.TableState;
import dev.tamboui.widgets.tabs.TabsState;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Everything the user can change by pressing keys: selections, scroll offsets and the active tab.
 * <p>
 * It lives in ordinary objects owned by the app, so a hot swap of {@link View} leaves it alone.
 * It is deliberately not kept with {@code DevState}, so a restart shows what is lost without it.
 */
final class AppState {

    static final String[] TAB_TITLES = {"List", "Table", "Text"};

    final List<String> items = IntStream.rangeClosed(1, 200)
            .mapToObj(i -> "Item %03d".formatted(i))
            .toList();
    final List<String[]> rows = IntStream.rangeClosed(1, 150)
            .mapToObj(i -> new String[] {"R%03d".formatted(i), "host-" + (i % 7), Integer.toString(i * 37 % 1000)})
            .toList();
    final List<String> lines = IntStream.rangeClosed(1, 300)
            .mapToObj(i -> "Line %03d  the quick brown fox jumps over the lazy dog".formatted(i))
            .toList();

    final TabsState tabs = new TabsState(0);
    final ListState list = new ListState();
    final TableState table = new TableState();
    int textScroll;

    AppState() {
        list.select(0);
        table.select(0);
    }

    int tab() {
        return tabs.selected() == null ? 0 : tabs.selected();
    }

    /** Moves the selection (or the text) of the active tab by {@code delta} rows. */
    void move(int delta) {
        switch (tab()) {
            case 0 -> list.select(clamp(selected(list.selected()) + delta, items.size()));
            case 1 -> table.select(clamp(selected(table.selected()) + delta, rows.size()));
            default -> textScroll = Math.max(0, Math.min(textScroll + delta, lines.size() - 1));
        }
    }

    private static int selected(Integer index) {
        return index == null ? 0 : index;
    }

    private static int clamp(int index, int size) {
        return Math.max(0, Math.min(index, size - 1));
    }
}
