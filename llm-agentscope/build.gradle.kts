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

/**
 * Compile-scope dependencies of agentscope-core 2.0.5 that nothing in agentscope-core or the
 * OpenAI extension references (grep of their sources, P1.4), or that only back the OkHttp
 * transport we don't use (we use JdkHttpTransport). ~18 MB, mostly sqlite's native libs.
 * Declared on every AgentScope edge so the exclusion reaches web and cli too. Re-check on
 * every AgentScope upgrade: a NoClassDefFoundError from io.agentscope means one is needed.
 */
fun ModuleDependency.excludeUnused() {
    exclude(group = "org.xerial", module = "sqlite-jdbc")
    exclude(group = "io.github.bonede", module = "tree-sitter")
    exclude(group = "io.github.bonede", module = "tree-sitter-bash")
    exclude(group = "org.apache.commons", module = "commons-compress")
    exclude(group = "com.squareup.okhttp3")
    exclude(group = "com.squareup.okio")
}
dependencies {
    api(project(":llm-core"))

    // One exact 2.0.x version via the BOM; upgrades are deliberate and gated by the
    // client contract tests (docs/compose/spec/agentscope-migration.md).
    implementation(platform("io.agentscope:agentscope-bom:2.0.5"))
    implementation("io.agentscope:agentscope-core") { excludeUnused() }
    implementation("io.agentscope:agentscope-extensions-model-openai") { excludeUnused() }
    implementation("org.slf4j:slf4j-api:2.0.17")
    // MCP client (P2.2, spec S2.10). Used directly, not through AgentScope's wrapper; pinned to
    // the version agentscope-core 2.0.5 already pulls in so there is only one on the classpath.
    implementation("io.modelcontextprotocol.sdk:mcp:0.17.2")

    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
}

tasks.test {
    useJUnitPlatform()
}
