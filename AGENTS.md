# Repository Guidelines

## Project Structure

LivingCity targets Minecraft 1.20.1 with Fabric and Java 17. Check `gradle.properties` for current versions.

- `sim/src/citysim/` contains the Minecraft-independent simulation and its regressions.
- `src/main/java/com/livingcity/` holds Fabric integration, including `sensor/`, `data/`, and `stage/`. Client code lives in `src/client/`.
- `src/main/resources/assets/livingcity/` contains models, textures, and translations. Blueprints live in `src/main/resources/data/livingcity/blueprints/`. Datagen writes to `src/main/generated/`.
- `src/offline/` runs headless worlds. `tools/city-map.html` serves both live and offline maps. `tools/blueprint-converter/` handles blueprint conversion.

## Build and Run

Use JDK 17 and the Gradle wrapper from the repository root. Use `./gradlew` on Unix-like systems.

- `.\gradlew.bat --no-daemon build` builds the mod and runs the configured regressions. Find JARs in `build/libs/`.
- `.\gradlew.bat --no-daemon runClient` launches Minecraft for manual checks. The local Windows `start-client.cmd` uses machine-specific JDK and Gradle cache paths.
- `.\gradlew.bat --no-daemon simTest ledgerSaveTest offlineEconomyTest` runs the core, save/integration, and offline economy suites.

## Style and Architecture

Use UTF-8 and match nearby formatting. New Java uses four-space indentation, PascalCase types, lowerCamelCase methods and fields, and UPPER_SNAKE_CASE constants. Avoid unrelated reformatting.

Read `README.md` and the relevant subsystem notes under the sibling `../02-项目笔记/` directory when available. Sensors supply observations, the core owns logical state, and the presentation layer applies committed changes asynchronously. Reserve valid logical sites before delivering new ordinary buildings. Keep core progress independent of physical writes and blueprint availability. Preserve stable IDs, save compatibility, and exactly-once settlement. Resolve required dependencies before committing a simulation turn, yielding across ticks where needed. Use bounded queries and version persisted caches when their rules change.

## Testing

Fabric and save tests live in `src/test/`. Offline tests live in `src/offlineTest/`. Follow the existing Java assertion runners. Name new suites `<Subsystem>Test` or `<Subsystem>Regression` and register them with the appropriate runner. Cover the reported failure and relevant save/reload behavior. For map changes, run `node tools/test-map-dev4.cjs` with Node 22+ and set `CHROME_PATH` to Chromium if needed. Exercise planning changes across terrains and with physical writes paused.

## Commits and Pull Requests

Use the history’s short, prefixed subjects, such as `fix: reject conflicting road reservations`. In PRs, describe gameplay or save effects, list verification results and skipped in-game tests, link relevant issues, and include screenshots for visual changes. Keep local saves, logs, and build outputs out of commits.
