/* Visual check of the redesigned map UI. Renders the real tools/city-map.html against a mock
 * server and captures the toolbar and a centered modal at common desktop resolutions.
 *
 * Run: node tools/visual-check.cjs [output-dir]
 */
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {spawn} = require('node:child_process');

const outDir = path.resolve(process.argv[2] || 'build/tmp/ui-shots');
fs.mkdirSync(outDir, {recursive:true});
const html = fs.readFileSync(path.join(__dirname, 'city-map.html'));
const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'livingcity-visual-'));
const chrome = process.env.CHROME_PATH || findChrome();
const browser = spawn(chrome, ['--remote-debugging-port=0', '--user-data-dir='+profile,
    '--headless', '--disable-gpu', '--no-first-run', 'about:blank'], {windowsHide:true, stdio:'ignore'});

function findChrome() {
 const root = path.join(process.env.LOCALAPPDATA || os.homedir(), 'ms-playwright');
 for (const entry of fs.readdirSync(root).reverse()) {
  const candidate = path.join(root, entry, 'chrome-headless-shell-win64', 'chrome-headless-shell.exe');
  if (fs.existsSync(candidate)) return candidate;
 }
 throw Error('Set CHROME_PATH to a Chromium executable');
}

const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const hall = {x:8,z:8};
const city = {id:1,nationId:7,nationName:'松原',capital:true,hall,pop:9,beds:12,cycle:30};
const town = {...city, chunks:[{x:0,z:0},{x:1,z:0}], roads:[{x:13,z:8}],
 buildings:[{id:21,kind:'HOUSE',x:10,z:10,level:1,sync:'synced',beds:3}],
 plots:[{id:21,x:10,z:10,width:4,depth:4}], quarrySite:{x:4,z:3}, quarry:8, trade:{port:{land:{x:14,z:9},berth:{x:4,z:2}},operating:false}};
const port = {land:{x:14,z:9},berth:{x:4,z:2}};
const overview = {city,population:9,beds:12,pendingBeds:3,pendingBuildings:1,wood:2,stone:3,territory:2,
 project:{kind:'HOUSE',targetId:21,targetLevel:2,paidHours:4,requiredHours:9,paused:true},
 trade:{port,operating:false,portWork:5,coins:540,escrow:110,incoming:2,reserved:1,
  procurement:{units:3,deadline:41,localCost:230,localCycles:6,decision:'优先本地'}}};
const leases = new Set();

const fixture = http.createServer(async (req,res) => {
 const url = new URL(req.url,'http://127.0.0.1');
 const params = Object.fromEntries(url.searchParams);
 if (url.pathname === '/') {res.setHeader('Content-Type','text/html; charset=utf-8');res.end(html);return;}
 const json = (data,status=200) => {
  const bytes = Buffer.from(JSON.stringify(data));
  res.writeHead(status,{'Content-Type':'application/json','Content-Length':bytes.length});res.end(bytes);
 };
 const summary = () => ({protocol:4,mode:'live',present:true,editable:true,world:'地图测试',cycles:30,
  speed:5,effective:leases.size?0:5,gamePaused:false,suspended:!!leases.size,limit:128,layer:'surface',
  cities:[city],player:hall,heldWindows:leases.size});
 switch (url.pathname) {
  case '/api/summary': json(summary()); return;
  case '/api/render': json({revision:'g1',unchanged:false,state:{mode:'live',cities:[town],war:null,
    expeditions:[],voyages:[],tradeSupported:true,unlimited:false,layer:'surface',
    streetBlocks:[{id:61,city:1,ring:[{x:16,y:64,z:6},{x:31,y:64,z:6},{x:31,y:64,z:19},{x:16,y:64,z:19}],
      interior:[{x:18,z:9,width:10,depth:9}],area:90,state:'AWAITING_PREPARATION',roads:[45]}],
    designRoads:[],development:[]}}); return;
  case '/api/object': {
   leases.add(params.window);
   const tab = params.tab;
   const revision = 'obj-'+params.type+'-'+tab+'-'+(params.page||0);
   let data = overview;
   if (params.type === 'nation') data = {id:7,name:'松原',cities:[city]};
   if (params.type === 'chunk') data = {x:0,z:0,owner:1,loaded:true};
   if (params.type === 'city' && tab === 'needs') data = {priority:0,layers:[
     {id:0,tracked:true,satisfaction:.5,gap:5},{id:1,tracked:true,satisfaction:.8,gap:2}]};
   if (params.type === 'city' && tab === 'inventory') data = {used:2,capacity:54,legacyFood:21,
     overflowBatches:2,defense:.15,production:'制面包',items:[{slot:0,item:'minecraft:bread',count:8}]};
   json({type:params.type,tab,page:Number(params.page||0),pageSize:32,total:1,revision,unchanged:false,data});
   return;
  }
  case '/api/map/view': json({tiles:[],status:{settings:{border:8,radius:4,workers:2,seedWorkers:2,budgetMs:2,guardMs:45},
    maxWorkers:8,mspt:25,busy:0,deferred:false,parallelSeed:true,visibleReady:0,visibleTotal:0,borderLeft:0,
    history:{active:false,stage:'idle'},profile:{}}}); return;
  case '/api/map/status': json({settings:{border:8,radius:4,workers:2,seedWorkers:2,budgetMs:2,guardMs:45},
    maxWorkers:8,mspt:25,busy:0,deferred:false,parallelSeed:true,visibleReady:0,visibleTotal:0,borderLeft:0,
    history:{active:false,stage:'idle'},profile:{}}); return;
  case '/api/map/debug': json({planning:null,development:null,regions:[],roads:[],streets:[],blocks:[],ends:[],spaces:[]}); return;
  case '/api/action': {
   let body='';for await (const chunk of req) body+=chunk;
   const action = JSON.parse(body);
   if (action.action === 'window') leases.delete(action.id);
   json(summary()); return;
  }
  default: json({error:'not found'},404);
 }
});

