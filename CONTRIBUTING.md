# Contributing to Staffix

Issues and pull requests are welcome. The most useful thing a change
can be is *narrow*: one topic, tests that fail without it, and a description of what you measured.

## Building

```bash
./mvnw -T1C clean install
```

The plugin versions, the test libraries and the release setup come from the parent POM,
[`org.lolaf:lolaf-parent`](https://github.com/lolaf-org/parent-pom); its README lists the properties a module can set.

**JDK 17 or newer is required to build**, even though the library itself runs on JDK 11 and ships Java 11 bytecode:
the test stack needs 17, and the shared surefire arguments include a flag that JDK 16 and older reject outright. The
build enforces this and says so.

**No toolchains are needed.** Nothing in Staffix reaches a `java.base` internal at compile time, so every module
compiles with `maven.compiler.release=11` under whichever JDK is running Maven, and CI provisions one.

## What the build checks, beyond the tests

Several things fail the build that are easy to trip over and easy to fix:

- **Javadoc references.** Javadoc runs with `-Xdoclint:all,-missing`, so a `{@link}`, `@see` or `@throws` that does
  not resolve is an error, as is raw HTML in a comment — write `{@code List<String>}`, not `List<String>`. It reads a
  delomboked copy of the sources, which is why a `{@link}` to a Lombok-generated accessor resolves.
- **Licence headers.** Every source file carries the Apache header; `./mvnw license:format` adds it to a new file.
- **Enforcer rules**, which state the Maven and JDK minimums above, and forbid a release depending on a snapshot.

## Tests

- **Do not give a module its own `<argLine>`.** It replaces the shared surefire arguments wholesale, and what falls
  out is silent. Add arguments with `surefire.argLine.extra` instead.
- **The Oracle tests only run in a release**, as Oracle is slow to start. Run them with `-Poracle-tests` when you change
  a JDBC store or its tables. They need Docker, as the PostgreSQL ones do.

## Pull requests

Work on a branch, open a PR against `main`, and let CI finish — it builds and tests every module on a cold runner.
There is no CLA: contributions are under the [Apache License 2.0](LICENSE.txt), the same licence the project ships
under.

Security problems do not go in an issue or a PR — see [SECURITY.md](SECURITY.md).
