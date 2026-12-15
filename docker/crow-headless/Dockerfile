# Crow headless Android 15 development container (Linux x86_64)
# Build locally (do NOT publish without pinned release artifacts):
#   docker build --platform linux/amd64 -f docker/crow-headless/Dockerfile -t crow-headless .
# A full JDK: App Bundles are signed with jarsigner, which a JRE does not ship.
FROM --platform=linux/amd64 eclipse-temurin:21-jdk-jammy

ENV DEBIAN_FRONTEND=noninteractive \
    CROW_HOME=/opt/crow-home \
    ANDROID_HOME=/opt/crow-home/android-sdk \
    PATH="/usr/local/bin:/opt/crow-home/android-sdk/platform-tools:${PATH}"

RUN apt-get update && apt-get install -y --no-install-recommends \
      ca-certificates \
      curl \
      git \
      openssh-client \
      unzip \
    && rm -rf /var/lib/apt/lists/*

# Install Crow CLI and run headless setup (Android SDK without emulator + pinned R8,
# bundletool 1.18.3, Robolectric Android 15 runtime, and warm scaffold cache).
ARG CROW_INSTALL_URL=https://crow.build/install.sh
RUN curl -fsSL "${CROW_INSTALL_URL}" | sh \
    && crow setup --headless --yes \
    && crow doctor --json

WORKDIR /workspace
CMD ["bash"]
