package com.example.chaos;

import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.text.Line;

/** The help line; a second file for edits that touch two files at once. */
final class Footer {

    private Footer() {}

    static Line line() {
        // CHAOS-FOOTER-BEGIN
        String mark = "foot=F0";
        // CHAOS-FOOTER-END
        return Line.styled(" F1 list  F2 form  F3 clock  + count  q quit  " + mark, Style.EMPTY.fg(Color.DARK_GRAY));
    }
}
