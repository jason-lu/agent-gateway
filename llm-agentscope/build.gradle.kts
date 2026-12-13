plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// Built on the classpath (no module-info): the AgentScope 2.0.x jars ship neither
// module-info nor Automatic-Module-Name (verified in the P0 spike).
dependencies {
    api(project(":llm-core"))

    // One exact 2.0.x version via the BOM; upgrades are deliberate and gated by the
    // client contract tests (docs/compose/spec/agentscope-migration.md).
    implementation(platform("io.agentscope:agentscope-bom:2.0.5"))
    implementation("io.agentscope:agentscope-core")
    implementation("io.agentscope:agentscope-extensions-model-openai")
    implementation("org.slf4j:slf4j-api:2.0.17")

    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
}

tasks.test {
    useJUnitPlatform()
}
