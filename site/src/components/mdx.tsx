import defaultMdxComponents from "fumadocs-ui/mdx";
import { Tab, Tabs } from "fumadocs-ui/components/tabs";
import { Step, Steps } from "fumadocs-ui/components/steps";
import { File, Files, Folder } from "fumadocs-ui/components/files";
import { Callout } from "fumadocs-ui/components/callout";
import { Card, Cards } from "fumadocs-ui/components/card";
import type { ComponentProps } from "react";
import type { MDXComponents } from "mdx/types";

const DocsLink = defaultMdxComponents.a;

/**
 * Whether an internal link points at a file or a section that isn't part of the docs app:
 * `llms.txt`, a page's `.md`, `rss.xml`, `install.sh`, the Dokka API reference under `/api`.
 */
export function isFileLink(href: string | undefined): boolean {
  if (!href?.startsWith("/") || href.startsWith("//")) return false;
  const path = href.split(/[?#]/, 1)[0];
  return (
    (/^\/[a-z0-9-]+$/.test(path) && !["/docs", "/changelog"].includes(path)) ||
    /\.[a-z0-9]+$/i.test(path) ||
    path === "/api" ||
    path.startsWith("/api/")
  );
}

/**
 * Links to files load as normal documents. The docs app's client-side navigation can only render
 * docs pages, so following such a link in-app showed the 404 page, and after a reload the browser's
 * Back button kept the file on screen under the previous URL.
 */
function Anchor(props: ComponentProps<"a">) {
  return isFileLink(props.href) ? <a {...props} /> : <DocsLink {...props} />;
}

export default {
  ...defaultMdxComponents,
  a: Anchor,
  Tabs,
  Tab,
  Steps,
  Step,
  Files,
  Folder,
  File,
  Callout,
  Cards,
  Card,
} satisfies MDXComponents;
