import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
    application
}

repositories { mavenCentral() }

// The same PDFBox jars api-core puts on its classpath (see dist/README.md), so the parser is
// compiled and tested against exactly what runs in production.
val pdfboxJars = files(
    "libs/pdfbox-2.0.31.jar",
    "libs/fontbox-2.0.31.jar",
    "libs/commons-logging-1.2.jar",
)

dependencies {
    implementation(pdfboxJars)

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
}

// dist/parser.jar has always been Java 8 bytecode; keep it so api-core's JVM needs no upgrade.
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_1_8) } }
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

// Only the tests (JUnit 6 needs Java 17) are compiled for a newer JVM; they never ship.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}
tasks.named<JavaCompile>("compileTestJava") {
    sourceCompatibility = "17"
    targetCompatibility = "17"
}
listOf("testCompileClasspath", "testRuntimeClasspath").forEach {
    configurations.named(it) { attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17) } }
}

application { mainClass.set("MainKt") }

tasks.named<JavaExec>("run") { workingDir = projectDir }

tasks.test {
    useJUnitPlatform()
    workingDir = projectDir
    inputs.dir("tests")
    // ./gradlew test -PupdateSnapshots rewrites tests/snapshots from the current parser output.
    systemProperty("updateSnapshots", project.hasProperty("updateSnapshots").toString())
    // ./gradlew test -PdraftExpected writes tests/expected/<name>.json for fixtures that have none (review before committing).
    systemProperty("draftExpected", project.hasProperty("draftExpected").toString())
    outputs.upToDateWhen { !project.hasProperty("updateSnapshots") && !project.hasProperty("draftExpected") }
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

/**
 * dist/parser.jar: the parser classes plus the Kotlin runtime (what `kotlinc -include-runtime`
 * produced before), without PDFBox, which api-core supplies from libs/. Built reproducibly so
 * CI can check that the committed jar matches the source.
 */
val parserJar by tasks.registering(Jar::class) {
    group = "build"
    description = "Builds dist/parser.jar, the jar api-core runs."
    destinationDirectory.set(layout.projectDirectory.dir("dist"))
    archiveFileName.set("parser.jar")
    manifest { attributes("Main-Class" to "MainKt") }
    from(sourceSets.main.get().output)
    val runtime = configurations.runtimeClasspath.get()
    dependsOn(runtime)
    from({ (runtime - pdfboxJars).map { zipTree(it) } }) {
        exclude("META-INF/versions/**", "module-info.class", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
