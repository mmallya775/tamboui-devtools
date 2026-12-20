# stateful-app

Widget state that must survive reloads: a list, a table and a scrolling text in three tabs, with
no `DevState`. Start it with `mvn tamboui-dev:run`, scroll with ↑/↓/PgDn and switch tabs with ←/→.

The example builds against DevTools from this repository (`0.2.0-SNAPSHOT`): run `mvn install`
in the repository root first, or add `-Dtamboui-devtools.version=0.1.0` to use the release.

- **Hot swap:** in `View.java`, change titles, colours, border types or layout constraints: the
  same rows stay selected and on screen.
- **Event handling:** change `state.move(10)` in `StatefulApp.java`: the next PgDn uses it.
- **Restart with state:** add a field to `AppState`: the app restarts, and every selection and
  scroll offset comes back by itself.
