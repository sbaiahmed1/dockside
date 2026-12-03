// Fetches gitleaks' default rules for a release and writes them as JSON for the plugin:
//   cd plugin/scripts/gitleaks && npm install && npm run update -- v8.30.1
// The plugin runs the rules itself (release/GitleaksRules.kt); gitleaks the program is not needed.
import { parse } from "smol-toml";
import { writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const tag = process.argv[2];
if (!/^v\d+\.\d+\.\d+$/.test(tag ?? "")) {
  console.error("Give the gitleaks release to use, e.g. npm run update -- v8.30.1");
  process.exit(2);
}
const base = `https://raw.githubusercontent.com/gitleaks/gitleaks/${tag}`;
async function text(path) {
  const response = await fetch(`${base}/${path}`);
  if (!response.ok) throw new Error(`${path}: ${response.status}`);
  return response.text();
}

const config = parse(await text("config/gitleaks.toml"));
const license = await text("LICENSE");

const list = (v) => (Array.isArray(v) ? v.map(String) : []);
function allowlist(a) {
  return {
    ...(a.condition ? { condition: String(a.condition) } : {}),
    ...(a.regexTarget ? { regexTarget: String(a.regexTarget) } : {}),
    regexes: list(a.regexes),
    stopwords: list(a.stopwords),
    paths: list(a.paths),
  };
}

const rules = config.rules.map((r) => ({
  id: r.id,
  description: r.description ?? "",
  ...(r.regex ? { regex: r.regex } : {}),
  ...(r.path ? { path: r.path } : {}),
  ...(r.secretGroup ? { secretGroup: r.secretGroup } : {}),
  ...(r.entropy ? { entropy: r.entropy } : {}),
  keywords: list(r.keywords).map((k) => k.toLowerCase()),
  allowlists: [...(r.allowlists ?? []), ...(r.allowlist ? [r.allowlist] : [])].map(allowlist),
}));

const out = {
  source: "gitleaks",
  version: tag,
  url: `https://github.com/gitleaks/gitleaks/blob/${tag}/config/gitleaks.toml`,
  allowlist: { regexes: list(config.allowlist?.regexes), stopwords: list(config.allowlist?.stopwords) },
  rules,
};

const resources = fileURLToPath(new URL("../../src/main/resources/security/", import.meta.url));
// One rule per line: readable diffs when the rules are updated.
writeFileSync(`${resources}gitleaks-rules.json`,
  JSON.stringify({ ...out, rules: [] }, null, 1).replace(/"rules": \[\]/, `"rules": [\n${rules.map((r) => "  " + JSON.stringify(r)).join(",\n")}\n ]`) + "\n");
writeFileSync(`${resources}gitleaks-LICENSE.txt`, license);
console.log(`gitleaks ${tag}: ${rules.length} rules written.`);
