`parser.jar` is a checked-in build artifact compiled from `../src/main/kotlin/Main.kt`. `api-core` runs it directly, so it must be rebuilt and committed after any change to the source.

Rebuild (Gradle, Java 8 bytecode, Kotlin runtime included, PDFBox excluded):

```
./gradlew parserJar
```

CI runs `scripts/check-parser-jar.sh`, which fails if the committed jar's output differs from a fresh build's on any fixture.

`api-core` invokes it as:

```
java -cp "dist/parser.jar:libs/pdfbox-2.0.31.jar:libs/fontbox-2.0.31.jar:libs/commons-logging-1.2.jar" MainKt --json <pdf-path>
```
