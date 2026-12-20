package com.example.chaos;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.row;
import static dev.tamboui.toolkit.Toolkit.text;
import static dev.tamboui.toolkit.Toolkit.textInput;

import dev.tamboui.toolkit.element.Element;
import java.util.function.Supplier;

/** Toolkit rendering. The CHAOS regions are rewritten by tools/chaos.py. */
final class ToolkitView {

    // CHAOS-FIELDS-BEGIN
    // CHAOS-FIELDS-END

    private ToolkitView() {}

    static Element render(ToolkitMain app, String focusedId) {
        StringBuilder lines = new StringBuilder();
        Supplier<String> unused = () -> "x";
        // CHAOS-BODY-BEGIN
        lines.append("body=B0 ");
        // CHAOS-BODY-END
        return column(
                panel(text(" Chaos toolkit ").addClass("title")).length(3),
                row(
                                app.planetList
                                        .items(app.planets)
                                        .title("Planets")
                                        .highlightSymbol(">> ")
                                        .autoScroll()
                                        .fill(),
                                column(
                                                textInput(app.note)
                                                        .id("note")
                                                        .title("Note")
                                                        .placeholder("type")
                                                        .length(3),
                                                text("focus=" + focusedId + ";").length(1),
                                                text("sel=" + app.planetList.selected() + ";")
                                                        .length(1),
                                                text("inp=" + app.note.text() + ";")
                                                        .length(1),
                                                text("ticks=" + app.ticks).length(1),
                                                text("CSSMARK")
                                                        .addClass("cssmark")
                                                        .length(1))
                                        .fill())
                        .fill(),
                text(lines.toString()).length(1),
                text(Footer.line().rawContent()).addClass("status").length(1));
    }

    // CHAOS-HELPERS-BEGIN
    // CHAOS-HELPERS-END
}
