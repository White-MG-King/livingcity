/* Run with Node 22+ and CHROME_PATH set to a Chromium executable when Playwright's
 * Windows headless shell is unavailable. This fixture never contacts Minecraft. */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {spawn} = require('node:child_process');

const html = fs.readFileSync(path.join(__dirname, 'city-map.html'));
const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'livingcity-map-test-'));
const chrome = process.env.CHROME_PATH || findChrome();
const browser = spawn(chrome, ['--remote-debugging-port=0', '--user-data-dir='+profile,
    '--headless', '--disable-gpu', '--no-first-run', 'about:blank'], {windowsHide:true, stdio:'ignore'});
let launchError;
browser.on('error', error => { launchError = error; });

function findChrome() {
 const root = path.join(process.env.LOCALAPPDATA || os.homedir(), 'ms-playwright');
 for (const entry of fs.readdirSync(root).reverse()) {
  const candidate = path.join(root, entry, 'chrome-headless-shell-win64', 'chrome-headless-shell.exe');
  if (fs.existsSync(candidate)) return candidate;
 }
 throw Error('Set CHROME_PATH to a Chromium executable');
}

const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
async function until(check, description) {
 const started = Date.now();
 while (Date.now() - started < 12000) {
  if (launchError) throw launchError;
  const result = await check();
  if (result) return result;
  await delay(50);
 }
 throw Error('Timed out waiting for '+description);
}

const hall = {x:8,z:8};
const city = {id:1,nationId:7,nationName:'松原',capital:true,hall,pop:9,beds:12,cycle:30};
const port = {land:{x:14,z:9},berth:{x:4,z:2}};
const plannedRoad = {id:45,city:1,points:[{x:15,y:64,z:3},{x:25,y:64,z:3}],width:2,reserveWidth:8,
 travelWidth:2,level:'ALLEY',state:'PLANNED',phase:'PLANNED',progress:0,blocked:'',
 paved:{x:15,z:3,width:12,depth:2},redline:{x:12,z:0,width:18,depth:8}};
const plannedBlock = {id:61,city:1,ring:[{x:16,y:64,z:6},{x:31,y:64,z:6},{x:31,y:64,z:19},{x:16,y:64,z:19}],
 interior:[{x:18,z:9,width:10,depth:9}],area:90,state:'AWAITING_PREPARATION',roads:[45,46,47,48],
 terrain:{minY:63,maxY:64,meanCost:.2,observed:1,estimated:2}};
const grownSite={id:21,city:1,block:61,rect:{x:10,z:10,width:4,depth:4},grade:64,zone:'RESIDENTIAL',state:'DELIVERED',
 cut:2,fill:1,earthwork:4,reason:'建筑已落成',blueprint:'house_4bed_compact',rotation:'NONE'};
const planningTrait={style:'ORTHOGONAL',spacing:32,regularity:90,enclosure:80,mainRatio:25,reserveBias:1,compactness:70,terrainAdaptation:70,expansionReserve:50};
const town = {...city, chunks:[{x:0,z:0},{x:1,z:0}],roads:[{x:13,z:8}],
 buildings:[{id:21,kind:'HOUSE',x:10,z:10,level:1,sync:'synced',beds:3}],
 plots:[{id:21,x:10,z:10,width:4,depth:4}],quarrySite:{x:4,z:3},quarry:8,trade:{port,operating:false}};
const land = {x:0,z:0,classification:'SUITABLE',reason:'FLAT_OR_GENTLE',source:'OBSERVED',biome:'plains',
 revision:1,grade:.12,roughness:.2,localRelief:2,meanY:64,minY:63,maxY:65,completeness:1,water:0,lava:0,cost:1};
