package com.example.counter;

import dev.tamboui.layout.Constraint;
import dev.tamboui.layout.Layout;
import dev.tamboui.layout.Rect;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.terminal.Frame;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.text.Text;
import dev.tamboui.widgets.block.Block;
import dev.tamboui.widgets.block.BorderType;
import dev.tamboui.widgets.block.Borders;
import dev.tamboui.widgets.gauge.Gauge;
import dev.tamboui.widgets.paragraph.Paragraph;
import java.util.List;

/** All rendering lives here: edit it while the app runs. */
final class View {

    private View() {}

    static void render(Frame frame, CounterState state) {
        List<Rect> rows = Layout.vertical()
                .constraints(Constraint.length(3), Constraint.length(5), Constraint.length(3), Constraint.fill())
                .split(frame.area());

        frame.renderWidget(
                Paragraph.builder()
                        .text(Text.from(Line.from(
                                Span.styled(
                                        " TamboUI DevTools ",
                                        Style.EMPTY
                                                .fg(Color.BLACK)
                                                .bg(Color.CYAN)
                                                .bold()),
                                Span.raw("  edit View.java and save"))))
                        .block(panel("Hello"))
                        .build(),
                rows.get(0));

        frame.renderWidget(
                Paragraph.builder()
                        .text(Text.from(
                                Line.from(Span.styled(
                                        "Count: " + state.count(),
                                        Style.EMPTY.fg(Color.YELLOW).bold())),
                                Line.from("+/↑ increment   -/↓ decrement   r reset   q quit")))
                        .centered()
                        .block(panel("Counter"))
                        .build(),
                rows.get(1));

        int percent = Math.floorMod(state.count(), 101);
        frame.renderWidget(
                Gauge.builder()
                        .percent(percent)
                        .label(percent + "%")
                        .gaugeStyle(Style.EMPTY.fg(Color.GREEN))
                        .block(panel("Progress"))
                        .build(),
                rows.get(2));

        frame.renderWidget(
                Paragraph.builder()
                        .text(Text.from(state.history().stream().map(Line::from).toList()))
                        .block(panel("History"))
                        .build(),
                rows.get(3));
    }

    private static Block panel(String title) {
        return Block.builder()
                .title(title)
                .borders(Borders.ALL)
                .borderType(BorderType.ROUNDED)
                .build();
    }
}
