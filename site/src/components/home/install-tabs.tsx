"use client";

import { useState } from "react";
import { Check, Copy } from "lucide-react";
import buildInfo from "@/generated/build-info.json";
import { RC_REPOSITORY, installCommandFor } from "@/lib/install-command.mjs";

// The release this site documents: rc.crow.build's rc, otherwise the stable version.
const isRc = buildInfo.channel === "rc" && /-rc\.\d+$/.test(buildInfo.version);
const gradleVersion = isRc ? buildInfo.version : buildInfo.baseVersion;

const INSTALL_OPTIONS = [
  {
    id: "cli",
    label: "CLI",
    note: "macOS, Linux",
    // rc.crow.build installs its release candidate; see src/lib/install-command.mjs.
    command: installCommandFor(buildInfo),
  },
  {
    id: "gradle",
    label: "Gradle",
    note: "build.gradle.kts",
    command:
      (isRc ? `// settings.gradle.kts: add maven("${RC_REPOSITORY}") to both repositories blocks\n` : "") +
      `plugins { id("build.crow.app") version "${gradleVersion}" }\ndependencies { implementation(platform("build.crow:crow-bom:${gradleVersion}")) }`,
  },
] as const;

type InstallId = (typeof INSTALL_OPTIONS)[number]["id"];

export function InstallTabs({ compact = false }: { compact?: boolean }) {
  const [activeId, setActiveId] = useState<InstallId>("cli");
  const [copiedId, setCopiedId] = useState<InstallId | null>(null);

  const active =
    INSTALL_OPTIONS.find((item) => item.id === activeId) ?? INSTALL_OPTIONS[0];

  async function handleCopy() {
    try {
      await navigator.clipboard.writeText(active.command);
      setCopiedId(active.id);
      window.setTimeout(() => {
        setCopiedId((current) => (current === active.id ? null : current));
      }, 1800);
    } catch {
      setCopiedId(null);
    }
  }

  return (
    <div
      className={`w-full overflow-hidden rounded-lg border border-fd-border bg-fd-card ${
        compact ? "max-w-xl" : "max-w-2xl"
      }`}
    >
      <div className="flex items-center justify-between border-b border-fd-border px-3 py-2">
        <div
          role="tablist"
          aria-label="Install method"
          className="inline-flex items-center gap-1"
        >
          {INSTALL_OPTIONS.map((option) => {
            const isSelected = option.id === active.id;
            return (
              <button
                key={option.id}
                type="button"
                role="tab"
                aria-selected={isSelected}
                onClick={() => setActiveId(option.id)}
                className={`rounded-md px-2.5 py-1 text-xs font-medium transition-colors ${
                  isSelected
                    ? "bg-fd-primary text-fd-primary-foreground"
                    : "text-fd-muted-foreground hover:bg-fd-accent hover:text-fd-foreground"
                }`}
              >
                {option.label}
              </button>
            );
          })}
        </div>
        <span className="font-mono text-xs text-fd-muted-foreground">
          {active.note}
        </span>
      </div>

      <div className="flex items-center justify-between gap-3 px-4 py-3.5">
        <pre className="min-w-0 flex-1 overflow-x-auto font-mono text-[11.5px] leading-relaxed text-fd-foreground sm:text-[13px]">
          <code>{active.command}</code>
        </pre>
        <button
          type="button"
          onClick={handleCopy}
          aria-label={
            copiedId === active.id ? "Copied install command" : "Copy install command"
          }
          title={copiedId === active.id ? "Copied" : "Copy"}
          className="crow-btn-icon size-8 shrink-0 border border-[var(--crow-border-ui)] bg-fd-background text-fd-foreground hover:bg-fd-accent"
        >
          {copiedId === active.id ? (
            <Check className="size-3.5 text-[var(--crow-accent-text)]" />
          ) : (
            <Copy className="size-3.5" />
          )}
        </button>
      </div>
    </div>
  );
}
