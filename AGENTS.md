# AGENTS.md

## Cursor Cloud specific instructions

Chunky is a Gradle multi-module Minecraft chunk pre-generator. The shared logic lives in
`common` (with the `nbt` region/NBT library); each other module (`bukkit`, `paper`, `folia`,
`fabric`, `forge`, `neoforge`, `sponge`) wraps it for a server platform and produces a
shaded jar in `<module>/build/libs/`.

### Build / test / lint
- Build everything (includes tests + shaded jars): `./gradlew build`
- Run tests only (JUnit 4, live only in `common`): `./gradlew test` or `./gradlew :chunky-common:test`
- There is no dedicated lint task; `build.gradle.kts` compiles with `-Xlint:none`. Compilation
  (part of `build`) is the effective static check.
- Gradle commands are documented in `.github/workflows/build.yml` (CI just runs `./gradlew build`).

### Non-obvious gotchas
- **Java 25 is required.** `build.gradle.kts` pins the toolchain and `--release` to Java 25, even
  though CI's `setup-java` still says 21. A JDK 25 (Temurin) is installed at
  `/usr/lib/jvm/jdk-25.0.3+9` and is auto-detected by Gradle's toolchain scanner. The Gradle
  launcher itself runs fine on the default Java 21; do not set `JAVA_HOME` to 21 expecting the
  build to use it — it will still provision the Java 25 toolchain for compilation.
- **A git tag must exist or Gradle configuration fails.** `commitsSinceLastTag()` in
  `build.gradle.kts` runs `git describe --tags`; if it exits non-zero the whole build aborts with
  `Process 'command 'git'' finished with non-zero exit value 128`. This repo's cloud remote has
  **no tags**, so a local fallback tag is created by the update script (`git tag 1.5` when
  `git describe --tags` fails). If you re-clone or lose tags, recreate one before building.

### Running / verifying the plugin (Bukkit family)
- `./gradlew build` produces `bukkit/build/libs/Chunky-Bukkit-<version>.jar`.
- Because the plugin is compiled to Java 25 bytecode, it must run on a **Java-25-capable server**.
  Paper 26.x (min Java 25) works; older Paper 1.21.x runs on Java 21 and rejects the jar with
  `UnsupportedClassVersionError` (class file version 69.0). Run such a server with the Java 25
  binary (`/usr/lib/jvm/jdk-25.0.3+9/bin/java`).
- To smoke-test: put the jar in a server's `plugins/` folder, set `eula=true`, start the server,
  then from the console run `chunky world <world>`, `chunky center 0 0`, `chunky radius 48`,
  `chunky start`. Look for `[Chunky] Task finished ... 100.00%` and `.mca` files under
  `world/dimensions/minecraft/overworld/region/`. Keep test servers outside `/workspace` so they
  do not pollute the repo/git status.
