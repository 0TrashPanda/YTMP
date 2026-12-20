# What GitHub's ubuntu-22.04 runner has for the AppImage, for bench.py appimage.
FROM ubuntu:22.04
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update && apt-get install -y curl ca-certificates git file build-essential xz-utils zsync squashfs-tools python3 \
    libssl-dev libxdo-dev libayatana-appindicator3-dev \
    libwebkit2gtk-4.1-dev librsvg2-dev patchelf libfuse2 \
    gstreamer1.0-plugins-base gstreamer1.0-plugins-good gstreamer1.0-plugins-bad gstreamer1.0-libav
COPY --from=eclipse-temurin:21-jdk /opt/java/openjdk /opt/java
COPY --from=python:3.13-slim-bullseye /usr/local /opt/python
COPY --from=node:22-bullseye-slim /usr/local /opt/node
RUN curl -fsSL https://sh.rustup.rs | sh -s -- -y --profile minimal
ENV JAVA_HOME=/opt/java PATH=/root/.cargo/bin:/opt/java/bin:/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
RUN npm install -g pnpm@10.24.0
WORKDIR /src
