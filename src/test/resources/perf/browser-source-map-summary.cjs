const assert = require("node:assert/strict");
const { existsSync, readFileSync, readdirSync, writeFileSync } = require("node:fs");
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

const chunksDir = path.join(staticDir, "chunks");
const maps = new Map();
const lookup = { jsMissing: 0, referenceMissing: 0, referenceRejected: 0, mapMissing: 0 };
function loadMap(chunk) {
  const compiled = path.join(chunksDir, chunk);
  if (!existsSync(compiled)) {
    lookup.jsMissing++;
    return null;
  }
  const bundle = readFileSync(compiled, "utf8");
  const reference = /(?:^|\n)\/\/[#@]\s*sourceMappingURL=([^\s]+)\s*$/.exec(bundle)?.[1];
  if (!reference) {
    lookup.referenceMissing++;
    return null;
  }
  const file = /^(?:\.\/|\/_next\/static\/chunks\/)?([A-Za-z0-9._-]+\.map)$/.exec(reference)?.[1];
  if (!file) {
    lookup.referenceRejected++;
    return null;
  }
  const map = path.join(chunksDir, file);
  if (!existsSync(map)) {
    lookup.mapMissing++;
    return null;
  }
  return new SourceMap(JSON.parse(readFileSync(map, "utf8")));
}
function originalFrame(frame) {
  const chunk = /^\/_next\/static\/chunks\/([A-Za-z0-9._-]+\.js)$/.exec(frame.script)?.[1];
  if (!chunk || !Number.isInteger(frame.line) || !Number.isInteger(frame.column)) return null;

  if (!maps.has(chunk)) maps.set(chunk, loadMap(chunk));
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
  visibleMs: row.visibleMs, domMs: row.domMs,
  longTaskMs: row.longTaskMs, mapsRead: [...maps.values()].filter(Boolean).length,
  emittedMaps: readdirSync(chunksDir).filter(name => name.endsWith(".map")).length,
  lookup, mappedFrames: mapped.length, topSelf, topStacks,
}, null, 2) + "\n");
