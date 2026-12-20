package com.example.stateful;

import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyEvent;

/**
 * An app with real widget state to try hot reload with: a long list, a table and a scrolling
 * text, each remembering its selection and scroll offset, in three tabs.
 * <p>
 * Start it with {@code mvn tamboui-dev:run}, scroll around, then edit {@link View} (titles,
 * colours, borders, layout) and save: the change shows up and every scroll position stays put.
 */
public class StatefulApp {

    public static void main(String[] args) throws Exception {
        AppState state = new AppState();

        try (var tui = TuiRunner.create()) {
            tui.run(
                    (event, runner) -> {
                        if (!(event instanceof KeyEvent k)) {
                            return false;
                        }
                        if (k.isCharIgnoreCase('q') || k.isQuit()) {
                            runner.quit();
                            return false;
                        }
                        if (k.isRight() || k.isFocusNext()) {
                            state.tabs.selectNext(AppState.TAB_TITLES.length);
                        } else if (k.isLeft() || k.isFocusPrevious()) {
                            state.tabs.selectPrevious(AppState.TAB_TITLES.length);
                        } else if (k.isDown() || k.isChar('j')) {
                            state.move(1);
                        } else if (k.isUp() || k.isChar('k')) {
                            state.move(-1);
                        } else if (k.isPageDown()) {
                            state.move(10);
                        } else if (k.isPageUp()) {
                            state.move(-10);
                        } else {
                            return false;
                        }
                        return true;
                    },
                    frame -> View.render(frame, state));
        }
    }
}
