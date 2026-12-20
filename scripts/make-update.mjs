// Prepares an update: sets the version and writes manifest.json with the
// SHA-256 of every file the installed app downloads. Then commit and push.
// Usage: node scripts/make-update.mjs <version> ["notes"] [minShellVersion]
//
// The installed app reads https://raw.githubusercontent.com/homeavpros/ava-cinema-remote-programming/main/manifest.json
// and downloads the files listed there (server.js, public/*, package.json).
// Changes to main.js, the installer, Electron or vendor/ need a new installer
// instead: bump minShell to that installer's version.
import { createHash } from "node:crypto";
import { readFileSync, writeFileSync, readdirSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const [version, notes = "", minShell = "2.1.0"] = process.argv.slice(2);
if (!/^\d+\.\d+\.\d+$/.test(version || "")) {
  console.error("Usage: node scripts/make-update.mjs <version> [notes] [minShell]");
  process.exit(1);
}
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

const pkgPath = path.join(root, "package.json");
const pkg = JSON.parse(readFileSync(pkgPath, "utf8"));
pkg.version = version;
writeFileSync(pkgPath, JSON.stringify(pkg, null, 2) + "\n");

const files = ["server.js", "package.json", ...readdirSync(path.join(root, "public")).sort().map((f) => "public/" + f)];
const hashes = {};
for (const f of files) hashes[f] = createHash("sha256").update(readFileSync(path.join(root, f))).digest("hex");
writeFileSync(path.join(root, "manifest.json"), JSON.stringify({ version, minShell, notes, files: hashes }, null, 2) + "\n");
console.log(`manifest.json ready: version ${version}, ${files.length} files`);
