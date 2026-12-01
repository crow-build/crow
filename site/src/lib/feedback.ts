import { feedbackPlugin } from "@fumapress/feedback";
import type { ActionResponse } from "@fumapress/feedback/schema";
import { enforceRateLimit, getWorkerEnv } from "./worker-env";

export const FEEDBACK_REPO_OWNER = "crow-build";
export const FEEDBACK_REPO_NAME = "crow";
export const FEEDBACK_CATEGORY_NAME = "Docs feedback";

export const FEEDBACK_MAX_REQUEST_BYTES = 8 * 1024;
export const FEEDBACK_MAX_MESSAGE_CHARS = 2_000;
export const FEEDBACK_MAX_BLOCK_BODY_CHARS = 1_000;
export const FEEDBACK_MAX_BLOCK_ID_CHARS = 128;
export const FEEDBACK_MAX_PATH_CHARS = 256;

const ALLOWED_EXACT_HOSTS = new Set([
  "crow.build",
  "www.crow.build",
  "localhost",
  "127.0.0.1",
]);

const BLOCK_ID_PATTERN = /^[a-zA-Z0-9_-]+$/;
const CONTROL_CHAR_PATTERN = /[\u0000-\u001F\u007F]/;

function badRequest(message: string): Response {
  return new Response(message, {
    status: 400,
    headers: { "Content-Type": "text/plain; charset=utf-8" },
  });
}

function isAllowedHost(hostname: string): boolean {
  const lower = hostname.toLowerCase();
  return ALLOWED_EXACT_HOSTS.has(lower) || lower.endsWith(".workers.dev");
}

function validateFeedbackUrl(rawUrl: string): {
  pathname: string;
  origin: string;
} {
  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    throw badRequest("Invalid feedback URL.");
  }

  const isLocal =
    parsed.hostname === "localhost" || parsed.hostname === "127.0.0.1";
  const protocolOk =
    parsed.protocol === "https:" || (isLocal && parsed.protocol === "http:");
  if (!protocolOk || !isAllowedHost(parsed.hostname)) {
    throw badRequest("Unsupported feedback URL origin.");
  }

  if (
    !parsed.pathname.startsWith("/") ||
    parsed.pathname.length > FEEDBACK_MAX_PATH_CHARS ||
    CONTROL_CHAR_PATTERN.test(parsed.pathname)
  ) {
    throw badRequest("Invalid feedback page path.");
  }

  return {
    pathname: parsed.pathname,
    origin: parsed.origin,
  };
}

function validateMessage(raw: string): string {
  const trimmed = raw.trim();
  if (trimmed.length === 0) {
    throw badRequest("Feedback message cannot be empty.");
  }
  if (trimmed.length > FEEDBACK_MAX_MESSAGE_CHARS) {
    throw badRequest(
      `Feedback message must be ${FEEDBACK_MAX_MESSAGE_CHARS} characters or fewer.`,
    );
  }
  return trimmed;
}

function validateBlockId(raw: string): string {
  const trimmed = raw.trim();
  if (
    trimmed.length === 0 ||
    trimmed.length > FEEDBACK_MAX_BLOCK_ID_CHARS ||
    !BLOCK_ID_PATTERN.test(trimmed)
  ) {
    throw badRequest("Invalid feedback block identifier.");
  }
  return trimmed;
}

function validateBlockBody(raw: string): string {
  const trimmed = raw.trim();
  if (trimmed.length === 0) {
    throw badRequest("Selected text cannot be empty.");
  }
  if (trimmed.length > FEEDBACK_MAX_BLOCK_BODY_CHARS) {
    throw badRequest(
      `Selected text must be ${FEEDBACK_MAX_BLOCK_BODY_CHARS} characters or fewer.`,
    );
  }
  return trimmed;
}

function quoteMarkdown(text: string): string {
  return text
    .split(/\r?\n/)
    .map((line) => `> ${line}`)
    .join("\n");
}

interface GitHubGraphQLResponse<T> {
  data?: T;
  errors?: Array<{ message?: string }>;
}

interface RepoTarget {
  repositoryId: string;
  categoryId: string;
}

let cachedRepoTarget: RepoTarget | undefined;

async function githubGraphQL<T>(
  token: string,
  query: string,
  variables: Record<string, unknown>,
): Promise<T> {
  const response = await fetch("https://api.github.com/graphql", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github+json",
      "Content-Type": "application/json",
      "User-Agent": "crow-docs-site",
      "X-GitHub-Api-Version": "2022-11-28",
    },
    body: JSON.stringify({ query, variables }),
  });

  if (!response.ok) {
    throw new Error(`GitHub GraphQL HTTP ${response.status}`);
  }

  const json = (await response.json()) as GitHubGraphQLResponse<T>;
  if (json.errors?.length) {
    throw new Error(
      `GitHub GraphQL error: ${json.errors.map((e) => e.message ?? "unknown").join("; ")}`,
    );
  }
  if (!json.data) {
    throw new Error("GitHub GraphQL returned empty data.");
  }
  return json.data;
}