const thresholds = {maxWaterFraction:.35,maxHeightAboveSea:128,maxGrade:.8,maxRoughness:3,maxLocalRelief:6,maxEdgeDifference:6,minCompleteness:.875};
const atlas = {settings:{border:8,radius:4,workers:2,seedWorkers:2,budgetMs:2,guardMs:45},
 maxWorkers:8,mspt:25,busy:0,deferred:false,parallelSeed:true,visibleReady:0,visibleTotal:0,borderLeft:0,
 history:{active:false,stage:'idle'},profile:{FEATURE:{operations:2,wallNanos:1200000,unitsPerSecond:8}}};
const overview = {city,population:9,beds:12,pendingBeds:3,pendingBuildings:1,wood:2,stone:3,territory:2,
 project:{kind:'HOUSE',targetId:21,targetLevel:2,paidHours:4,requiredHours:9,paused:true},
 trade:{port,operating:false,portWork:5,coins:540,escrow:110,incoming:2,reserved:1,
  procurement:{units:3,deadline:41,localCost:230,localCycles:6,decision:'优先本地'}}};
const economy = {used:2,capacity:54,legacyFood:21,court:[{id:70,role:'KING',weight:2,desired:'minecraft:diamond',held:''}],
 overflowBatches:2,defense:.15,production:'制面包'};
const war = {relations:[],armies:[{city:1,nation:7,x:11,z:8,soldiers:20,organization:90,food:45,order:'HOME'}],
 guards:[{city:1,soldiers:7}],reports:[]};
const seen = {summaries:[], renders:[], objects:[], actions:[], debug:[], unexpected:[], offlineStates:0};
const leases = new Set();
let roadTestMode=false,refuseHold=false;
let batch,blocksRender=false,abortedRenders=0,modernOffline=false;
const summary = () => ({protocol:4,mode:'live',present:true,editable:true,world:'地图测试',cycles:30,
 speed:5,effective:leases.size?0:5,gamePaused:false,suspended:!!leases.size,limit:128,layer:'surface',cities:[city],player:hall,
 heldWindows:leases.size});

