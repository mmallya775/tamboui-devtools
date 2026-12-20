package com.example.toolkit;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.row;
import static dev.tamboui.toolkit.Toolkit.spacer;
import static dev.tamboui.toolkit.Toolkit.text;
import static dev.tamboui.toolkit.Toolkit.textInput;

import dev.tamboui.layout.Constraint;
import dev.tamboui.style.Color;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.element.StyledElement;

/** All rendering lives here: edit it while the app runs. */
final class Screen {

    private Screen() {}

    static Element render(ToolkitDemo app, String focusedId) {
        return column(header(), row(fruits(app), inputs(app, focusedId).fill()).fill(), footer());
    }

    private static Element header() {
        return panel(text(" Toolkit demo ").bold().cyan()).rounded().length(3);
    }

    private static Element fruits(ToolkitDemo app) {
        return app.fruitList
                .items(app.fruits)
                .title("Fruits")
                .rounded()
                .highlightColor(Color.CYAN)
                .highlightSymbol(">> ")
                .autoScroll()
                .constraint(Constraint.percentage(50));
    }

    private static StyledElement<?> inputs(ToolkitDemo app, String focusedId) {
        return column(
                textInput(app.name)
                        .id("name")
                        .title("Name")
                        .placeholder("type a name")
                        .rounded()
                        .focusedBorderColor(Color.YELLOW)
                        .length(3),
                textInput(app.note)
                        .id("note")
                        .title("Note")
                        .placeholder("type a note")
                        .rounded()
                        .focusedBorderColor(Color.GREEN)
                        .length(3),
                text("focus=" + focusedId).length(1),
                text("selected=" + app.fruitList.selected()).length(1),
                spacer());
    }

    private static Element footer() {
        return text(" Tab focus   ↑/↓ list   type into the inputs   Ctrl+C quit")
                .dim()
                .length(1);
    }
}
