# css-app

A Toolkit app styled by a TamboUI stylesheet, `src/main/resources/styles/app.tcss`. Start it with
`mvn tamboui-dev:run` and move the selection with ↑/↓.

The example builds against DevTools from this repository (`0.2.0-SNAPSHOT`): run `mvn install`
in the repository root first, or add `-Dtamboui-devtools.version=0.1.0` to use the release.

- **Resource edit:** change `$accent: cyan;` in `app.tcss` to `magenta` and save: resources
  aren't code, so the app restarts with the new styles and the same selection.
- **Hot swap:** change a title or text in `CssApp.java`: swapped in place, no restart.
