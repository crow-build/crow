export interface RateLimitBinding {
  limit(options: { key: string }): Promise<{ success: boolean }>;
}

export interface CrowWorkerEnv {
  OPENROUTER_API_KEY?: string;
  GITHUB_FEEDBACK_TOKEN?: string;
  AI_RATE_LIMITER?: RateLimitBinding;
  FEEDBACK_RATE_LIMITER?: RateLimitBinding;
}

const DO_NOT_BUNDLE = "";

/**
 * Reads runtime secrets and bindings from Cloudflare Workers (`cloudflare:workers`)
 * when running in workerd/Wrangler, falling back to `process.env` in Node dev.
 */
export async function getWorkerEnv(): Promise<CrowWorkerEnv> {
  try {
    const mod = (await import(
      /* @vite-ignore */ `${DO_NOT_BUNDLE}cloudflare:workers`
    )) as { env?: CrowWorkerEnv };
    if (mod.env) {
      return mod.env;
    }
  } catch {
    // Running outside Cloudflare Workers (e.g. local `fumapress dev` on Node).
  }

  const procEnv =
    typeof process !== "undefined" && process.env ? process.env : undefined;
  return {
    OPENROUTER_API_KEY: procEnv?.OPENROUTER_API_KEY,
    GITHUB_FEEDBACK_TOKEN: procEnv?.GITHUB_FEEDBACK_TOKEN,
  };
}

/**
 * Extracts the client IP for per-IP rate limiting.
 * Prefers Cloudflare's authoritative `cf-connecting-ip` header.
 */
export function getClientIp(request: Request): string {
  const cfIp = request.headers.get("cf-connecting-ip")?.trim();
  if (cfIp) return cfIp;

  const forwarded = request.headers.get("x-forwarded-for");
  if (forwarded) {
    const first = forwarded.split(",")[0]?.trim();
    if (first) return first;
  }

  return "local";
}

/**
 * Enforces a Cloudflare Workers Rate Limiting binding per client IP.
 * Returns a 429 Response when the limit is exceeded, or undefined when allowed.
 */
export async function enforceRateLimit(
  request: Request,
  bindingName: "AI_RATE_LIMITER" | "FEEDBACK_RATE_LIMITER",
): Promise<Response | undefined> {
  const env = await getWorkerEnv();
  const binding = env[bindingName];
  if (!binding || typeof binding.limit !== "function") {
    return undefined;
  }

  const { success } = await binding.limit({ key: getClientIp(request) });
  if (!success) {
    return new Response("Too many requests. Please try again in a minute.", {
      status: 429,
      headers: {
        "Content-Type": "text/plain; charset=utf-8",
        "Retry-After": "60",
      },
    });
  }

  return undefined;
}