async function resolveRepoTarget(token: string): Promise<RepoTarget> {
  if (cachedRepoTarget) return cachedRepoTarget;

  const data = await githubGraphQL<{
    repository: {
      id: string;
      discussionCategories: {
        nodes: Array<{ id: string; name: string }>;
      };
    } | null;
  }>(
    token,
    `query FeedbackRepo($owner: String!, $name: String!) {
      repository(owner: $owner, name: $name) {
        id
        discussionCategories(first: 25) {
          nodes { id name }
        }
      }
    }`,
    { owner: FEEDBACK_REPO_OWNER, name: FEEDBACK_REPO_NAME },
  );

  if (!data.repository) {
    throw new Error(
      `Repository ${FEEDBACK_REPO_OWNER}/${FEEDBACK_REPO_NAME} not found or inaccessible.`,
    );
  }

  const category = data.repository.discussionCategories.nodes.find(
    (node) => node.name === FEEDBACK_CATEGORY_NAME,
  );
  if (!category) {
    throw new Error(
      `Discussion category "${FEEDBACK_CATEGORY_NAME}" not found in ${FEEDBACK_REPO_OWNER}/${FEEDBACK_REPO_NAME}.`,
    );
  }

  cachedRepoTarget = {
    repositoryId: data.repository.id,
    categoryId: category.id,
  };
  return cachedRepoTarget;
}

async function submitDiscussionFeedback(
  pagePath: string,
  body: string,
  dryRunMeta: Record<string, unknown>,
): Promise<ActionResponse> {
  const env = await getWorkerEnv();
  const token = env.GITHUB_FEEDBACK_TOKEN?.trim();

  if (!token) {
    console.info(
      "[crow:feedback:dry-run]",
      JSON.stringify({
        repository: `${FEEDBACK_REPO_OWNER}/${FEEDBACK_REPO_NAME}`,
        category: FEEDBACK_CATEGORY_NAME,
        pagePath,
        ...dryRunMeta,
      }),
    );
    return {};
  }

  try {
    const { repositoryId, categoryId } = await resolveRepoTarget(token);
    const title = `Feedback for ${pagePath}`;
    const searchQuery = `repo:${FEEDBACK_REPO_OWNER}/${FEEDBACK_REPO_NAME} in:title "${title.replaceAll('"', "")}"`;

    const existing = await githubGraphQL<{
      search: {
        nodes: Array<{
          id?: string;
          title?: string;
          url?: string;
          category?: { id?: string };
        } | null>;
      };
    }>(
      token,
      `query FindFeedbackDiscussion($query: String!) {
        search(type: DISCUSSION, query: $query, first: 10) {
          nodes {
            ... on Discussion {
              id
              title
              url
              category { id }
            }
          }
        }
      }`,
      { query: searchQuery },
    );

    const match = existing.search.nodes.find(
      (node) =>
        node &&
        node.id &&
        node.title === title &&
        node.category?.id === categoryId,
    );

    if (match?.id) {
      const added = await githubGraphQL<{
        addDiscussionComment: { comment: { url: string } };
      }>(
        token,
        `mutation AddFeedbackComment($discussionId: ID!, $body: String!) {
          addDiscussionComment(input: { discussionId: $discussionId, body: $body }) {
            comment { url }
          }
        }`,
        { discussionId: match.id, body },
      );
      return { githubUrl: added.addDiscussionComment.comment.url };
    }

    const created = await githubGraphQL<{
      createDiscussion: { discussion: { url: string } };
    }>(
      token,
      `mutation CreateFeedbackDiscussion($repositoryId: ID!, $categoryId: ID!, $title: String!, $body: String!) {
        createDiscussion(input: {
          repositoryId: $repositoryId,
          categoryId: $categoryId,
          title: $title,
          body: $body
        }) {
          discussion { url }
        }
      }`,
      { repositoryId, categoryId, title, body },
    );
    return { githubUrl: created.createDiscussion.discussion.url };
  } catch (error) {
    console.error("[crow:feedback:error]", error);
    throw new Response("Unable to submit feedback right now.", {
      status: 502,
      headers: { "Content-Type": "text/plain; charset=utf-8" },
    });
  }
}

export const crowFeedbackPlugin = feedbackPlugin({
  async beforeRequest(request) {
    const rateLimited = await enforceRateLimit(
      request,
      "FEEDBACK_RATE_LIMITER",
    );
    if (rateLimited) return rateLimited;

    const declaredLength = Number(request.headers.get("content-length"));
    if (
      Number.isFinite(declaredLength) &&
      declaredLength > FEEDBACK_MAX_REQUEST_BYTES
    ) {
      return new Response("Feedback payload is too large.", {
        status: 413,
        headers: { "Content-Type": "text/plain; charset=utf-8" },
      });
    }

    let rawBytes: ArrayBuffer;
    try {
      rawBytes = await request.clone().arrayBuffer();
    } catch {
      return badRequest("Unable to read feedback body.");
    }

    if (rawBytes.byteLength > FEEDBACK_MAX_REQUEST_BYTES) {
      return new Response("Feedback payload is too large.", {
        status: 413,
        headers: { "Content-Type": "text/plain; charset=utf-8" },
      });
    }

    return undefined;
  },
  async onPageFeedbackAction(feedback) {
    const { pathname } = validateFeedbackUrl(feedback.url);
    const message = validateMessage(feedback.message);
    const body = `[${feedback.opinion}] ${message}\n\n> Submitted from \`${pathname}\`.`;
    return submitDiscussionFeedback(pathname, body, {
      kind: "page",
      opinion: feedback.opinion,
      message,
    });
  },
  async onTextFeedbackAction(feedback) {
    const { origin, pathname } = validateFeedbackUrl(feedback.url);
    const blockId = validateBlockId(feedback.blockId);
    const blockBody = validateBlockBody(feedback.blockBody);
    const message = validateMessage(feedback.message);
    const pageLink = `${origin}${pathname}#${blockId}`;
    const body = `${quoteMarkdown(blockBody)}\n\n${message}\n\n> [Submitted from \`${pathname}\`](${pageLink}).`;
    return submitDiscussionFeedback(pathname, body, {
      kind: "text",
      blockId,
      blockBody,
      message,
    });
  },
});
