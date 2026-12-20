# toolkit-app

A Toolkit DSL app: a long list, two text inputs and focus. Start it with `mvn tamboui-dev:run`,
scroll the list, press Tab and type into the inputs.

- **Hot swap:** in `Screen.java`, change titles, colours, borders, constraints, or wrap elements in
  a `panel(...)`: the list position, focus and typed text stay.
- **Restart with state:** add a field to `ToolkitDemo`: the app restarts with the same list
  position, text and focus.
- See the comments in `ToolkitDemo.java` for why the list and inputs live in fields.
