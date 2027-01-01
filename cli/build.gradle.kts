plugins {
    application
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

application {
    mainClass = "dev.kualu.Main"
}

// Run from the Gradle root so `.env` and `mcp.json` resolve where the README says
// they live ("project root"); wire stdin so the console works from a terminal.
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
    standardInput = System.`in`
}

dependencies {
    implementation(project(":llm-core"))
    implementation(project(":llm-agentscope"))
    implementation("org.slf4j:slf4j-api:2.0.17")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")

    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("triageReplay") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.kualu.TriageReplay"
    workingDir = rootProject.projectDir
}
