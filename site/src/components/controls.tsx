"use client";

import { useEffect, useRef, useState } from "react";
import { useSearchContext } from "fumadocs-ui/contexts/search";
import { useTheme } from "next-themes";

export function Controls() {
  const { setOpenSearch } = useSearchContext();
  const { resolvedTheme, setTheme } = useTheme();
  return (
    <>
      <button
        type="button"
        className="finder"
        onClick={() => setOpenSearch(true)}
        aria-label="Search documentation"
      >
        <svg width="18" height="18" viewBox="0 0 20 20">
          <circle cx="8" cy="8" r="6" />
          <path d="m12.5 12.5 5 5" />
        </svg>
        <span>Search docs</span>
        <kbd>⌘ K</kbd>
      </button>
      <button
        type="button"
        className="mode"
        aria-label="Switch color theme"
        onClick={() => setTheme(resolvedTheme === "dark" ? "light" : "dark")}
      >
        <svg width="21" height="21" viewBox="0 0 24 24">
          <g className="day">
            <circle cx="12" cy="12" r="4.5" />
            <path d="M12 1v3m0 16v3M1 12h3m16 0h3M4 4l2 2m12 12 2 2M4 20l2-2M18 6l2-2" />
          </g>
          <path
            className="night"
            d="M21 14A9.3 9.3 0 0 1 10 3a9.3 9.3 0 1 0 11 11Z"
          />
        </svg>
      </button>
    </>
  );
}

export function Copy({
  text,
  label = "Copy code",
}: {
  text: string;
  label?: string;
}) {
  const [status, setStatus] = useState("");
  async function copy() {
    try {
      await navigator.clipboard.writeText(text);
      setStatus("Copied");
    } catch {
      setStatus("Select code to copy");
    }
    setTimeout(() => setStatus(""), 2400);
  }
  return (
    <button className="copy" type="button" aria-label={label} onClick={copy}>
      <span role="status">{status}</span>
      <CopyIcon copied={status === "Copied"} />
    </button>
  );
}

function CopyIcon({ copied }: { copied: boolean }) {
  return (
    <svg aria-hidden="true" viewBox="0 0 20 20" width="18" height="18">
      {copied ? (
        <path d="m3 10 5 5 9-10" />
      ) : (
        <>
          <rect x="7" y="7" width="10" height="11" rx="1.5" />
          <path d="M4 13H3a1 1 0 0 1-1-1V3a1 1 0 0 1 1-1h9a1 1 0 0 1 1 1v1" />
        </>
      )}
    </svg>
  );
}

export function AgentPrompt({ install }: { install: string }) {
  const fallback = useRef<HTMLDialogElement>(null);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const [copied, setCopied] = useState(false);
  useEffect(() => () => clearTimeout(timer.current), []);

  const prompt = `Set up Crow for native Android development in Kotlin and get a working app running in this workspace.

1. Read the project instructions and check for an existing Crow app (crow.jsonc). Preserve my files and any pinned versions. Follow https://crow.build/docs/start/installation.md and https://crow.build/docs/tools/ai-agents.md.
2. Check the OS and installed tools. If the Crow CLI is missing on macOS or Linux, use the official installer below. Make sure crow is on PATH.

${install}

3. Run crow doctor. If the JDK or Android SDK tools are missing, run crow setup, then rerun crow doctor to verify the environment.
4. Use the existing Crow app if present. Otherwise run crow new notes in a location where the notes folder does not exist, then cd notes. Read the project's bundled Crow skills.
5. Run crow test and crow build. If an Android emulator is available, use crow dev and verify the first screen. Otherwise tell me how to launch it when I connect a device.

Summarize what you installed, the project path, which checks passed, any blockers and where I can edit the first screen.`;

  async function copyPrompt() {
    clearTimeout(timer.current);
    try {
      await navigator.clipboard.writeText(prompt);
      setCopied(true);
      timer.current = setTimeout(() => setCopied(false), 2400);
    } catch {
      setCopied(false);
      fallback.current?.showModal();
      fallback.current?.querySelector("textarea")?.select();
    }
  }

  return (
    <>
      <button
        type="button"
        className="secondary agent-copy"
        aria-label="Copy for agents"
        title="Copy a Crow setup prompt for your coding agent"
        onClick={copyPrompt}
      >
        <span role="status">{copied ? "Copied!" : "Copy for agents"}</span>
        <CopyIcon copied={copied} />
      </button>
      <dialog
        ref={fallback}
        className="agent-prompt"
        aria-labelledby="agent-prompt-title"
      >
        <h3 id="agent-prompt-title">Crow setup prompt</h3>
        <div>Copy this text and paste it into your coding agent.</div>
        <textarea
          readOnly
          aria-label="Setup instructions"
          value={prompt}
          onFocus={(event) => event.currentTarget.select()}
        />
        <form method="dialog">
          <button className="secondary" type="submit">
            Close
          </button>
        </form>
      </dialog>
    </>
  );
}
