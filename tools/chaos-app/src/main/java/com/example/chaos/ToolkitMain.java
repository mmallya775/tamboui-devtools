package com.example.chaos;

import static dev.tamboui.toolkit.Toolkit.list;

import dev.tamboui.css.engine.StyleEngine;
import dev.tamboui.toolkit.app.ToolkitRunner;
import dev.tamboui.toolkit.elements.ListElement;
import dev.tamboui.widgets.input.TextInputState;
import java.util.List;
import java.util.stream.IntStream;

/** Toolkit DSL styled by styles/chaos.tcss: a list, a text input, Tab moves the focus. */
public class ToolkitMain {

    final List<String> planets = IntStream.rangeClosed(1, 80)
            .mapToObj(i -> "Planet %03d".formatted(i))
            .toList();

    final ListElement<?> planetList = list().id("planets").focusable();
    final TextInputState note = new TextInputState();
    long ticks;

    public static void main(String[] args) throws Exception {
        new ToolkitMain().run();
    }

    void run() throws Exception {
        StyleEngine styles = StyleEngine.create();
        styles.loadStylesheet("/styles/chaos.tcss");
        try (ToolkitRunner runner = ToolkitRunner.builder().styleEngine(styles).build()) {
            Thread clock = new Thread(
                    () -> {
                        while (true) {
                            try {
                                Thread.sleep(100);
                            } catch (InterruptedException e) {
                                return;
                            }
                            runner.runOnRenderThread(() -> ticks++);
                        }
                    },
                    "chaos-clock");
            clock.setDaemon(true);
            clock.start();
            runner.run(() -> ToolkitView.render(this, runner.focusManager().focusedId()));
        }
    }
}
