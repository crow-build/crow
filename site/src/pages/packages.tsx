import products from "@/generated/packages.json";
import { Rows, Trail, url } from "@/components/catalog";

export function getConfig() {
  return {
    render: "static",
    data: {
      title: "Kotlin libraries and Android tools · Crow packages",
      description:
        "Find a JVM library, Android control, test harness or build tool. See which Crow packages work without the UI framework and check their Gradle setup.",
    },
  } as const;
}
export default function Packages() {
  const groups = [...new Set(products.map((p) => p.category))];
  return (
    <div className="wrap chapter">
      <Trail>Packages</Trail>
      <h1 className="title">
        Packages & tools<span>.</span>
      </h1>
      <p className="lead">
        The JVM libraries work without the Android renderer. Store needs
        Android, and Inject needs the Kotlin compiler plugin. Each package lists
        its direct Crow dependencies.
      </p>
      <div className="jump-links">
        {groups.map((group, i) => (
          <a key={group} href={"#group-" + i}>
            {group} ↓
          </a>
        ))}
        <a href={url("/packages.json")}>JSON ↗</a>
      </div>
      {groups.map((group, i) => (
        <section className="shelf" id={"group-" + i} key={group}>
          <h2 className="section-title">{group}</h2>
          <Rows items={products.filter((p) => p.category === group)} />
        </section>
      ))}
    </div>
  );
}
