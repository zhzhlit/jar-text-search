# Jar Text Search (IntelliJ IDEA Plugin)

Search string literals inside decompiled `.class` bytecode and resource files across all project dependency JARs directly from IntelliJ IDEA's native **Search Everywhere** popup.

## Features

- **Native Search Everywhere Tab (`Jar Text`)**: Sits right beside `Classes / Files / Symbols / Text`, or open directly via `Ctrl + Alt + J` (`Edit → Find → Search Text in Dependency JARs`).
- **Exact Method & Line Navigation**: Parses JVM constant pool and `LineNumberTable` to navigate directly to the matching method / line in IDEA's decompiled viewer.
- **Multi-Keyword AND Query**: Separate multiple terms with `&&` (e.g. `.parent && META-INF`).
- **Resource File Search**: Also scans `.xml`, `.properties`, `.yml`, `.factories`, `.components`, `META-INF/services/*` inside JARs.
- **Customizable Priority Packages**: Configure your own priority package prefixes in `Settings → Tools → Jar Text Search` (e.g. `com.mycompany., org.myteam.`) to rank internal libraries first.

## Build Locally

```bash
./gradlew buildPlugin
```

Output ZIP: `build/distributions/jar-text-search-1.0.0.zip`

Install in IntelliJ IDEA: `Settings → Plugins → ⚙️ → Install Plugin from Disk...` and select the ZIP.

## Upload to JetBrains Marketplace

1. Update `<id>`, `<vendor>` in `src/main/resources/META-INF/plugin.xml` and `group` in `build.gradle.kts` to your own publisher ID / domain.
2. Run `./gradlew buildPlugin` to produce the ZIP.
3. Upload the ZIP at https://plugins.jetbrains.com/ (or configure `PUBLISH_TOKEN` and run `./gradlew publishPlugin`).
