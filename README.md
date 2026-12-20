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
    <version>0.1.0</version>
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
  positions, selections, focus and typed text surviving reloads; [css-app](examples/css-app) a
  stylesheet edit. Each has a short README of what to try.
- [CHANGELOG.md](CHANGELOG.md): what each release changed, and what's on `develop` but not
  released yet.
- [CLAUDE.md](CLAUDE.md): architecture and guidelines for contributors (people and AI assistants).

Requires JDK 25 or newer and TamboUI 0.2.0 or newer (see [supported versions](docs/guide.md#supported-versions)).

## Why this exists

I build terminal apps with TamboUI, and I kept running into the same wall. My IDE's run window
has no real terminal, so I ran my apps from a terminal with `mvn compile exec:java`. Every time I
changed a label, a colour or a layout, I had to stop the app, start it again, and click my way
back to the screen I was working on. The state I had built up was gone each time.

Coming from Spring Boot, I missed what Spring Boot DevTools gives you: save a file and see the
change in the running app a moment later. Nothing like that existed for TamboUI, so I decided to
build it.

I built it with [Claude Code](https://claude.com/claude-code), Anthropic's AI coding assistant,
and I want to be upfront about that. I brought the problem, decided what the tool should do,
made the design calls and tested it on my own apps. Claude Code wrote much of the code, tests and
documentation. Commits it contributed to carry a `Co-Authored-By: Claude` trailer.

It started as a prototype for my own workflow, and it has already changed how I work: I now
tweak a screen while it's running instead of restarting it dozens of times an hour. If you build
TamboUI apps too, I hope it does the same for you. Issues, ideas and pull requests are welcome.

## License

[MIT](LICENSE), the same license as TamboUI.
