# TamboUI DevTools

Hot reload for [TamboUI](https://github.com/tamboui/tamboui) terminal apps, in the spirit of
Spring Boot DevTools: edit your code, save, and the running app updates in about a tenth of a
second, **without losing its state**.

## Quick start

**1. Add the plugin** to your app's `pom.xml`:

```xml
<plugin>
    <groupId>io.github.mmallya775</groupId>
    <artifactId>tamboui-devtools-maven-plugin</artifactId>
    <version>0.1.0-SNAPSHOT</version>
    <configuration>
        <mainClass>com.example.App</mainClass> <!-- not needed if exec.mainClass is set -->
    </configuration>
</plugin>
```

**2. Start your app from a terminal** (IntelliJ's *Terminal* tab is fine; a *Run* configuration
isn't, because TamboUI needs a real TTY):

```bash
mvn tamboui-dev:run
```

**3. Edit and save.** Quit the app as usual to end the session.

Prefer a Run button? See [one-click start from IntelliJ](docs/guide.md#one-click-start-from-intellij).

> Until the plugin is on Maven Central, run `mvn install` in this repository once to put it in
> your local Maven repository.

## What happens when you save

| You change | Result |
|---|---|
| Code inside a method: render code, layout, text, colours, event handling | **Applied in place.** The screen repaints and your state stays. |
| Added or removed lambdas, private helper methods, `static final` constants | **Applied in place** too. Files using a changed constant are recompiled with it. |
| Fields, method signatures, non-private methods, records, enums, resources | **The app restarts automatically** and comes back on the same screen: data, scroll positions, selections and typed text are restored. |
| Something that doesn't compile | A badge in the corner shows the error; the app keeps running. |

## State across restarts

You don't need to do anything: after a restart, DevTools copies the previous run's objects into the
new ones before the first frame. Values you just changed in the code (a title, an initial list) keep
their new value. [How it works and what isn't restored](docs/guide.md#state-across-restarts).

For full control over a value, `DevState.retain("app", AppState::new)` keeps it explicitly; see
the guide.

## Learn more

- [User guide](docs/guide.md): all options, state restore and `DevState` in detail, IntelliJ tips,
  multi-module projects, Gradle, troubleshooting and how it works.
- [examples/counter-app](examples/counter-app): a small app to try it on.
  [stateful-app](examples/stateful-app) and [toolkit-app](examples/toolkit-app) show scroll
  positions, selections, focus and typed text surviving reloads.
- [CLAUDE.md](CLAUDE.md): architecture and guidelines for contributors (people and AI assistants).

Requires JDK 25 and TamboUI 0.7.0 or newer.

## How this project was made

This project was developed with [Claude Code](https://claude.com/claude-code), Anthropic's AI
coding assistant. I set the goals, made the design decisions and tested it on my own apps; much
of the code, tests and documentation was written by Claude Code. Commits it contributed to are
marked with a `Co-Authored-By: Claude` trailer.

## License

[MIT](LICENSE), the same license as TamboUI.
