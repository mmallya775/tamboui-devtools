package com.example.chaos;

import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.TickEvent;

/** TuiRunner + widgets: F1 list, F2 form, F3 clock; '+' counts, space toggles, q quits (not in the form). */
public class WidgetsApp {

    public static void main(String[] args) throws Exception {
        Model model = new Model();
        try (var tui = TuiRunner.create()) {
            Thread clock = new Thread(
                    () -> {
                        while (true) {
                            try {
                                Thread.sleep(100);
                            } catch (InterruptedException e) {
                                return;
                            }
                            tui.runOnRenderThread(model::tick);
                        }
                    },
                    "chaos-clock");
            clock.setDaemon(true);
            clock.start();
            tui.run(
                    (event, runner) -> {
                        if (event instanceof TickEvent) {
                            return true;
                        }
                        if (!(event instanceof KeyEvent k)) {
                            return false;
                        }
                        // CHAOS-CRASH-BEGIN
                        // CHAOS-CRASH-END
                        if (k.isKey(KeyCode.F1)) {
                            model.screen = Model.Screen.LIST;
                        } else if (k.isKey(KeyCode.F2)) {
                            model.screen = Model.Screen.FORM;
                        } else if (k.isKey(KeyCode.F3)) {
                            model.screen = Model.Screen.CLOCK;
                        } else if (model.screen == Model.Screen.FORM) {
                            if (k.isKey(KeyCode.BACKSPACE)) {
                                model.input =
                                        model.input.isEmpty() ? "" : model.input.substring(0, model.input.length() - 1);
                            } else if (k.code() == KeyCode.CHAR) {
                                model.input += k.string();
                            } else {
                                return false;
                            }
                        } else if (k.isCharIgnoreCase('q')) {
                            runner.quit();
                            return false;
                        } else if (k.isChar('+')) {
                            // CHAOS-STEP-BEGIN
                            model.counter += 1;
                            // CHAOS-STEP-END
                        } else if (k.isDown()) {
                            model.move(1);
                        } else if (k.isUp()) {
                            model.move(-1);
                        } else if (k.isChar(' ')) {
                            model.toggle();
                        } else {
                            return false;
                        }
                        return true;
                    },
                    frame -> View.render(frame, model));
        }
    }
}
