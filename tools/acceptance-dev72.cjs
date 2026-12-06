/**
 * Dev.7.2 acceptance: replay a save and confirm city #3 plans a SECOND street block,
 * then reserves a real plot for a new house, with entity writes paused.
 *
 * The source save is never written: the world is copied into a scratch directory first.
 *
 * Usage:
 *   node tools/acceptance-dev72.cjs [path-to-save] [path-to-server-fixture]
 *
 * Defaults target this developer's machine layout. Any Fabric 1.20.1 server directory that
 * already contains .fabric / libraries / versions / fabric-server-launch.jar works as a fixture;
 * the acceptance jar and the matching fabric-api are copied into it.
 */
const fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const zlib = require('node:zlib'), assert = require('node:assert/strict');

const ROOT = path.resolve(__dirname, '..');
const SAVE = process.argv[2] || 'H:/我的世界fabric1.20.1/minecraft/saves/新的世界 (9)';
const BASE = path.resolve(process.argv[3] || path.join(ROOT, 'build/tmp/dev3-flat-ijROgB'));
const JAR = path.join(ROOT, 'build/libs/livingcity-1.3.0-dev.7.2.jar');
const NBT = path.join(ROOT, 'build/tmp/client-driver/node_modules/prismarine-nbt');
const JAVA = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin/java.exe')
  : 'C:/Program Files/Zulu/zulu-17/bin/java.exe';

const nbt = require(NBT);
const dir = fs.mkdtempSync(path.join(ROOT, 'build/tmp/dev72-e2e-'));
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
const report = { jar: JAR, api };

// Copy the real save so nothing writes to the user's world.
const worldDst = path.join(dir, 'world');
fs.cpSync(path.join(SAVE, 'region'), path.join(worldDst, 'region'), { recursive: true });
fs.cpSync(path.join(SAVE, 'data'), path.join(worldDst, 'data'), { recursive: true });
fs.cpSync(path.join(SAVE, 'level.dat'), path.join(worldDst, 'level.dat'));
for (const d of ['entities', 'poi', 'DIM-1', 'DIM1']) {
  const src = path.join(SAVE, d);
  if (fs.existsSync(src)) fs.cpSync(src, path.join(worldDst, d), { recursive: true });
}

fs.writeFileSync(path.join(dir, 'server.properties'), [
  'server-ip=127.0.0.1', 'server-port=45955', 'online-mode=false',
  'view-distance=3', 'simulation-distance=3', 'spawn-protection=0', 'level-name=world'
].join('\n') + '\n');

const cityFile = path.join(worldDst, 'data/livingcity_city.dat');
const sleep = ms => new Promise(r => setTimeout(r, ms));
const readNbt = () => nbt.simplify(nbt.parseUncompressed(zlib.gunzipSync(fs.readFileSync(cityFile)))).data;

function counts(root) {
  const gp = root.gridPlanning || {};
  const blocks = (gp.blocks || []).filter(b => b.city === 3);
  const city = root.cities['3'];
  const sites = city.developmentSites || {};
  const reserved = Object.values(sites).filter(s => s.state === 'PREPARED').length;
  const delivered = Object.values(sites).filter(s => s.state === 'LOGICAL_DEVELOPED' || s.state === 'DELIVERED').length;
  return { nextBlock: gp.nextBlock, blocks: blocks.length, reserved, delivered, sites: Object.keys(sites).length };
}

async function boot(round, test) {
  const log = fs.createWriteStream(path.join(dir, 'boot' + round + '.log'));
  const server = cp.spawn(JAVA,
    ['-Xmx1536m', '-Dfile.encoding=UTF-8', '-jar', 'fabric-server-launch.jar', 'nogui'],
    { cwd: dir, windowsHide: true });
  let out = '';
  const exit = new Promise((res, rej) => { server.once('error', rej); server.once('exit', res); });
  for (const s of [server.stdout, server.stderr]) s.on('data', b => { log.write(b); out += b.toString(); });
  const send = t => server.stdin.write(t + '\n');
  async function until(marker, timeout = 20000, from = 0) {
    const end = Date.now() + timeout;
    while (!out.includes(marker, from) && Date.now() < end && server.exitCode === null) await sleep(80);
    assert(out.includes(marker, from), 'Missing ' + marker + '\n' + out.slice(-3000));
  }
  async function issue(text, marker) { const from = out.length; send(text); await until(marker, 20000, from); }
  async function save() { await issue('save-all flush', 'Saved the game'); return readNbt(); }
  try { await until('Done (', 180000); await test({ send, until, issue, save }); }
  finally {
    const timer = setTimeout(() => server.kill(), 25000);
    if (server.exitCode === null) send('stop');
    const code = await exit; clearTimeout(timer); log.end();
    assert.equal(code, 0, 'server exited non-zero, see boot' + round + '.log');
  }
}

(async () => {
  // Baseline: what the save carries before anything runs.
  const before = readNbt();
  const c0 = counts(before);
  console.log('BEFORE', JSON.stringify(c0));
  const siteIds0 = new Set(Object.keys(before.cities['3'].developmentSites || {}));

  // Pause entity writes so only the logical planner moves.
  const raw = nbt.parseUncompressed(zlib.gunzipSync(fs.readFileSync(cityFile)));
  raw.value.data.value.cityRules.value.construction.value = 0;
  fs.writeFileSync(cityFile, zlib.gzipSync(nbt.writeUncompressed(raw)));

  let last, after;
  await boot(1, async ({ send, issue, save, until }) => {
    await issue('city speed 1000', 'City simulation 1000');
    const end = Date.now() + 150000;
    let probes = 0;
    do {
      await sleep(6000);
      // Ask the real planner what it is rejecting before reading the save.
      send('city debug planning 3');
      await sleep(1200);
      const c = counts(await save());
      console.log('cycle', String((await save()).worldCycle), 'blocks', c.blocks, 'reserved', c.reserved);
      if (c.blocks >= 2 && c.reserved > 0) break;
      if (++probes > 20) break;
    } while (Date.now() < end);
    await issue('city speed 0', 'City simulation paused');
    after = await save();
  });

  const c1 = counts(after);
  const siteIds1 = new Set(Object.keys(after.cities['3'].developmentSites || {}));
  const newSites = [...siteIds1].filter(id => !siteIds0.has(id));
  console.log('AFTER ', JSON.stringify(c1), 'newSites', newSites);

  assert.equal(after.cityRules.construction, 0, 'entity writes were expected to stay paused');
  assert(c1.blocks >= 2, 'city 3 did not plan a second street block: ' + JSON.stringify(c1));
  assert(c1.nextBlock > c0.nextBlock, 'nextBlock did not advance');
  assert(c1.reserved > 0, 'no plot was reserved for a new house');
  assert(newSites.length > 0, 'no new development site appeared');

  const newBlock = after.gridPlanning.blocks.filter(b => b.city === 3 && b.id > 3);
  console.log('NEW BLOCK:', JSON.stringify(newBlock));
  for (const b of newBlock) {
    assert(b.interior && b.interior.length > 0, 'new block has no interior');
    assert(b.area >= 64, 'new block too small: ' + b.area);
  }
  report.result = { before: c0, after: c1, newSites, newBlock };
  fs.writeFileSync(path.join(dir, 'report.json'), JSON.stringify(report, null, 2));
  console.log('DEV7.2 PASS: city 3 planned a second block and reserved a plot with entity writes paused');
  console.log('report:', path.join(dir, 'report.json'));
})().catch(e => { console.error(e); process.exit(1); });

