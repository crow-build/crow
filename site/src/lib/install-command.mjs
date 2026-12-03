/**
 * The `crow` install command each site shows. The docs are written with the stable command;
 * rc.crow.build documents a release candidate, so its pages and landing show the command that
 * installs that rc instead (install.sh installs the newest stable release unless CROW_VERSION
 * names another). preview.crow.build documents `main`, which no installer builds, so it keeps
 * the stable command.
 */

export const STABLE_INSTALL_COMMAND = "curl -fsSL https://crow.build/install.sh | sh";

/** Where release candidates publish their libraries (stable releases go to Maven Central). */
export const RC_REPOSITORY = "https://maven.crow.build";

/**
 * @param {{ channel: string, version: string }} info the stamp from scripts/prepare.mjs
 * @returns {string}
 */
export function installCommandFor(info) {
  // An rc deploy always carries its version; a manual rc.crow.build build without one falls back.
  if (info.channel === "rc" && /-rc\.\d+$/.test(info.version)) {
    return `curl -fsSL https://rc.crow.build/install.sh | CROW_VERSION=${info.version} sh`;
  }
  return STABLE_INSTALL_COMMAND;
}
