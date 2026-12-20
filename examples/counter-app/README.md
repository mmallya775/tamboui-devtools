# counter-app

The smallest DevTools app: a counter, kept across restarts with `DevState`. Start it with
`mvn tamboui-dev:run` (or with Gradle, see `build.gradle.kts`) and press `+` a few times.

The example builds against DevTools from this repository (`0.2.0-SNAPSHOT`): run `mvn install`
in the repository root first, or add `-Dtamboui-devtools.version=0.1.0` to use the release.

- **Hot swap:** in `View.java`, change a title or colour, save: the count stays.
- **Lambdas and helpers:** extract part of `render` into a new `private static` method, or add a
  `.map(s -> ...)`: still swapped in place.
- **Compile error badge:** break `View.java` and save; fix it and the badge goes away.
- **Restart with state:** add a field to `CounterState` and save: the app restarts with the same count.
