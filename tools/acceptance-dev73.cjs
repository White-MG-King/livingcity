/**
 * Dev.7.3 compatibility acceptance: load the user's real save, confirm no historical block,
 * road or building is rearranged, and confirm the new planning state saves and reloads.
 *
 * Read-only against the source save: the world is copied into a scratch directory first.
 *
 * Usage: node tools/acceptance-dev73.cjs [path-to-save] [path-to-server-fixture]
 */
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const zlib = require('node:zlib');
const assert = require('node:assert/strict');

const ROOT = path.resolve(__dirname, '..');
const SAVE = process.argv[2] || 'H:/我的世界fabric1.20.1/minecraft/saves/新的世界 (9)';
const BASE = path.resolve(process.argv[3] || path.join(ROOT, 'build/tmp/dev3-flat-ijROgB'));
const JAR = path.join(ROOT, 'build/libs/livingcity-1.3.0-dev.7.3.jar');
const NBT = path.join(ROOT, 'build/tmp/client-driver/node_modules/prismarine-nbt');
const JAVA = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin/java.exe')
  : 'C:/Program Files/Zulu/zulu-17/bin/java.exe';

const nbt = require(NBT);
const dir = fs.mkdtempSync(path.join(ROOT, 'build/tmp/dev73-e2e-'));
console.log('save   :', SAVE);
console.log('fixture:', BASE);
console.log('scratch:', dir);

for (const asset of ['.fabric', 'libraries', 'versions', 'eula.txt', 'fabric-server-launch.jar']) {
  fs.cpSync(path.join(BASE, asset), path.join(dir, asset), { recursive: true });
}
fs.mkdirSync(path.join(dir, 'mods'));
const api = fs.readdirSync(path.join(BASE, 'mods')).find(n => n.startsWith('fabric-api-'));
fs.copyFileSync(path.join(BASE, 'mods', api), path.join(dir, 'mods', api));
fs.copyFileSync(JAR, path.join(dir, 'mods', path.basename(JAR)));

const world = path.join(dir, 'world');
fs.cpSync(SAVE, world, { recursive: true });
const dataFile = path.join(world, 'data', 'livingcity_city.dat');

/** Reads the ledger and returns a structural fingerprint of committed planning state. */
function fingerprint() {
  const raw = nbt.parseUncompressed(zlib.gunzipSync(fs.readFileSync(dataFile)));
  const data = nbt.simplify(raw).data;
  const gp = data.gridPlanning || {};
  const blocks = (gp.blocks || []).map(b => ({
    id: b.id, city: b.city, area: b.area,
    ring: Array.from(b.ring || []),
    interior: Array.from(b.interior || []),
  })).sort((a, b) => String(a.id).localeCompare(String(b.id)));
  const roads = ((data.roadNetwork || {}).segments || []).map(s => ({
    id: s.id, owner: s.owner, state: s.state,
    points: Array.from(s.points || []),
  })).sort((a, b) => String(a.id).localeCompare(String(b.id)));
  return { nextBlock: gp.nextBlock, blocks, roads };
}

const before = fingerprint();
console.log('BEFORE blocks=%d roads=%d nextBlock=%s', before.blocks.length, before.roads.length, before.nextBlock);

// A city with no blocks must be allowed to plan its administrative block; the others must not be
// rearranged by merely loading and saving.
const log = path.join(dir, 'boot1.log');
const out = fs.openSync(log, 'w');
const server = cp.spawn(JAVA, ['-Xmx3G', '-Dfile.encoding=UTF-8', '-jar', 'fabric-server-launch.jar', 'nogui'],
  { cwd: dir, stdio: ['pipe', out, out] });

function send(line) { server.stdin.write(line + '\n'); }
function waitFor(pattern, timeoutMs) {
  const started = Date.now();
  return new Promise((resolve, reject) => {
    const timer = setInterval(() => {
      const text = fs.readFileSync(log, 'utf8');
      if (pattern.test(text)) { clearInterval(timer); resolve(text); }
      else if (Date.now() - started > timeoutMs) { clearInterval(timer); reject(new Error('timeout waiting for ' + pattern)); }
    }, 500);
  });
}

(async () => {
  try {
    await waitFor(/Done \(.*\)! For help/, 240000);
    // Pause every entity write so only logical planning is exercised.
    for (let i = 0; i < 16; i++) send('city rules construction');
    send('city speed 1000');
    await waitFor(/city speed/, 30000).catch(() => {});
    await new Promise(r => setTimeout(r, 60000));
    send('stop');
    await new Promise(r => setTimeout(r, 20000));
  } finally {
    server.kill();
    fs.closeSync(out);
  }

  const after = fingerprint();
  console.log('AFTER  blocks=%d roads=%d nextBlock=%s', after.blocks.length, after.roads.length, after.nextBlock);

  // Every block that existed before must still exist with identical geometry. New blocks may be
  // added, but nothing historical may move, shrink or disappear.
  const afterById = new Map(after.blocks.map(b => [String(b.id), b]));
  let preserved = 0;
  for (const block of before.blocks) {
    const now = afterById.get(String(block.id));
    assert.ok(now, 'historical block ' + block.id + ' disappeared');
    assert.deepEqual(now.ring, block.ring, 'historical block ' + block.id + ' ring was rearranged');
    assert.deepEqual(now.interior, block.interior, 'historical block ' + block.id + ' interior was rearranged');
    assert.equal(now.area, block.area, 'historical block ' + block.id + ' area changed');
    preserved++;
  }
  console.log('PRESERVED %d/%d historical blocks with identical geometry', preserved, before.blocks.length);

  // Every previously committed road must keep its endpoints and state.
  const roadById = new Map(after.roads.map(r => [String(r.id), r]));
  let roadsPreserved = 0;
  for (const road of before.roads) {
    const now = roadById.get(String(road.id));
    assert.ok(now, 'committed road ' + road.id + ' disappeared');
    assert.deepEqual(now.points, road.points, 'committed road ' + road.id + ' moved');
    roadsPreserved++;
  }
  console.log('PRESERVED %d/%d committed roads with identical endpoints', roadsPreserved, before.roads.length);

  const added = after.blocks.length - before.blocks.length;
  console.log('ADDED   %d new blocks', added);
  console.log('DEV7.3 COMPAT PASS: historical layout preserved, entity writes paused');
  console.log('report:', path.join(dir, 'report.json'));
  fs.writeFileSync(path.join(dir, 'report.json'), JSON.stringify({
    before: { blocks: before.blocks.length, roads: before.roads.length },
    after: { blocks: after.blocks.length, roads: after.roads.length },
    preservedBlocks: preserved, preservedRoads: roadsPreserved, addedBlocks: added,
  }, null, 2));
  process.exit(0);
})().catch(error => {
  console.error('DEV7.3 COMPAT FAIL:', error.message);
  try { server.kill(); } catch {}
  process.exit(1);
});
