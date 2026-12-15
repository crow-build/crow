// Phase 0 on Cloudflare Containers: one container per name, reached at /c/<name>/<path>, which the
// container's server.py answers (/run, /cold, /status, /results, /health). A fresh name is a cold
// container started from the image; GET /c/<name>/destroy stops one. Every request needs the
// x-bench-token header (a Worker secret), so nobody else can start runs.
import { Container, getContainer } from "@cloudflare/containers";

interface Env {
  BENCH: DurableObjectNamespace<Bench>;
  BENCH_TOKEN: string;
}

export class Bench extends Container<Env> {
  defaultPort = 8080;
  sleepAfter = "3h";
  entrypoint = ["python3", "/opt/p0/server.py"];
  enableInternet = true;
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (!env.BENCH_TOKEN || request.headers.get("x-bench-token") !== env.BENCH_TOKEN) {
      return new Response("forbidden", { status: 403 });
    }
    const url = new URL(request.url);
    const match = url.pathname.match(/^\/c\/([a-z0-9-]{1,40})(\/.*)$/);
    if (!match) return new Response("not found", { status: 404 });
    const [, name, path] = match;
    const container = getContainer(env.BENCH, name);
    if (path === "/destroy") {
      await container.destroy();
      return new Response("destroyed\n");
    }
    return container.fetch(new Request(new URL(path + url.search, "http://container"), request));
  },
};
