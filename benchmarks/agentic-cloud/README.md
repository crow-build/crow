# Agentic cloud: Phase 0 harness

Measures Crow's agent loop on small cloud machines ([AGENTIC-CLOUD.md](../../docs/proposal/AGENTIC-CLOUD.md) §7 step 2). Results and verdicts: [docs/benchmarks/AGENTIC-CLOUD.md](../../docs/benchmarks/AGENTIC-CLOUD.md).

One run on one machine (`bench.sh <label> [sustain-seconds]`):

1. installs a pre-release `crow` from the image (`install.sh` from a local archive) and runs `crow setup --headless --yes`;
2. `crow new` with Lens, then a cold, a warm (no change) and an edited `crow build`, then `crow test`;
3. drives a headless session over `crow mcp` the way a coding agent does (`mcp_bench.py`): start, 10 snapshots, 10 presses, 10 presses with a screenshot, 10 screenshots, 3 hot reloads with a screenshot, dark mode, checkpoint and the first press after it, then optionally edit, reload and press in a loop for `sustain-seconds` to expose shared-CPU throttling;
4. `crow keys new` and `crow build --release --minify` with the session still open.

A 300 MiB resident process (`ballast.py`, `AGENT_MIB`) stands in for the coding agent the whole time. `memwatch.py` records each step's peak used memory (`MemTotal - MemAvailable`) and swap; `bench.sh` records each step's wall time and the share of CPU time the hypervisor withheld (steal). Everything goes to `results/<label>.jsonl`.

`agent_run.sh <label> [timeout-seconds]` runs a real coding agent instead: on the fresh machine it installs `crow`, runs `crow setup --headless`, installs OpenCode and runs `crow new`. It then gives OpenCode (`opencode/big-pickle`, free, no credentials; `MODEL` overrides it) one prompt that mentions neither MCP nor the headless device. Afterwards it runs `crow build` and `crow test` itself, and records the agent's event stream and a tarball of the app it left.

## Running it

From the repo root, build a pre-release (any version string works; it only has to match everywhere):

```bash
V=0.1.4-p0
gradle cleanLocalStaging && gradle validateLocalStaging :crow-build:installDist -Pcrow.version=$V
docker run --rm --platform linux/amd64 -e CROW_VERSION=$V -v "$PWD":/repo -w /repo/crow-cli rust:1-alpine \
  sh -c 'apk add -q musl-dev && CARGO_TARGET_DIR=/repo/crow-cli/target-linux cargo build --release'
scripts/package-cli.sh $V linux-x64 crow-cli/target-linux/release/crow crow-build/build/install/crow-daemon/lib /tmp/p0/dist
DIST=/tmp/p0/dist benchmarks/agentic-cloud/prepare.sh $V /tmp/p0/ctx
```

**Fly.io.** Build the image on Fly's remote builder (only the ~85 MB context is uploaded), start machines from it, and start the run over SSH:

```bash
cd /tmp/p0/ctx && printf 'app = "<app>"\n[build]\n  dockerfile = "Dockerfile"\n' > fly.toml
fly deploy --build-only --push --image-label p0 --remote-only
fly machine run registry.fly.io/<app>:p0 --region iad --restart no --vm-cpu-kind performance --vm-cpus 1 --vm-memory 2048
fly ssh console --machine <id> -C "sh -c 'cd /work && nohup /opt/p0/bench.sh perf1x-2g 600 >/work/run.out 2>&1 &'"
fly ssh console --machine <id> -C "cat /work/results/perf1x-2g.jsonl"
# or a real agent: /opt/p0/agent_run.sh perf1x-opencode 2700
```

**Cloudflare Containers.** A container's disk starts from the image every time it wakes, so its image has setup baked in (`--build-arg BAKE_SETUP=1`, about 850 MB compressed). Build that image on Fly's builder too and copy it to Cloudflare's registry from a Fly machine with `crane copy`, using short-lived credentials from `wrangler containers registries credentials registry.cloudflare.com --push` and `fly tokens create deploy --expiry 1h`. Then deploy the Worker in `cf/` (copy `wrangler.template.jsonc` to `wrangler.jsonc`, set the account id, `npx wrangler deploy`, `npx wrangler secret put BENCH_TOKEN`) and drive it over HTTP with the `x-bench-token` header:

```bash
curl -X POST -H "x-bench-token: $T" "$URL/c/main/run?label=cf-1v3g&sustain=600"
curl -H "x-bench-token: $T" "$URL/c/main/results?label=cf-1v3g"
curl -X POST -H "x-bench-token: $T" "$URL/c/cold1/cold?label=cf-cold1"   # a fresh container, cold
```

Delete the Fly app and the Worker when done; both bill only while something runs, but stopped machines and stored images still cost a little.
