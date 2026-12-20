package com.example.chaos;

import dev.tamboui.layout.Constraint;
import dev.tamboui.layout.Layout;
import dev.tamboui.layout.Rect;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.terminal.Frame;
import dev.tamboui.text.Line;
import dev.tamboui.text.Text;
import dev.tamboui.widgets.block.Block;
import dev.tamboui.widgets.block.BorderType;
import dev.tamboui.widgets.block.Borders;
import dev.tamboui.widgets.list.ListWidget;
import dev.tamboui.widgets.list.ScrollMode;
import dev.tamboui.widgets.paragraph.Paragraph;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Rendering. The CHAOS regions are rewritten by tools/chaos.py. */
final class View {

    // CHAOS-FIELDS-BEGIN
    // CHAOS-FIELDS-END

    private View() {}

    static void render(Frame frame, Model model) {
        List<Rect> rows = Layout.vertical()
                .constraints(Constraint.fill(), Constraint.length(8), Constraint.length(1))
                .split(frame.area());
        List<Rect> top = Layout.horizontal()
                .constraints(Constraint.percentage(60), Constraint.fill())
                .split(rows.get(0));

        switch (model.screen) {
            case LIST -> renderList(frame, top.get(0), model);
            case FORM -> renderForm(frame, top.get(0), model);
            case CLOCK -> renderClock(frame, top.get(0), model);
        }
        renderState(frame, top.get(1), model);

        List<Line> lines = new ArrayList<>();
        Supplier<String> unused = () -> "x";
        // CHAOS-BODY-BEGIN
        lines.add(Line.from("body=B0"));
        // CHAOS-BODY-END
        frame.renderWidget(
                Paragraph.builder().text(Text.from(lines)).block(panel("Chaos")).build(), rows.get(1));
        frame.renderWidget(Paragraph.from(Footer.line()), rows.get(2));
    }

    private static void renderList(Frame frame, Rect area, Model model) {
        frame.renderStatefulWidget(
                ListWidget.builder()
                        .items(model.tasks.stream()
                                .map(t -> (t.done() ? "[x] " : "[ ] ") + t.title() + " " + t.priority())
                                .toArray(String[]::new))
                        .highlightSymbol(">> ")
                        .highlightStyle(Style.EMPTY.fg(Color.BLACK).bg(Color.CYAN))
                        .scrollMode(ScrollMode.AUTO_SCROLL)
                        .block(panel("Tasks"))
                        .build(),
                area,
                model.list);
    }

    private static void renderForm(Frame frame, Rect area, Model model) {
        frame.renderWidget(
                Paragraph.builder()
                        .text(Text.from(Line.from("Type here:"), Line.from("> " + model.input + "_")))
                        .block(panel("Form"))
                        .build(),
                area);
    }

    private static void renderClock(Frame frame, Rect area, Model model) {
        int width = Math.max(0, area.width() - 4);
        int filled = width * model.progress / 100;
        frame.renderWidget(
                Paragraph.builder()
                        .text(Text.from(
                                Line.from("progress " + model.progress + "%"),
                                Line.from("#".repeat(filled) + ".".repeat(width - filled))))
                        .block(panel("Clock"))
                        .build(),
                area);
    }

    private static void renderState(Frame frame, Rect area, Model model) {
        frame.renderWidget(
                Paragraph.builder()
                        .text(Text.from(
                                Line.from("screen=" + model.screen),
                                Line.from("count=" + model.counter + ";"),
                                Line.from("sel=" + model.selected() + ";"),
                                Line.from("inp=" + model.input + ";"),
                                Line.from("done=" + model.done() + ";"),
                                Line.from("ticks=" + model.ticks),
                                Line.from("prio=" + model.perPriority)))
                        .block(panel("State"))
                        .build(),
                area);
    }

    // CHAOS-HELPERS-BEGIN
    // CHAOS-HELPERS-END

    private static Block panel(String title) {
        return Block.builder()
                .title(title)
                .borders(Borders.ALL)
                .borderType(BorderType.ROUNDED)
                .build();
    }
}
