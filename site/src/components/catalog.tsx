import type { ReactNode } from "react";
import { getPressContext } from "fumapress";
import type { app } from "../../press.config";
import products from "@/generated/packages.json";
import { highlightKotlinHtml } from "./home/highlight";
import { Copy } from "./controls";

export const url = (path: string) =>
  getPressContext<typeof app>().withBase(path);
export type Product = (typeof products)[number];
export function Trail({
  children,
  nested = false,
}: {
  children: ReactNode;
  nested?: boolean;
}) {
  return (
    <nav className="trail" aria-label="Breadcrumb">
      <a href={url("/")}>Crow</a> /{" "}
      {nested && (
        <>
          <a href={url("/packages")}>Packages</a> /{" "}
        </>
      )}
      {children}
    </nav>
  );
}
export function Rows({ items }: { items: Product[] }) {
  return items.map((p) => (
    <a className="package-link" href={url("/" + p.slug)} key={p.slug}>
      <b>{p.name}</b>
      <span>{p.title}</span>
      <small>{p.version ? p.adoption : "Source checkout"}</small>
      <em>↗</em>
    </a>
  ));
}

export async function Code({
  label,
  code,
  full = code,
}: {
  label: string;
  code: string;
  full?: string;
}) {
  const highlighted =
    label !== "Shell" ? await highlightKotlinHtml(code) : null;
  return (
    <div className="codebox">
      <div>
        {label}
        {code !== full ? " · Copy includes imports and setup" : ""}
        <Copy text={full} label={"Copy " + label} />
      </div>
      {highlighted ? (
        <div
          className="crow-code-panel"
          dangerouslySetInnerHTML={{ __html: highlighted }}
        />
      ) : (
        <pre>
          <code>{code}</code>
        </pre>
      )}
    </div>
  );
}
