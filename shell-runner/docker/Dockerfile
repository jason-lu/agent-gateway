# Build from the agent/ directory:
#   ./gradlew :shell-runner:installDist
#   docker build -f shell-runner/docker/Dockerfile -t agent-shell shell-runner

# Current Node.js LTS (until April 2029). Ubuntu's own package is version 18, which is end of life.
FROM node:26-bookworm-slim AS node

# The runner needs only a JRE; the JDK is for the users' own Java code.
FROM eclipse-temurin:25-jdk-noble

# Software that needs apt belongs here: users have no root in the container.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        bash build-essential ca-certificates curl file git jq less openssh-client \
        procps python3 python3-pip python3-venv ripgrep unzip wget zip \
    && rm -rf /var/lib/apt/lists/* \
    && (userdel --remove ubuntu 2>/dev/null || true) \
    && useradd --uid 1000 --create-home --shell /bin/bash agent

COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/npm
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
    && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx

# Default package index for pip. System-wide, so a user's own pip config wins.
ARG PIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/
RUN printf '[global]\nindex-url = %s\n' "$PIP_INDEX_URL" >/etc/pip.conf

COPY build/install/shell-runner/lib /opt/shell-runner/lib
COPY docker/run-limited.sh /opt/shell-runner/run-limited.sh

# Installs without root land in the home directory, which is mounted from the host's disk.
ENV HOME=/home/agent \
    LANG=C.UTF-8 \
    NPM_CONFIG_PREFIX=/home/agent/.local \
    PIP_BREAK_SYSTEM_PACKAGES=1 \
    PATH=/home/agent/.local/bin:/opt/java/openjdk/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

USER agent
WORKDIR /home/agent
EXPOSE 8900
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s CMD curl -fsS http://127.0.0.1:8900/health || exit 1
CMD ["java", "-Xmx96m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-cp", "/opt/shell-runner/lib/*", "dev.kualu.shellrunner.ShellRunner"]
