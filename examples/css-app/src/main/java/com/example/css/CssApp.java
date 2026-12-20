package com.example.css;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.list;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.text;

import dev.tamboui.css.engine.StyleEngine;
import dev.tamboui.toolkit.app.ToolkitRunner;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.elements.ListElement;
import java.util.List;

/**
 * A Toolkit app styled by a stylesheet, {@code src/main/resources/styles/app.tcss}.
 * <p>
 * Start it with {@code mvn tamboui-dev:run} and move the selection. Then edit {@code app.tcss}
 * and save: resources aren't code, so the app restarts with the new styles, and the selection
 * comes back. Edits to this class are hot-swapped as usual.
 */
public class CssApp {

    final List<String> planets = List.of("Mercury", "Venus", "Earth", "Mars", "Jupiter", "Saturn", "Uranus", "Neptune");

    /** Reused on every frame: it owns the selection. */
    final ListElement<?> planetList = list().id("planets").focusable();

    public static void main(String[] args) throws Exception {
        new CssApp().run();
    }

    void run() throws Exception {
        StyleEngine styles = StyleEngine.create();
        styles.loadStylesheet("/styles/app.tcss");
        try (ToolkitRunner runner = ToolkitRunner.builder().styleEngine(styles).build()) {
            runner.run(this::render);
        }
    }

    Element render() {
        return column(
                panel(text(" Stylesheet demo ").addClass("title")).length(3),
                planetList
                        .items(planets)
                        .title("Planets")
                        .highlightSymbol(">> ")
                        .fill(),
                text(" selected=" + planetList.selected() + "   ↑/↓ select   edit styles/app.tcss   q quit")
                        .addClass("status")
                        .length(1));
    }
}
