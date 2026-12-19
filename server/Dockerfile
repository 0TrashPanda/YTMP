# YTMP server + web app. Build from the repo root:
#   docker build -f server/Dockerfile -t ytmp .

FROM node:24-alpine AS frontend
RUN corepack enable
WORKDIR /src/frontend
COPY frontend/package.json frontend/pnpm-lock.yaml ./
RUN pnpm install --frozen-lockfile
COPY frontend/ ./
RUN pnpm build

FROM eclipse-temurin:21-jdk AS server
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY protocol protocol
COPY core core
COPY cast cast
COPY host host
COPY server server
RUN ./gradlew :server:installDist --no-daemon -q

FROM eclipse-temurin:21-jre
# The release this is (shown on the admin page); empty for a build of your own.
ARG YTMP_VERSION=
ENV YTMP_VERSION=$YTMP_VERSION
WORKDIR /app
COPY --from=server /src/server/build/install/server /app
COPY --from=frontend /src/frontend/build /app/frontend/build
RUN useradd --system ytmp && mkdir -p /var/lib/ytmp && chown ytmp /var/lib/ytmp
USER ytmp
ENV YTMP_CONFIG=/config/ytmp.toml
ENV YTMP_DB_PATH=/var/lib/ytmp/ytmp.db
ENV YTMP_LOG_DIR=/var/lib/ytmp/logs
# Without a limit Java takes a quarter of the memory it sees, in an LXC that can be the whole
# computer's. Out of memory: write down what filled it (once, the file isn't replaced) and stop,
# so Docker starts it again. The same as in deploy/docker-compose.yml.
ENV JAVA_OPTS="-Xmx1g -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/var/lib/ytmp/out-of-memory.hprof"
VOLUME /var/lib/ytmp
EXPOSE 8080
ENTRYPOINT ["/app/bin/server"]
