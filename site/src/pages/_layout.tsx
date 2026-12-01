import type { ReactNode } from "react";
import { HomeLayout } from "fumadocs-ui/layouts/home";
import { getPressContext, type WakuRouteProps } from "fumapress";
import type { app } from "../../press.config";

export default async function Layout({
  lang,
  children,
}: WakuRouteProps<typeof app> & { children: ReactNode }) {
  const layoutProps = await getPressContext<typeof app>().getLayoutProps({ lang });
  const { nav, links, githubUrl, i18n, themeSwitch, searchToggle } = layoutProps;

  return (
    <HomeLayout
      nav={{
        ...nav,
        transparentMode: "top",
      }}
      links={links}
      githubUrl={githubUrl}
      i18n={i18n}
      themeSwitch={themeSwitch}
      searchToggle={searchToggle}
    >
      {children}
    </HomeLayout>
  );
}
