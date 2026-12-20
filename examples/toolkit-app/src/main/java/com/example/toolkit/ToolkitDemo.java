package com.example.toolkit;

import static dev.tamboui.toolkit.Toolkit.list;

import dev.tamboui.toolkit.app.ToolkitApp;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.elements.ListElement;
import dev.tamboui.widgets.input.TextInputState;
import java.util.List;
import java.util.stream.IntStream;

/**
 * A Toolkit DSL app to try hot reload with: a long selectable list, two text inputs, and Tab to
 * move the focus between them.
 * <p>
 * Start it with {@code mvn tamboui-dev:run}, scroll the list, type something, then edit
 * {@link Screen} and save: the selection, scroll position, focus and typed text all stay.
 * <p>
 * The state lives in objects this class keeps from frame to frame. Toolkit itself only keeps the
 * focused element's id. A {@link ListElement} holds its selection and scroll offset inside
 * itself, so the same instance is reused; a text input's text lives in a {@link TextInputState}.
 */
public class ToolkitDemo extends ToolkitApp {

    final List<String> fruits = IntStream.rangeClosed(1, 120)
            .mapToObj(i -> "Fruit %03d".formatted(i))
            .toList();

    /** Reused on every frame: it owns the selection and scroll offset. Configured in {@link Screen}. */
    final ListElement<?> fruitList = list().id("fruits").focusable();

    final TextInputState name = new TextInputState();
    final TextInputState note = new TextInputState();

    public static void main(String[] args) throws Exception {
        new ToolkitDemo().run();
    }

    @Override
    protected Element render() {
        return Screen.render(this, runner().focusManager().focusedId());
    }
}