let socket, serial = 0;
const pending = new Map();
async function send(method, params) {
 const id = ++serial;
 socket.send(JSON.stringify({id,method,params}));
 return new Promise((resolve,reject) => pending.set(id,{resolve,reject}));
}
const value = async expression => {
 const result = await send('Runtime.evaluate',{expression,returnByValue:true,awaitPromise:true});
 if (result.exceptionDetails) throw Error(JSON.stringify(result.exceptionDetails));
 return result.result.value;
};
const click = async selector => value(`document.querySelector(${JSON.stringify(selector)}).click()`);
const rightClick = async (x,z) => value(`(()=>{
 const target=document.querySelector('canvas');const rect=target.getBoundingClientRect();
 const sx=${x},sz=${z};const px=rect.left+((sx-cx)*scale+0)+rect.width/2;
 const py=rect.top+((sz-cz)*scale+0)+rect.height/2;
 target.dispatchEvent(new MouseEvent('contextmenu',{clientX:px,clientY:py,bubbles:true,cancelable:true,button:2}));
})()`);
const waitFor = async (check,label) => {
 const started = Date.now();
 while (Date.now() - started < 15000) {
  const result = await check();
  if (result) return result;
  await delay(80);
 }
 throw Error('timed out: '+label);
};
const shot = async name => {
 const {data} = await send('Page.captureScreenshot',{format:'png'});
 const file = path.join(outDir,name+'.png');
 fs.writeFileSync(file,Buffer.from(data,'base64'));
 console.log('wrote',file);
};

async function run() {
 await new Promise(resolve => fixture.listen(0,'127.0.0.1',resolve));
 const base = 'http://127.0.0.1:'+fixture.address().port+'/';
 const marker = path.join(profile,'DevToolsActivePort');
 const port = await waitFor(()=>fs.existsSync(marker)&&fs.readFileSync(marker,'utf8').split(/\r?\n/)[0],'devtools');
 const [tab] = await (await fetch('http://127.0.0.1:'+port+'/json/list')).json();
 socket = new WebSocket(tab.webSocketDebuggerUrl);
 await new Promise((resolve,reject) => {socket.onopen=resolve;socket.onerror=reject;});
 socket.onmessage = event => {
  const message = JSON.parse(event.data);
  if (message.id && pending.has(message.id)) {
   const {resolve,reject} = pending.get(message.id);
   pending.delete(message.id);
   message.error ? reject(Error(JSON.stringify(message.error))) : resolve(message.result);
  }
 };
 await send('Runtime.enable');
 await send('Page.enable');

 for (const [w,h,label] of [[1920,1080,'1920x1080'],[1440,900,'1440x900'],[1280,800,'1280x800']]) {
  await send('Emulation.setDeviceMetricsOverride',{width:w,height:h,deviceScaleFactor:1,mobile:false});
  await send('Page.navigate',{url:base+'#live=fixture'});
  await waitFor(()=>value("typeof liveAccess!=='undefined'&&liveAccess&&current?.list?.length===1"),'live load');
  // openTools() toggles, so retry until the category is actually selected instead of assuming a
  // single click always lands.
  for (let attempt = 0; attempt < 6; attempt++) {
   if (await value("document.querySelector('#civilizationTools') && !document.querySelector('#civilizationTools').hidden")) break;
   await click('[data-tools="civilization"]');
   await delay(200);
  }
  await waitFor(()=>value("document.querySelector('#civilizationTools') && !document.querySelector('#civilizationTools').hidden"),'civilization tools');
  await waitFor(()=>value("document.querySelectorAll('.iconTool').length===6"),'icon grid');
  await delay(400);
  await shot('toolbar-'+label);

  // Open the inspection through the same entry point the map uses, so the shot shows the real
  // modal rather than depending on a pixel-perfect right-click hit test.
  await value("openObject('city',1)");
  await waitFor(()=>value("(()=>{const b=document.querySelector('.modalBackdrop');return b? !b.hidden : false;})()"),'modal');
  await waitFor(()=>value("document.querySelector('.modalBody').textContent.length>20"),'detail');
  await delay(250);
  await shot('modal-'+label);

  const metrics = await value(`(()=>{
   const d=document.querySelector('.modalDialog').getBoundingClientRect();
   const b=getComputedStyle(document.querySelector('.modalBackdrop'));
   return {ratio:+(d.width/innerWidth).toFixed(3),
    centred:Math.abs((d.left+d.right)/2-innerWidth/2)<2,
    fitsViewport:d.height<=innerHeight,
    scrollable:document.querySelector('.modalBody').scrollHeight>=document.querySelector('.modalBody').clientHeight,
    overlay:b.backgroundColor, inert:document.querySelector('main').inert};
  })()`);
  console.log(label, JSON.stringify(metrics));

  await click('.modalDialog [data-tab="needs"]');
  await delay(350);
  await shot('modal-needs-'+label);
  await click('.modalDialog>header button');
  await waitFor(()=>value("document.querySelector('.modalBackdrop').hidden"),'closed');
 }
 console.log('VISUAL CHECK DONE:',outDir);
}

run().catch(error => {console.error('VISUAL CHECK FAILED:',error.message);process.exitCode=1;})
 .finally(()=>{try{browser.kill();}catch{}try{fixture.close();}catch{}});
