const assert = require("node:assert/strict");
const { existsSync, readFileSync, writeFileSync } = require("node:fs");
const { SourceMap } = require("node:module");
const path = require("node:path");

const [profileFile, staticDir, output, beSha, feSha] = process.argv.slice(2);
const profile = JSON.parse(readFileSync(profileFile, "utf8"));
assert.equal(profile.beSha, beSha);
assert.equal(profile.feSha, feSha);
assert.equal(profile.device, "Pixel 7");
assert.equal(profile.failures.length, 0);
const rows = profile.results.filter(row => row.firstPropertyProfile?.samples > 0);
assert.equal(rows.length, 1);
const [row] = rows;
assert.equal(row.tenant.toLowerCase(), "mid");
assert.equal(row.route, "properties");
assert.equal(row.firstPropertyProfile.sameClock, true);

const maps = new Map();
function originalFrame(frame) {
  const chunk = /^\/_next\/static\/chunks\/([A-Za-z0-9._-]+\.js)$/.exec(frame.script)?.[1];
  if (!chunk || !Number.isInteger(frame.line) || !Number.isInteger(frame.column)) return null;

  if (!maps.has(chunk)) {
    const file = path.join(staticDir, "chunks", chunk + ".map");
    maps.set(chunk, existsSync(file) ? new SourceMap(JSON.parse(readFileSync(file, "utf8"))) : null);
  }
  const entry = maps.get(chunk)?.findEntry(frame.line, frame.column);
  const source = entry?.originalSource?.replaceAll("\\", "/");
  const file = /(?:^|\/)(?<file>(?:(?:src|app|node_modules)\/)+(?:[@A-Za-z0-9_$.[\]()+-]+\/)*[@A-Za-z0-9_$.[\]()+-]+\.(?:[cm]?[jt]sx?|css))$/
    .exec(source ?? "")?.groups.file;
  if (!file || file.split("/").some(part => part === ".." || part === ".")) return null;
  const name = /^[A-Za-z_$][\w$]{0,95}$/.test(entry.name ?? "") ? entry.name : null;
  return { file, line: entry.originalLine + 1, name };
}

const cpu = row.firstPropertyProfile;
const topSelf = cpu.topSelf.map(frame => ({ original: originalFrame(frame), ms: frame.ms }));
const topStacks = cpu.topStacks.map(stack => ({ original: stack.callers.map(originalFrame), ms: stack.ms }));
const mapped = [...topSelf.map(frame => frame.original), ...topStacks.flatMap(stack => stack.original)].filter(Boolean);
writeFileSync(output, JSON.stringify({
  beSha, feSha, device: profile.device, tenant: row.tenant, route: row.route,
  samples: cpu.samples, samplingMs: cpu.samplingMs, countersMs: cpu.countersMs,
  visibleMs: row.visibleMs, domAfterApiMs: row.domAfterApiMs,
  longTaskMs: row.longTaskMs, mapsRead: [...maps.values()].filter(Boolean).length,
  mappedFrames: mapped.length, topSelf, topStacks,
}, null, 2) + "\n");
