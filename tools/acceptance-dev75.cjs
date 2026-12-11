// Run from the repository root with Java 17 and the acceptance fixture's prismarine-nbt.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const zlib = require('node:zlib');
const {spawn} = require('node:child_process');
const nbt = require(process.env.LIVINGCITY_NBT_MODULE || '../build/tmp/client-driver/node_modules/prismarine-nbt');

const [save, serverTemplate, version = '1.3.0-dev.7.5', cityId = '3'] = process.argv.slice(2);
assert(save && serverTemplate && process.env.JAVA_HOME,
  'Usage: node tools/acceptance-dev75.cjs <world> <server-template> [version] [city-id]');
const selection = process.env.LIVINGCITY_STEPS_ONLY === '1' ? []
  : version.endsWith('7.4') ? [[1, 65000], [10, 16000], [1000, 10000]]
  : [[1, 65000], [10, 16000], [100, 10000], [1000, 10000]];
const baseline = version.endsWith('7.4');
const scratch = fs.mkdtempSync(path.resolve('build/tmp/dev75-live-'));
for (const entry of ['.fabric', 'libraries', 'versions', 'eula.txt', 'fabric-server-launch.jar']) {
  fs.cpSync(path.join(serverTemplate, entry), path.join(scratch, entry), {recursive: true});
}
fs.mkdirSync(path.join(scratch, 'mods'));
const api = fs.readdirSync(path.join(serverTemplate, 'mods')).find(name => name.startsWith('fabric-api-'));
assert(api, 'The server template needs Fabric API');
fs.copyFileSync(path.join(serverTemplate, 'mods', api), path.join(scratch, 'mods', api));
const mod = 'livingcity-' + version + '.jar';
fs.copyFileSync(path.join('build/libs', mod), path.join(scratch, 'mods', mod));
const world = path.join(scratch, 'world');
fs.mkdirSync(world);
for (const entry of ['level.dat', 'data', 'region', 'entities', 'poi', 'DIM-1', 'DIM1']) {
  const file = path.join(save, entry);
  if (fs.existsSync(file)) fs.cpSync(file, path.join(world, entry), {recursive: true});
}
fs.writeFileSync(path.join(scratch, 'server.properties'),
  'server-ip=127.0.0.1\nserver-port=' + (process.env.LIVINGCITY_TEST_PORT || '45959') +
  '\nonline-mode=false\nview-distance=3\nsimulation-distance=3\nlevel-name=world\n');

const cityFile = path.join(world, 'data/livingcity_city.dat');
// dev.7.5 exposes `city debug construction`, so the tested build pauses physical writes
// through its own command. The dev.7.4 baseline has no such command and is paused by
// rewriting the same persisted budget field the command sets.
if (baseline) {
  const raw = nbt.parseUncompressed(zlib.gunzipSync(fs.readFileSync(cityFile)));
  raw.value.data.value.cityRules.value.construction.value = 0;
  fs.writeFileSync(cityFile, zlib.gzipSync(nbt.writeUncompressed(raw)));
}

const long = value => Array.isArray(value) ? value[0] * 2 ** 32 + (value[1] >>> 0) : Number(value);
function read() {
  const state = nbt.simplify(nbt.parseUncompressed(zlib.gunzipSync(fs.readFileSync(cityFile)))).data;
  const city = state.cities[cityId];
  assert(city, 'City id is absent from the copied save');
  const blocks = state.gridPlanning.blocks || [];
  const sites = Object.values(city.developmentSites || {});
  const ledger = city.ledger;
  return {
    cycle: long(state.worldCycle), cityCycle: long(ledger.cycleCount), population: ledger.population,
    blocks: blocks.filter(block => String(block.city) === cityId).length,
    sites: sites.length, logicalSites: sites.filter(site => site.state === 'LOGICAL_DEVELOPED').length,
    anchors: Object.keys(city.anchors || {}).length, physicalWriteBudget: state.cityRules.construction,
    territory: city.chunks.length, food: ledger.foodPoints, wood: ledger.timber, stone: ledger.stone,
    hours: ledger.totalBuildHours, labor: ledger.totalLaborProduced
  };
}