const fixture = http.createServer(async (req,res) => {
 const url = new URL(req.url, 'http://127.0.0.1');
 const params = Object.fromEntries(url.searchParams);
 if (url.pathname === '/') { res.setHeader('Content-Type','text/html; charset=utf-8');res.end(html);return; }
 const json = (data,status=200) => {
  const bytes=Buffer.from(JSON.stringify(data));
  const headers={'Content-Type':'application/json'};
  if(url.pathname!=='/api/map/debug')headers['Content-Length']=bytes.length;
  res.writeHead(status,headers);res.end(bytes);
 };
 if (req.headers.authorization!=='Bearer fixture') {
  if (url.pathname==='/api/state') {
   seen.offlineStates++;
   json({mode:'offline',present:true,editable:true,pop:9,cycles:30,speed:0,seed:'123',layer:'surface',
    cities:[{...town,food:18,wood:2,stone:3,economy:{used:1,capacity:54,legacyFood:0,items:[{slot:0,item:'minecraft:bread',count:7}]}}]});
   return;
  }
  if(!modernOffline){json({error:'Offline protocol unavailable'},404);return;}
  if(url.pathname==='/api/summary'){
   seen.summaries.push(params);
   json({protocol:4,present:true,cycles:30,speed:0,windowPaused:leases.size>0,limit:128,layer:'surface',cities:[city]});
   return;
  }
 }
 switch(url.pathname) {
  case '/api/summary':
   seen.summaries.push(params);json(summary());return;
  case '/api/render': {
   seen.renders.push(params);
   const revision='geometry-'+params.x+','+params.z+','+params.w+','+params.h;
   if (blocksRender) {
    res.on('close',()=>{if(!res.writableEnded)abortedRenders++;});
    await delay(650);
    if (res.destroyed) return;
   }
   json(params.rev===revision?{revision,unchanged:true}:{revision,unchanged:false,state:{mode:'live',cities:[town],expeditions:[],voyages:[],development:[grownSite],streetBlocks:[plannedBlock],designRoads:[plannedRoad]}});
   return;
  }
  case '/api/object': {
   seen.objects.push(params);
   // A detail page must never be served without a confirmed pause. The fixture can be told to
   // refuse the hold so the browser's "not paused yet" path is exercised.
   if(refuseHold){json({error:'模拟尚未暂停，请重试。'},409);return;}
   leases.add(params.window);
   const {type,tab,page}=params;
   let data=overview,total=1;
   if(type==='nation')data={id:7,name:'松原',cities:[city]};
   if(type==='building')data={...town.buildings[0],state:'ACTIVE',width:4,depth:4,busy:true,development:grownSite};
   if(type==='chunk')data={chunk:{x:Number(params.x)>>4,z:Number(params.z)>>4,owner:1,loaded:true},land};
   if(type==='road')data={road:plannedRoad,section:{lanes:2,sidewalks:0,greenery:0,median:0,reserved:6},capacity:0,blocks:[61],trait:planningTrait,
    phase:'PLANNED',progress:0,blocked:'',requiredHours:12.5,paidHours:0,timber:2,stone:1,canUpgrade:true};
   if(type==='block')data={block:plannedBlock,surveyedLots:1,occupiedLots:0,trait:planningTrait,development:[grownSite]};
   if(type==='city'&&tab==='inventory'){
    total=54;data={...economy,
     items:[{slot:page==='0'?0:36,item:page==='0'?'minecraft:bread':'minecraft:diamond',count:8}]};
   }
   if(type==='city'&&tab==='needs')data={priority:0,layers:[{id:0,tracked:true,satisfaction:.5,gap:5}]};
   if(type==='city'&&tab==='industry')data={production:'制面包',forest:true,quarryWork:8,wood:2,stone:3,economy};
   if(type==='city'&&tab==='buildings')data=[{id:21,kind:'HOUSE',state:'ACTIVE',bedCount:3,level:1,busy:true}];
   if(type==='world'&&tab==='war')data=war;
   const revision=type+'-'+tab+'-'+page;
   json({type,tab,page:Number(page),pageSize:32,total,revision,unchanged:params.rev===revision,data:params.rev===revision?null:data});
   return;
  }
  case '/api/map/view':json({tiles:[],status:{...atlas,batch}});return;
  case '/api/map/status':json({...atlas,batch});return;
  case '/api/map/land':json({cells:[land],thresholds,cache:{computations:1,hits:2,invalidations:0,regionRebuild:1},queue:{queued:0,inFlight:0}});return;
  case '/api/map/point':json({source:'saved',connectedWaterCells:0,ground:{y:64,biome:'plains',material:'grass_block'},land});return;
  case '/api/map/debug':
   seen.debug.push(params);json({
    development:params.planningCity?{policy:'STANDARD',buildings:5,demandArea:400,reservedArea:720,usedArea:80,reason:'等待实景地基验收'}:undefined,
    planning:params.planningCity?{city:Number(params.planningCity),roads:9,blocks:2,testMode:roadTestMode,result:'暂未提交',reason:'等待候选区块地形缓存'}:undefined,
    roads:[{id:1,points:[{x:10,y:65,z:3},{x:15,y:65,z:3}],width:2,state:'PLANNED'}],
    streets:[plannedRoad],blocks:[plannedBlock],
    ends:[{x:15,y:65,z:3,city:1}],spaces:[{id:5,role:'ROAD',x:10,z:2,width:5,depth:3}],
    regions:[{cells:[{x:0,z:0}],boundary:[{x:0,z:0}]}]});
   return;
  case '/api/action': {
   let body='';for await(const chunk of req)body+=chunk;
   const action=JSON.parse(body);seen.actions.push(action);
   if(action.action==='roadTestMode')roadTestMode=action.enabled;
   if(action.action==='window')leases.delete(action.id);
   if(action.action==='mapBatch'){
    const state={start:'running',pause:'paused',resume:'running',cancel:'cancelled'}[action.op];
    batch={state,progress:{total:null,completed:8,skipped:1,failed:0,inflight:2,queued:5,elapsed:2300,throughput:3.9}};
   }
   json(req.headers.authorization?summary():{protocol:4,present:true,cycles:30,speed:0,windowPaused:leases.size>0,limit:128,layer:'surface',cities:[city]});return;
  }
  default:
   seen.unexpected.push(url.pathname);json({error:'Unexpected '+url.pathname},404);
 }
});

