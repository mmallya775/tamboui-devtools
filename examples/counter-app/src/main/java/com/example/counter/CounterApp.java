package com.example.counter;

import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyEvent;
import io.github.mmallya775.tamboui.devtools.DevState;

/**
 * A tiny TamboUI app to try hot reload with.
 * <p>
 * Start it with {@code mvn tamboui-dev:run}, press + a few times, then edit {@link View} and
 * save: the change shows up immediately and the count stays where it was.
 */
public class CounterApp {

    public static void main(String[] args) throws Exception {
        // Survives restarts in dev mode; a plain new CounterState() otherwise.
        CounterState state = DevState.retain("counter", CounterState::new);

        try (var tui = TuiRunner.create()) {
            tui.run(
                    (event, runner) -> switch (event) {
                        case KeyEvent k
                        when k.isQuit() || k.isCharIgnoreCase('q') -> {
                            runner.quit();
                            yield false;
                        }
                        case KeyEvent k
                        when k.isChar('+') || k.isUp() -> {
                            state.increment();
                            yield true;
                        }
                        case KeyEvent k
                        when k.isChar('-') || k.isDown() -> {
                            state.decrement();
                            yield true;
                        }
                        case KeyEvent k
                        when k.isCharIgnoreCase('r') -> {
                            state.reset();
                            yield true;
                        }
                        default -> false;
                    },
                    frame -> View.render(frame, state));
        }
    }
}