const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const java = path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
const log = fs.createWriteStream(path.join(scratch, 'server.log'));
const server = spawn(java, ['-Xmx1536m', '-Dfile.encoding=UTF-8', '-jar', 'fabric-server-launch.jar', 'nogui'],
  {cwd: scratch, windowsHide: true});
const exit = new Promise((resolve, reject) => {
  server.once('exit', resolve);
  server.once('error', reject);
});
let output = '';
for (const stream of [server.stdout, server.stderr]) stream.on('data', bytes => {
  log.write(bytes);
  output += bytes.toString();
});

async function until(marker, cursor = 0, timeout = 20000) {
  const stop = Date.now() + timeout;
  while (!output.includes(marker, cursor) && Date.now() < stop && server.exitCode === null) await delay(100);
  assert(output.includes(marker, cursor), 'Missing log marker ' + marker + '\n' + output.slice(-3000));
}
async function command(input, marker) {
  const cursor = output.length;
  server.stdin.write(input + '\n');
  await until(marker, cursor);
}
async function flush() {
  await command('save-all flush', 'Saved the game');
  return read();
}
async function diagnostics() {
  const start = output.length;
  await command('city debug throughput ' + cityId, 'JVM堆=');
  const line = output.slice(start);
  return {heapMiB: Number(line.match(/JVM堆=(\d+)MiB/)?.[1]),
    lastCycleMillis: Number(line.match(/上回合=(\d+(?:\.\d+)?)ms/)?.[1])};
}

(async () => {
  try {
    await until('Done (', 0, 180000);
    if (!baseline) await command('city debug construction true', '实体方块写入 暂停');
    await command('city speed 0', 'City simulation paused');
    const first = await flush();
    const measurements = [];
    for (const [speed, milliseconds] of selection) {
      await command('city speed ' + speed, 'City simulation ' + speed);
      const start = process.hrtime.bigint();
      await delay(milliseconds);
      const runtime = baseline ? null : await diagnostics();
      await command('city speed 0', 'City simulation paused');
      const seconds = Number(process.hrtime.bigint() - start) / 1e9;
      const last = await flush();
      const previous = measurements.at(-1)?.last || first;
      const result = {speed, seconds, cycles: last.cycle - previous.cycle,
        cyclesPerSecond: (last.cycle - previous.cycle) / seconds, runtime, last};
      assert(result.cycles > 0, 'No actual committed cycles at speed ' + speed);
      measurements.push(result);
      console.log(JSON.stringify(result));
    }

    let steps = null;
    if (!baseline) {
      const before = await flush();
      await command('city step 25', '已排定 25 个完整逻辑回合');
      let after = before;
      const stop = Date.now() + 25000;
      while (after.cycle - before.cycle < 25 && Date.now() < stop) {
        await delay(1500);
        after = await flush();
      }
      await delay(500);
      after = await flush();
      assert.equal(after.cycle - before.cycle, 25, 'Manual batch did not commit exactly 25 real cycles');
      assert.equal(after.physicalWriteBudget, 0, 'Physical writes were unexpectedly enabled');
      assert.equal(after.anchors, first.anchors, 'Physical building anchors changed during paused construction');
      steps = {before, after};
    }
    fs.writeFileSync(path.join(scratch, 'report.json'), JSON.stringify({version, cityId, first, measurements, steps}, null, 2));
    console.log('PASS ' + version + ' ' + scratch);
  } finally {
    if (server.exitCode === null) server.stdin.write('stop\n');
    const timer = setTimeout(() => server.kill(), 30000);
    const code = await exit;
    clearTimeout(timer);
    log.end();
    assert.equal(code, 0, 'Server exited unexpectedly');
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
