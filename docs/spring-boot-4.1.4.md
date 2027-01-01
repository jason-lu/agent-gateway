# Spring Boot 4.1.4 upgrade

Baseline verified in the root Gradle build and local web JAR: Boot 4.1.2,
Framework 7.0.10, Security 7.1.2 and Tomcat 11.0.27. No baseline test run.

Plan and acceptance criteria

- [x] Confirm the current plugin version and five included Gradle modules.
- [x] Update the shared Boot plugin to 4.1.4.
- [x] Run all Gradle test tasks afresh. Record totals, skips and failures.
      Require zero failures and errors.
- [x] Build the web bootJar and verify Boot 4.1.4, Framework 7.0.12,
      Security 7.1.4 and Tomcat 11.0.30 in the archive.

## Results

The first run had nine web failures with the local .env selecting react-agent.
The React loop rejected generic ChatModelClient mocks. One test timed out.
The same build passed using the application default for the test process.
Tests explicitly selecting react-agent still ran. No .env or test edits.

~~~powershell
$env:AGENT_TURN_LOOP='tool-loop'
.\gradlew.bat test :web:bootJar --rerun-tasks --continue --console=plain
~~~

Windows, JDK 25.0.2. All 23 tasks executed. Gradle XML recorded 932 passed,
7 skipped, zero failures and zero errors. Pass counts were CLI 28, AgentScope
154, core 313, shell-runner 3 and web 434. The JAR contained all four target
versions. git diff --check passed.

Remaining coverage requires Linux for six shell tests and LIVE_LLM=1 with
service access for one opt-in smoke test. No deployment performed.