let socket;
async function run() {
 await new Promise(resolve=>fixture.listen(0,'127.0.0.1',resolve));
 const marker=path.join(profile,'DevToolsActivePort');
 const debuggingPort=await until(()=>fs.existsSync(marker)&&fs.readFileSync(marker,'utf8').split(/\r?\n/)[0],'DevTools');
 const [tab]=await (await fetch('http://127.0.0.1:'+debuggingPort+'/json/list')).json();
 socket=new WebSocket(tab.webSocketDebuggerUrl);
 await new Promise((resolve,reject)=>{socket.onopen=resolve;socket.onerror=reject;});
 const pending=new Map(),errors=[];
 let serial=0;
 socket.onmessage=event=>{
  const message=JSON.parse(event.data);
  if(message.method==='Runtime.exceptionThrown'){
   const detail=message.params.exceptionDetails;
   errors.push(detail);
   console.error(detail.exception?.description||detail.text);
  }
  const waiter=pending.get(message.id);
  if(waiter){pending.delete(message.id);message.error?waiter.reject(Error(JSON.stringify(message.error))):waiter.resolve(message.result);}
 };
 const send=(method,params={})=>new Promise((resolve,reject)=>{
  const id=++serial;pending.set(id,{resolve,reject});socket.send(JSON.stringify({id,method,params}));
 });
 const value=async expression=>{
  const result=await send('Runtime.evaluate',{expression,returnByValue:true,awaitPromise:true});
  assert(!result.exceptionDetails,JSON.stringify(result.exceptionDetails));
  return result.result.value;
 };
 const click=selector=>value('document.querySelector('+JSON.stringify(selector)+').click()');
 const has=(selector,text)=>value('document.querySelector('+JSON.stringify(selector)+')?.textContent.includes('+JSON.stringify(text)+')');
 const rightClick=(x,z)=>value(`(() => {
  const rect=canvas.getBoundingClientRect();
  canvas.dispatchEvent(new MouseEvent('contextmenu',{button:2,clientX:rect.left+w/2+(${x}/16-cx)*scale,
   clientY:rect.top+h/2+(${z}/16-cz)*scale,bubbles:true,cancelable:true}));
 })()`);
 const base='http://127.0.0.1:'+fixture.address().port+'/';
 await send('Runtime.enable');await send('Page.enable');
 await send('Emulation.setDeviceMetricsOverride',{width:1280,height:820,deviceScaleFactor:1,mobile:false});
 await send('Page.navigate',{url:base+'#live=fixture'});
 await until(()=>value("typeof current!=='undefined' && current?.plots?.some(p=>p.id===21)"),'viewport geometry');
 assert(await value("[...current.cells.values()].flatMap(cell=>cell.points).some(point=>point.type==='port' && point.label.includes('泊位子格 4, 2'))"));
 assert(await value("[...current.cells.values()].flatMap(cell=>cell.points).some(point=>point.type==='quarry' && point.label.includes('已投产'))"));
 assert(await value("document.querySelector('#cityListPanel').hidden && !document.querySelector('#cities').children.length"));
 assert.equal(seen.objects.length,0,'Object details must be lazy');
 assert(await value(`(()=>{
  const preview=mapData({data:{cities:{1:{townHall:0n,ledger:{buildings:[
   {id:90,kind:'HOUSE',state:'ACTIVE',bedCount:4},{id:91,kind:'HOUSE',state:'ACTIVE',bedCount:4}
  ]},virtualSites:{90:{x:40,z:40,width:7,depth:9}},buildingPlots:{91:{x:62,z:16,width:7,depth:9}}}}}});
  const pins=[...preview.cells.values()].flatMap(cell=>cell.points).filter(pin=>pin.buildingId);
  return pins.length===1&&pins[0].buildingId===91&&preview.plots.length===1&&preview.plots[0].id===91
   &&preview.list[0].beds===8;
 })()`),'Old map-only guesses must not render, and booked locations and ledger beds must remain');
 assert(await value("geometryState.development[0].zone==='RESIDENTIAL' && geometryState.development[0].grade===64"));
 await value('window.stableMap=current');
 await until(()=>seen.renders.some(row=>row.rev),'conditional render refresh');
 assert(await value('window.stableMap===current'),'Unchanged render rebuilt the current map');
 assert(seen.summaries.every(row=>row.session.match(/^[0-9a-f-]{36}$/)));
 await click('[data-tools="civilization"]');
 await rightClick(7,7);
 await until(()=>has('.modalDialog','9 / 12'),'city overview');
 assert(await has('.modalDialog','升级 #21 → Lv.2 · 4 / 9 工时 · 暂停'));
 assert(await has('.modalDialog','5.40 · 冻结 1.10'));
 assert(await has('.modalDialog','优先本地'));
 const cityLease=seen.objects[0].window;
 await until(()=>seen.summaries.some(row=>row.windows===cityLease),'window heartbeat');
 await until(()=>has('#offlineStatus','设定 5×'),'manual speed retained while suspended');
 await click('.modalDialog [data-tab="inventory"]');
 await until(()=>has('.modalDialog','面包 ×8'),'first inventory page');
 assert(await has('.modalDialog','旧粮食储备 · 21 饱食点'));
 assert(await has('.modalDialog','建筑防御加成 · 15%'));
 assert(await has('.modalDialog','待掉落批次 · 2'));
 assert(await has('.modalDialog','钻石 · 身份权重 2 · 待满足'));
 assert(!seen.objects.some(row=>row.tab==='needs'),'Only active detail tab should load');
 await value("[...document.querySelectorAll('.modalDialog button')].find(button=>button.textContent==='下一页').click()");
 await until(()=>has('.modalDialog','钻石 ×8'),'next inventory page');
 await click('.modalDialog [data-tab="industry"]');
 await until(()=>has('.modalDialog','采石工时 · 8'),'industry details');
 assert(await has('.modalDialog','建筑防御加成 · 15%'));
 await click('.modalDialog [data-tab="buildings"]');
 await until(()=>has('.modalDialog','账本工程进行中'),'busy city building page');
 assert(await value("[...document.querySelectorAll('.modalDialog button')].find(button=>button.textContent==='排入建设工程').disabled"));
 // Replacing the inspected object releases only the previous window's own token.
 await click('.iconTool[data-object="building"]');await rightClick(11,11);
 await until(()=>has('.modalDialog[data-type="building"]','住宅 #21'),'building plot hit test');
 assert(await has('.modalDialog','实体已完成 · Y 64'));
 assert(await value("[...document.querySelectorAll('.modalDialog button')].find(button=>button.textContent==='升级').disabled"));
 assert.equal(leases.size,1,'replacing the object must leave exactly one token');
 await click('.iconTool[data-object="nation"]');await rightClick(9,9);
 await until(()=>has('.modalDialog[data-type="nation"]','松原'),'nation detail');
 await click('.iconTool[data-object="chunk"]');await rightClick(10,10);
 await until(()=>has('.modalDialog[data-type="chunk"]','适合开发'),'block-coordinate chunk detail');
 await rightClick(8,8);
 assert.equal(await value("document.querySelectorAll('.modalDialog').length"),1,'one modal at a time');
 assert(seen.objects.some(row=>row.type==='chunk'&&row.id==='0'&&Number(row.x)>=8&&Number(row.x)<=10));
 await click('.modalDialog>header button');
 // Every replaced object released its own token, so closing the last one must leave none.
 await until(()=>leases.size===0,'closing the modal releases the token');
 await click('#warObject');
 await until(()=>has('.modalDialog[data-type="world"]','城市 #1 驻防 · 7 人'),'military garrison details');
 await click('[aria-label="跳到城市 #1 的军队"]');
 assert(await value('cx===11.5&&cz===8.5'));
 await click('.modalDialog>header button');
 assert.equal(seen.debug.length,0,'Debug data is opt in');
 await click('#debugLayers summary');
 await until(()=>has('#planningSummary','规划路段 9'),'planning counts without overlays').catch(async error=>{
  console.error('Planning debug',seen.debug,await value("({open:document.querySelector('#debugLayers').open, summary:document.querySelector('#planningSummary').textContent,status:document.querySelector('#debugStatus').textContent,city:document.querySelector('#planningCity').value})"));
  throw error;
 });
 assert(await has('#planningSummary','等待候选区块地形缓存'));
 assert(await has('#developmentSummary','待落实 5 栋'));
 await click('#planningTest');
 await until(()=>has('#planningTest','关闭首个街区试建'),'road-first test mode enabled');
 assert(seen.actions.some(row=>row.action==='roadTestMode'&&row.city===1&&row.enabled));
 await click('#planningTest');
 await until(()=>has('#planningTest','开启首个街区试建'),'road-first test mode disabled');
 await click('#debugLayers summary');
 for(const kind of ['roads','ends','spaces','regions'])await click('[data-debug="'+kind+'"]');
 await until(()=>seen.debug.length&&has('#debugStatus','48'),'debug data');
 assert(seen.debug.every(row=>Number(row.w)<=48&&Number(row.h)<=48));
 await value("for(const win of [...objectWindows.values()])closeObject(win.key)");
 assert(!seen.objects.some(row=>row.type==='road'||row.type==='block'),'Planning details must be lazy');
 await click('.iconTool[data-object="road"]');await rightClick(21,4);
 await until(()=>has('.modalDialog[data-type="road"]','红线宽度 · 8 格'),'road detail by right click');
 assert(await has('.modalDialog','生效通行容量 · 0'));
 assert(await has('.modalDialog','工程阶段 · 规划待投入'));
 assert(await has('.modalDialog','当前工程工时 · 0.0 / 12.5'));
 await click('.iconTool[data-object="block"]');
 await until(()=>value('planningDebug?.blocks?.some(block=>block.id===61)'),'block layer redraw');
 await rightClick(22,13);
 await until(()=>has('.modalDialog[data-type="block"]','红线外净面积 · 90 格²'),'block interior by right click');
 assert(await has('.modalDialog','居住 · 实体已完成'));
 assert(seen.objects.some(row=>row.type==='road'&&row.id==='45')&&seen.objects.some(row=>row.type==='block'&&row.id==='61'));
 await value("for(const win of [...objectWindows.values()])closeObject(win.key)");
 blocksRender=true;
 await value('cx+=60;draw()');
 const before=seen.renders.length;
 await until(()=>seen.renders.length>before,'first panned view');
 await value('cx+=60;draw()');
 await until(()=>abortedRenders>0,'offscreen render abort');
 blocksRender=false;
 await click('#worldToolsBack');
 await value("document.querySelector('#mapPerformance details').open=true;document.querySelector('#batchTools').open=true");
 await until(()=>value("!document.querySelector('#batchSettings button').disabled"),'batch form');
 await value("document.querySelector('#batchSettings [name=scope]').value='view';document.querySelector('#batchSettings [name=scope]').onchange();document.querySelector('#batchSettings [name=pauseClock]').checked=true");
 await click('#batchSettings button[type="submit"]');
 await until(()=>seen.actions.some(row=>row.action==='mapBatch'&&row.op==='start'),'batch start');
 const start=seen.actions.find(row=>row.action==='mapBatch');
 assert.equal(start.scope,'view');assert(start.pauseClock);assert.deepEqual(start.kinds,['tile','land','region']);
 await until(()=>has('#batchProgress','总量待确定'),'unbounded discovery progress');
 assert(!(await has('#batchProgress','%')));
 assert(await has('#batchProfile','文件读写 · 未采样'));
 await click('[data-batch="pause"]');
 await until(()=>has('#batchProgress','已暂停'),'batch pause');
 await click('[data-batch="resume"]');
 await until(()=>has('#batchProgress','正在处理'),'batch resume');
 await click('[data-batch="cancel"]');
 await until(()=>has('#batchProgress','已取消'),'batch cancel');
 const performance=await value("({...window.webMetrics,cityCards:document.querySelector('#cities').children.length,windows:document.querySelectorAll('.modalDialog').length})");
 assert(performance.requests>0&&performance.byteSamples>0&&performance.readBytes>0);
 assert(performance.byteSamples<performance.requests,'Missing length must stay unsampled');
 assert(performance.firstLoads>=5&&Number.isFinite(performance.lastFirstLoadMs));
 assert(performance.draws>0&&Number.isFinite(performance.drawMs));
 assert.equal(performance.cityCards,0);
 assert(await has('#webPerformance','最近详情首载'));
 console.log('Browser performance:',JSON.stringify({...performance,averageDrawMs:performance.drawMs/performance.draws}));
 await send('Page.navigate',{url:base+'?offline=1'});
 await until(()=>value("typeof current!=='undefined' && current?.list?.[0]?.id==='1'"),'offline state');
 await click('[data-tools="civilization"]');
 await rightClick(8,8);
 await until(()=>has('.modalDialog','9 / 12'),'offline city overview');
 await click('.modalDialog [data-tab="inventory"]');
 await until(()=>has('.modalDialog','面包 ×7'),'offline inventory');
 modernOffline=true;leases.clear();
 const legacyPolls=seen.offlineStates;
 await send('Page.navigate',{url:base+'?offline=4'});
 await until(()=>value("typeof offlineWindows!=='undefined' && offlineWindows && current?.plots?.some(p=>p.id===21)"),'offline protocol geometry');
 assert(await value("document.querySelector('#cityListPanel').hidden && !document.querySelector('#cities').children.length"));
 await click('[data-tools="civilization"]');
 await rightClick(8,8);
 await until(()=>has('.modalDialog','9 / 12'),'offline service object');
 await until(()=>has('#offlineStatus','详情已暂缓时钟'),'offline window suspension');
 await click('.modalDialog>header button');
 await until(()=>leases.size===0,'offline lease release');
 let views=seen.renders.length;
 await value('cx+=12;draw()');
 await until(()=>seen.renders.length>views,'offline render after pan');
 views=seen.renders.length;
 await click('#plus');
 await until(()=>seen.renders.length>views,'offline render after zoom');
 assert.equal(seen.offlineStates,legacyPolls,'Modern offline view should not poll full state');

 // --- Centered modal and pause contract ---
 await send('Page.navigate',{url:base+'#live=fixture'});
 await until(()=>value("typeof liveAccess!=='undefined' && liveAccess && current?.list?.length===1"),'live reload');
 await click('[data-tools="civilization"]');

 // The modal is centred against the viewport, covered by an overlay, and the background is inert.
 await rightClick(8,8);
 await until(()=>value("!document.querySelector('.modalBackdrop').hidden"),'modal opens');
 const layout=await value(`(()=>{
  const dialog=document.querySelector('.modalDialog').getBoundingClientRect();
  const backdrop=getComputedStyle(document.querySelector('.modalBackdrop'));
  const main=document.querySelector('main');
  return {dialogWidth:dialog.width,viewport:innerWidth,ratio:dialog.width/innerWidth,
   centred:Math.abs((dialog.left+dialog.right)/2-innerWidth/2)<2,
   overlay:backdrop.backgroundColor,inert:main.inert,role:document.querySelector('.modalDialog').getAttribute('aria-modal')};
 })()`);
 assert(layout.ratio>0.6&&layout.ratio<0.85,'modal width must be 65-80% of the viewport, got '+layout.ratio);
 assert(layout.centred,'modal must be centred against the whole viewport');
 assert(layout.inert,'the background must be inert while a modal is open');
 assert.equal(layout.role,'true','the dialog must be modal');
 // The map camera must not move while the modal is open or after it closes.
 const camera=await value("({cx,cz,scale})");
 await value("dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}))");
 await until(()=>value("document.querySelector('.modalBackdrop').hidden"),'Escape closes the modal');
 assert(await value("document.querySelector('main').inert===false"),'the background must be interactive again');
 const restored=await value("({cx,cz,scale})");
 assert.deepEqual(restored,camera,'closing the modal must not move the map camera');
 await until(()=>leases.size===0,'Escape released the pause token');
 // Focus returns to a real control, never to the document body.
 assert(await value("document.activeElement && document.activeElement!==document.body && document.activeElement.closest('#toolSidebar, nav.toolRail')!==null"),
  'focus must return to the toolbar after closing');

 // A refused pause must not present data: the page waits and retries instead.
 refuseHold=true;
 await rightClick(8,8);
 await until(()=>value("!document.querySelector('.modalBackdrop').hidden"),'modal opens before hold is confirmed');
 assert(await value("!document.querySelector('.modalBody').textContent.includes('9 / 12')"),
  'no data may be presented while the pause is unconfirmed');
 refuseHold=false;
 await until(()=>has('.modalDialog','9 / 12'),'detail appears once the pause is confirmed');

 // Switching tabs keeps the same pause token and never resumes the simulation.
 const tabToken=await value("[...objectWindows.keys()][0]");
 await click('.modalDialog [data-tab="inventory"]');
 await until(()=>has('.modalDialog','面包'),'inventory tab');
 assert.equal(await value("[...objectWindows.keys()][0]"),tabToken,'switching tabs must keep the same token');
 assert.equal(leases.size,1,'switching tabs must not release or duplicate the pause');

 // Replacing the inspected object releases only the old token.
 await click('.modalDialog>header button');
 await until(()=>leases.size===0,'close released the token');
 await rightClick(8,8);
 await until(()=>has('.modalDialog','9 / 12'),'second inspection');
 assert.equal(leases.size,1,'a new inspection holds exactly one token');

 // Every object type resolves through its own tool rather than opening unrelated information.
 await click('.modalDialog>header button');
 await until(()=>leases.size===0,'closed before tool sweep');
 for(const tool of ['city','nation','building','chunk','road','block']){
  await click(`.iconTool[data-object="${tool}"]`);
  assert.equal(await value("objectTool"),tool,'tool selection must follow the icon grid');
  const hint=await value("document.querySelector('#objectHint').textContent");
  assert(hint.includes('右键点选'),'the hint must describe the selected tool: '+hint);
 }
 assert.equal(await value("document.querySelectorAll('.iconTool').length"),6,'six inspection tools');
 assert(await value("document.querySelectorAll('.iconTool[aria-pressed=true]').length===1"),
  'exactly one tool is selected at a time');

 // pagehide must release every held token so an abandoned tab cannot freeze the core clock.
 // Select the city tool again first: the sweep above left the block tool active, and a block
 // tool over a city hall resolves nothing.
 await click('.iconTool[data-object="city"]');
 await rightClick(8,8);
 await until(()=>leases.size===1,'token held before pagehide');
 await value("dispatchEvent(new PageTransitionEvent('pagehide'))");
 await until(()=>leases.size===0,'pagehide released the token');

 assert.deepEqual(errors,[]);
 assert.deepEqual(seen.unexpected,[]);
 console.log('Map v4 browser fixture passed (viewport, object leases, pagination, batch, debug, offline, centered modal, pause contract)');
}

run().catch(error=>{console.error(error);process.exitCode=1;}).finally(()=>{
 socket?.close();fixture.close();browser.kill();
});
