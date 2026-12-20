package com.example.stateful;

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
import dev.tamboui.widgets.table.Row;
import dev.tamboui.widgets.table.Table;
import dev.tamboui.widgets.tabs.Tabs;
import java.util.List;

/** All rendering lives here: edit it while the app runs. */
final class View {

    private View() {}

    static void render(Frame frame, AppState state) {
        List<Rect> rows = Layout.vertical()
                .constraints(Constraint.length(3), Constraint.fill(), Constraint.length(1))
                .split(frame.area());

        frame.renderStatefulWidget(
                Tabs.builder()
                        .titles(AppState.TAB_TITLES)
                        .highlightStyle(Style.EMPTY.fg(Color.YELLOW).bold())
                        .block(panel("Stateful demo"))
                        .build(),
                rows.get(0),
                state.tabs);

        List<Rect> body = Layout.horizontal()
                .constraints(Constraint.percentage(70), Constraint.fill())
                .split(rows.get(1));

        switch (state.tab()) {
            case 0 -> renderList(frame, body.get(0), state);
            case 1 -> renderTable(frame, body.get(0), state);
            default -> renderText(frame, body.get(0), state);
        }
        renderInfo(frame, body.get(1), state);

        frame.renderWidget(
                Paragraph.from(
                        Line.styled(" ←/→ tab   ↑/↓ move   PgUp/PgDn page   q quit", Style.EMPTY.fg(Color.DARK_GRAY))),
                rows.get(2));
    }

    private static void renderList(Frame frame, Rect area, AppState state) {
        frame.renderStatefulWidget(
                ListWidget.builder()
                        .items(state.items.toArray(String[]::new))
                        .highlightSymbol(">> ")
                        .highlightStyle(Style.EMPTY.fg(Color.BLACK).bg(Color.CYAN))
                        .scrollMode(ScrollMode.AUTO_SCROLL)
                        .block(panel("Items"))
                        .build(),
                area,
                state.list);
    }

    private static void renderTable(Frame frame, Rect area, AppState state) {
        frame.renderStatefulWidget(
                Table.builder()
                        .header(Row.from("Id", "Host", "Value").style(Style.EMPTY.bold()))
                        .rows(state.rows.stream().map(Row::from).toList())
                        .widths(Constraint.length(6), Constraint.length(10), Constraint.fill())
                        .highlightSymbol(">> ")
                        .highlightStyle(Style.EMPTY.fg(Color.BLACK).bg(Color.GREEN))
                        .block(panel("Hosts"))
                        .build(),
                area,
                state.table);
    }

    private static void renderText(Frame frame, Rect area, AppState state) {
        frame.renderWidget(
                Paragraph.builder()
                        .text(Text.from(state.lines.stream().map(Line::from).toList()))
                        .scroll(state.textScroll)
                        .block(panel("Log"))
                        .build(),
                area);
    }

    private static void renderInfo(Frame frame, Rect area, AppState state) {
        frame.renderWidget(
                Paragraph.builder()
                        .text(Text.from(
                                Line.from("tab=" + state.tab()),
                                Line.from("list sel=" + state.list.selected() + " off=" + state.list.offset()),
                                Line.from("table sel=" + state.table.selected() + " off=" + state.table.offset()),
                                Line.from("text scroll=" + state.textScroll)))
                        .block(panel("State"))
                        .build(),
                area);
    }

    private static Block panel(String title) {
        return Block.builder()
                .title(title)
                .borders(Borders.ALL)
                .borderType(BorderType.ROUNDED)
                .build();
    }
}
