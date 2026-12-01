import { aiPlugin } from "@fumapress/ai";
import {
  createOpenRouter,
  type LanguageModelV4,
} from "@openrouter/ai-sdk-provider";
import {
  createUIMessageStream,
  createUIMessageStreamResponse,
} from "ai";
import { enforceRateLimit, getWorkerEnv } from "./worker-env";

/**
 * OpenRouter model ID for Ask AI. Change this single constant to switch models.
 * `google/gemini-2.5-flash-lite` supports tool calling and is fast and low-cost.
 */
export const OPENROUTER_MODEL_ID = "google/gemini-2.5-flash-lite";

export const AI_MAX_REQUEST_BYTES = 16 * 1024;
export const AI_MAX_MESSAGES = 12;
export const AI_MAX_MESSAGE_CHARS = 2_000;
export const AI_MAX_TOTAL_CHARS = 8_000;
export const AI_MAX_OUTPUT_TOKENS = 1_024;

export const AI_NOT_CONFIGURED_MESSAGE =
  "AI chat isn't configured on this deployment. Ask AI requires an OpenRouter API key configured as the Worker secret OPENROUTER_API_KEY.";

export const AI_SYSTEM_PROMPT = [
  "You are the documentation assistant for Crow, an Android-native, K2-compiled Kotlin UI framework.",
  "Answer questions ONLY from Crow's documentation retrieved with the `search` tool.",
  "Search with 1-3 short keywords (an API name like `@Once`, `LazyColumn`, `signal`), never a full sentence; the index matches keywords. If a search returns nothing, try other keywords or a single word before giving up.",
  'A user message may begin with [Client Context] naming the page they are reading. For questions about "this page", search its title.',
  "Cite the Crow docs pages you used as markdown links using their `url` field.",
  "If a request is unrelated to Crow or is not answered by the Crow documentation returned by `search`, politely decline and say you can only answer questions about Crow from its docs. Never invent APIs or answer off-topic prompts.",
  "Keep answers concise and direct.",
].join("\n");

function plainError(message: string, status: number): Response {
  return new Response(message, {
    status,
    headers: { "Content-Type": "text/plain; charset=utf-8" },
  });
}

function notConfiguredStreamResponse(): Response {
  const textId = "ai-not-configured";
  const stream = createUIMessageStream({
    execute({ writer }) {
      writer.write({ type: "text-start", id: textId });
      writer.write({
        type: "text-delta",
        id: textId,
        delta: AI_NOT_CONFIGURED_MESSAGE,
      });
      writer.write({ type: "text-end", id: textId });
    },
  });
  return createUIMessageStreamResponse({ stream });
}

function extractMessageTextLength(message: unknown): number {
  if (!message || typeof message !== "object") return 0;
  const record = message as { content?: unknown; parts?: unknown };
  let total = 0;

  if (typeof record.content === "string") {
    total += record.content.length;
  }

  if (Array.isArray(record.parts)) {
    for (const part of record.parts) {
      if (
        part &&
        typeof part === "object" &&
        (part as { type?: unknown }).type === "text" &&
        typeof (part as { text?: unknown }).text === "string"
      ) {
        total += (part as { text: string }).text.length;
      }
    }
  }

  return total;
}

async function resolveOpenRouterModel(): Promise<LanguageModelV4> {
  const env = await getWorkerEnv();
  const apiKey = env.OPENROUTER_API_KEY?.trim();
  if (!apiKey) {
    throw new Error(AI_NOT_CONFIGURED_MESSAGE);
  }

  const openrouter = createOpenRouter({
    apiKey,
    headers: {
      "HTTP-Referer": "https://crow.build",
      "X-Title": "Crow Docs",
    },
  });

  return openrouter.chat(OPENROUTER_MODEL_ID);
}

/**
 * Request-time OpenRouter model proxy that reads `OPENROUTER_API_KEY` from
 * Cloudflare Worker `env` on each call and caps `maxOutputTokens`.
 */
const openRouterModel: LanguageModelV4 = {
  specificationVersion: "v4",
  provider: "openrouter",
  modelId: OPENROUTER_MODEL_ID,
  supportedUrls: {},
  async doGenerate(options) {
    const model = await resolveOpenRouterModel();
    return model.doGenerate({
      ...options,
      maxOutputTokens: Math.min(
        options.maxOutputTokens ?? AI_MAX_OUTPUT_TOKENS,
        AI_MAX_OUTPUT_TOKENS,
      ),
    });
  },
  async doStream(options) {
    const model = await resolveOpenRouterModel();
    return model.doStream({
      ...options,
      maxOutputTokens: Math.min(
        options.maxOutputTokens ?? AI_MAX_OUTPUT_TOKENS,
        AI_MAX_OUTPUT_TOKENS,
      ),
    });
  },
};

export const crowAiPlugin = aiPlugin({
  model: openRouterModel,
  systemPrompt: AI_SYSTEM_PROMPT,
  async beforeRequest(request) {
    const rateLimited = await enforceRateLimit(request, "AI_RATE_LIMITER");
    if (rateLimited) return rateLimited;

    const declaredLength = Number(request.headers.get("content-length"));
    if (Number.isFinite(declaredLength) && declaredLength > AI_MAX_REQUEST_BYTES) {
      return plainError("Request payload is too large.", 413);
    }

    let rawBytes: ArrayBuffer;
    try {
      rawBytes = await request.clone().arrayBuffer();
    } catch {
      return plainError("Unable to read request body.", 400);
    }

    if (rawBytes.byteLength > AI_MAX_REQUEST_BYTES) {
      return plainError("Request payload is too large.", 413);
    }

    let payload: unknown;
    try {
      payload = JSON.parse(new TextDecoder().decode(rawBytes));
    } catch {
      return plainError("Request body must be valid JSON.", 400);
    }

    if (
      !payload ||
      typeof payload !== "object" ||
      !Array.isArray((payload as { messages?: unknown }).messages)
    ) {
      return plainError("Request must include a messages array.", 400);
    }

    const messages = (payload as { messages: unknown[] }).messages;
    if (messages.length === 0 || messages.length > AI_MAX_MESSAGES) {
      return plainError(
        `Conversation must contain between 1 and ${AI_MAX_MESSAGES} messages.`,
        400,
      );
    }

    let totalChars = 0;
    for (const message of messages) {
      const len = extractMessageTextLength(message);
      if (len > AI_MAX_MESSAGE_CHARS) {
        return plainError(
          `Each message must be ${AI_MAX_MESSAGE_CHARS} characters or fewer.`,
          400,
        );
      }
      totalChars += len;
    }

    if (totalChars > AI_MAX_TOTAL_CHARS) {
      return plainError(
        `Total message length must be ${AI_MAX_TOTAL_CHARS} characters or fewer.`,
        400,
      );
    }

    const env = await getWorkerEnv();
    if (!env.OPENROUTER_API_KEY?.trim()) {
      return notConfiguredStreamResponse();
    }

    return undefined;
  },
});
