# Phase 0 benchmark image (docs/proposal/AGENTIC-CLOUD.md §7 step 2). Linux x86_64 only: Google
# ships aapt2 and adb for Linux on x86_64 alone.
#
# Built from a context that prepare.sh assembles: a pre-release CLI archive (dist/), the matching
# libraries as a file Maven repository (m2/), site/public/install.sh and this directory's scripts.
# BAKE_SETUP=1 runs `crow setup --headless --yes` at build time, for hosts whose disk doesn't
# survive a sleep (Cloudflare Containers); Fly measures setup on the machine instead.
FROM --platform=linux/amd64 eclipse-temurin:21-jdk-jammy

ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update && apt-get install -y --no-install-recommends \
      ca-certificates curl git procps python3 unzip \
    && rm -rf /var/lib/apt/lists/*

COPY dist/ /opt/p0/dist/
COPY m2/ /opt/p0/m2/
COPY install.sh /opt/p0/

ARG CROW_VERSION=0.1.4-p0
ENV CROW_VERSION=${CROW_VERSION} CROW_P0=/opt/p0
ARG BAKE_SETUP=0
RUN if [ "$BAKE_SETUP" = "1" ]; then \
      CROW_RELEASE_BASE_URL=file:///opt/p0/dist CROW_NO_MODIFY_PATH=1 sh /opt/p0/install.sh \
      && /root/.crow/bin/crow setup --headless --yes; \
    fi

# Scripts last, so editing the harness doesn't redo the baked setup above.
COPY agent_run.sh bench.sh cold.sh newproj.sh mcp_bench.py memwatch.py ballast.py server.py /opt/p0/
RUN chmod +x /opt/p0/*.sh

WORKDIR /work
CMD ["sleep", "infinity"]
