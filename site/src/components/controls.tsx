"use client";

import { useState } from "react";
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
      <svg viewBox="0 0 20 20" width="18" height="18">
        {status === "Copied" ? (
          <path d="m3 10 5 5 9-10" />
        ) : (
          <>
            <rect x="7" y="7" width="10" height="11" rx="1.5" />
            <path d="M4 13H3a1 1 0 0 1-1-1V3a1 1 0 0 1 1-1h9a1 1 0 0 1 1 1v1" />
          </>
        )}
      </svg>
    </button>
  );
}
