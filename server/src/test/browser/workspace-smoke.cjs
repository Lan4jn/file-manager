// Real templates and scripts with loopback fixtures only; no real credentials, storage or business writes.
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const { createHash } = require('node:crypto');
const { spawn } = require('node:child_process');
const assert = require('node:assert/strict');
const root = path.resolve(__dirname, '../../main/resources/static');
const projectVersion = fs.readFileSync(path.resolve(__dirname, '../../../../pom.xml'), 'utf8').match(/<artifactId>file-manager<\/artifactId>\s*<version>([^<]+)<\/version>/)[1];
const chrome = process.env.CHROME_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const items = [
 {objectName:'交付文件/项目文档/',fileName:'项目文档',isFolder:true,size:0,uploadTime:'2026-11-16T09:24:00'},
 {objectName:'交付文件/产品使用手册.pdf',fileName:'产品使用手册.pdf',isFolder:false,size:8808038,contentType:'application/pdf',uploadTime:'2026-11-16T10:20:00'},
 {objectName:'交付文件/一个用于验证超长文件名与操作区域不会互相遮挡的交付素材归档.zip',fileName:'一个用于验证超长文件名与操作区域不会互相遮挡的交付素材归档.zip',isFolder:false,size:432852172,contentType:'application/zip',uploadTime:'2026-11-16T10:32:00'}
];
const share = {fileName:'产品交付文件',isFolder:true,hasPassword:false,displayPath:'team-documents/交付文件',expireTime:'2026-11-23 18:00',frontendDownloadThresholdMB:100};
let shareVariant = "normal";
let trashSupported = false;
let trashRestored = false;
let refreshedStats = false;
const zones = [
 {name:'team-documents',zoneId:'team-documents',displayName:'团队文档',datasourceId:'documents-fs',datasourceName:'团队目录',datasourceType:'FS',readOnly:false,creationDate:'2026-09-08 09:15:00',objectCount:3,totalSize:441660210,statsStatus:'SUCCESS',statsUpdatedAt:'2026-11-16 10:45:00'},
 {name:'zone-release',zoneId:'zone-release',displayName:'发布交付归档',datasourceId:'archive-minio',datasourceName:'发布归档',datasourceType:'MINIO',readOnly:false,creationDate:'2026-10-20 15:36:00',objectCount:128,totalSize:19821284000,statsStatus:'SUCCESS',statsUpdatedAt:'2026-11-16 10:45:00'},
 {name:'zone-readonly',zoneId:'zone-readonly',displayName:'团队文档',datasourceId:'archive-minio',datasourceName:'发布归档',datasourceType:'MINIO',readOnly:true,compatible:true,creationDate:'2026-10-29 11:42:00'}
];
const trashRow = {id:'trash-smoke',bucketName:'w'.repeat(63),zoneName:'旧版合同归档',datasourceId:'documents-fs',datasourceName:'团队目录',originalKey:'交付文件/待还原资料.pdf',
 fileName:'待还原资料.pdf',folder:false,plainSize:8192,storedSize:8224,deletedBy:'editor',
 deletedAt:new Date(Date.now()-3600000).toISOString(),expireAt:new Date(Date.now()+6*86400000).toISOString()};
const trashPolicies = [];
const retiredStorageRequests = [];
const requests = [];
const workbenchShareCountRequests = [];
const staticNotFound = new Set();
const messageSockets = new Set();
const credentials = {username:'visual-test', password:'workspace-smoke-only'};
const user = {id:11,username:credentials.username,nickname:'视觉测试',roles:['ADMIN'],token:'workspace-smoke-token'};
const adminPermissions = {superAdmin:true,menuPermissions:[],apiPermissions:[],bucketPermissions:[]};
const challenge = {challengeId:'smoke-challenge',nonce:'smoke-nonce'};
const sha512 = value => createHash('sha512').update(value).digest('hex');
let authenticated = false;
let releaseBucketLoad;
let markBucketLoadStarted;
const bucketLoadGate = new Promise(resolve => { releaseBucketLoad = resolve; });
const bucketLoadStarted = new Promise(resolve => { markBucketLoadStarted = resolve; });
const sendJson = (res, data) => {
 res.writeHead(200, {'Content-Type':'application/json'});
 res.end(JSON.stringify({code:200,data}));
};
const server = http.createServer(async (req,res) => {
 const url = new URL(req.url,'http://localhost');
 const name = url.pathname.replace(/^\/fm/, '');
 if(name.startsWith('/api/')) {
  requests.push(name);
  let data = [];
    if(name==='/api/auth/login' && req.method==='POST'){
     let body='';for await(const chunk of req)body+=chunk;
     const {username,challengeId,passwordProof}=JSON.parse(body);
     authenticated = username===credentials.username && challengeId===challenge.challengeId
       && passwordProof===sha512(`${sha512(credentials.password)}:${challenge.nonce}`);
     if(authenticated){sendJson(res,user);return;}
     res.writeHead(401);res.end();return;
    }
   if(name==='/api/trash/restore' && req.method==='POST'){
    let body='';for await(const chunk of req)body+=chunk;
    const payload=JSON.parse(body);trashPolicies.push(payload);
    if(payload.conflictPolicy==='RENAME')trashRestored=true;
    data=trashRestored?{restoredCount:1,restoredKeys:['交付文件/待还原资料_restored_2.pdf'],conflicts:[]}
      :{restoredCount:0,restoredKeys:[],conflicts:[{id:trashRow.id,bucketName:trashRow.bucketName,originalKey:trashRow.originalKey}]};
    res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify({code:200,data}));return;
   }
   if(/^\/api\/admin\/datasources(?:\/|$)/.test(name) || name==='/api/file/buckets/datasources' || name==='/api/file/zone-datasources'
     || (name==='/api/file/buckets' && req.method!=='GET')){
    retiredStorageRequests.push(`${req.method} ${name}`);
    res.writeHead(404);res.end();return;
   }
   if(name==='/api/file/buckets/stats/refresh' && req.method==='POST'){
    refreshedStats=true;
    res.writeHead(200,{'Content-Type':'application/json'});
    res.end(JSON.stringify({code:200,data:{started:true,status:'RUNNING'}}));return;
   }
   if(req.method!=='GET'){res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify({code:400,message:'界面验证环境不执行登录或业务写入'}));return;}
   if(name.startsWith('/api/share/') && shareVariant==='expired'){res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify({code:410,message:'分享已过期'}));return;}
  if(name==='/api/auth/runtime-config') data={appVersion:projectVersion,forceHttps:false};
  else if(name==='/api/auth/login-challenge') data=challenge;
   else if(name==='/api/auth/current-permissions') data=adminPermissions;
   else if(name==='/api/config/ui') data={mode:'full',maxFileSizeMB:500,allowedExtensionsText:'pdf,zip',uploadTransportMode:'DIRECT',downloadTransportMode:'DIRECT',uploadDialogMode:'MANUAL',fileDropMode:'MANUAL',fileRowHiddenActions:['DELETE','MOVE','COPY']};
   else if(name==='/api/admin/file-config'||name==='/api/file/upload-config') data={maxFileSize:500*1024*1024,allowedExtensions:['pdf','zip'],uploadDialogMode:'MANUAL',fileDropMode:'MANUAL',fileRowHiddenActions:['DELETE','MOVE','COPY']};
    else if(name==='/api/file/buckets'){
     markBucketLoadStarted();
     await bucketLoadGate;
     data=refreshedStats?zones.map(zone=>zone.zoneId==='zone-release'?{...zone,objectCount:129}:zone):zones;
    }
   else if(name==='/api/file/buckets/stats/status') data={status:refreshedStats?'SUCCESS':'IDLE'};
   else if(name==='/api/messages/inbox') data={items:[{id:501,title:'收到目录分享',content:'内容维护向你分享了「交付文件」',shareContentText:'交付文件 / 验收材料',senderUsername:'editor',relatedShareCode:'visual-test',createTime:'2026-11-16 09:12:00',read:false}],total:1};
   else if(name==='/api/share/list') {
      if(url.searchParams.get('validOnly')==='true')workbenchShareCountRequests.push(Object.fromEntries(url.searchParams));
      data={items:[{id:601,fileName:'产品使用手册.pdf',shareCode:'visual-test',targetType:'LINK',createTime:'2026-11-16 10:24:00',expireTime:new Date(Date.now()+2*86400000).toISOString(),viewCount:12}],total:1};
    }
   else if(name==='/api/audit-logs') data={items:[{id:701,createTime:'2026-11-16 10:32:14',operatorUsername:'editor',module:'文件',action:'上传',targetName:'交付清单.xlsx',bucketName:'team-documents',objectName:'交付文件/交付清单.xlsx',success:true}],total:1};
   else if(name==='/api/workbench/overview') data={defaultWorkbench:true,recentDirectories:[{bucketName:'team-documents',directoryPath:'交付文件/验收材料/',directoryName:'验收材料',pathText:'team-documents / 交付文件 / 验收材料',visitTime:'2026-11-16 10:32:00'},{bucketName:'team-documents',directoryPath:'项目文档/',directoryName:'项目文档',pathText:'team-documents / 项目文档',visitTime:'2026-11-16 09:24:00'}],favoriteDirectories:[{bucketName:'team-documents',directoryPath:'交付文件/',directoryName:'交付文件',pathText:'team-documents / 交付文件'}],shareReminders:[{id:501,messageId:501,title:'收到目录分享',content:'内容维护向你分享了「交付文件」',shareContentText:'交付文件 / 验收材料',createTime:'2026-11-16 09:12:00',read:false}]};
   else if(name==='/api/admin/users') data=[{id:11,username:'demo-admin',nickname:'演示管理员',enabled:true,roles:[{id:1,code:'ADMIN',name:'管理员'}]},{id:12,username:'editor',nickname:'内容维护',enabled:true,roles:[{id:2,code:'USER',name:'普通用户'}]}];
   else if(name==='/api/admin/roles') data=[{id:1,code:'ADMIN',name:'管理员',description:'管理存储、用户与系统配置'},{id:2,code:'USER',name:'普通用户',description:'按授权访问目录与文件'}];
   else if(name==='/api/share/info'||name==='/api/share/access-info') data={...share,hasPassword:shareVariant==='password'};
  else if(name==='/api/share/items') data=shareVariant==='empty'?[]:items;
  else if(name==='/api/trash/status') data={supported:trashSupported,providerType:trashSupported?'local':'minio',retentionDays:trashSupported?7:0,itemCount:trashSupported&&!trashRestored?1:0,totalPlainSize:trashSupported&&!trashRestored?8192:0,totalStoredSize:trashSupported&&!trashRestored?8224:0};
   else if(name==='/api/trash/list'){
    const rows=trashSupported&&!trashRestored?[trashRow]:[];
    data={items:rows,total:rows.length,page:1,size:20,pages:rows.length};
   }
   else if(name==='/api/file/list') {
    const rows = url.searchParams.get('folder') === '交付文件/' ? items : [];
    data={items:rows,total:rows.length,page:1,size:25};
   }
  res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify({code:200,data}));return;
 }
 const file = path.resolve(root, '.'+(name==='/'?'/index.html':decodeURIComponent(name)));
 if(!file.startsWith(root+path.sep)||!fs.existsSync(file)||!fs.statSync(file).isFile()){
   staticNotFound.add(url.pathname);res.writeHead(404);res.end();return;
  }
 const mime={'.html':'text/html; charset=utf-8','.js':'text/javascript; charset=utf-8','.css':'text/css; charset=utf-8','.svg':'image/svg+xml','.ico':'image/x-icon','.woff2':'font/woff2','.jpg':'image/jpeg','.jpeg':'image/jpeg','.png':'image/png','.webp':'image/webp'};
 res.writeHead(200,{'Content-Type':mime[path.extname(file)]||'application/octet-stream'});res.end(fs.readFileSync(file));
});
server.on('upgrade', (req, socket) => {
 const url = new URL(req.url,'http://localhost');
 if(url.pathname!=='/ws/messages' || url.searchParams.get('token')!==user.token){socket.destroy();return;}
 const accept = createHash('sha1').update(req.headers['sec-websocket-key']+'258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
 socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: '+accept+'\r\n\r\n');
 messageSockets.add(socket);
 socket.on('error', () => socket.destroy());
 socket.on('close', () => messageSockets.delete(socket));
 socket.on('end', () => socket.destroy());
});

// Optional observer is for external, one-off diagnostics; normal smoke runs emit no artifacts.
async function run({observe = async () => {}} = {}) {
 await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));

 const profile=fs.mkdtempSync(path.join(os.tmpdir(),'workspace-ui-smoke-'));
 const browser=spawn(chrome,['--headless','--disable-gpu','--no-first-run','--no-default-browser-check','--remote-debugging-port=0','--user-data-dir='+profile,'about:blank']);
 let socket;const timer=setTimeout(()=>browser.kill(),120000);
 try {
  const endpoint=await new Promise((resolve,reject)=>{let text='';browser.stderr.on('data',b=>{text+=b;const match=text.match(/DevTools listening on (ws:\/\/[^\s]+)/);if(match)resolve(match[1]);});browser.once('error',reject);browser.once('exit',code=>reject(Error('Chrome exit '+code)));});
  socket=new WebSocket(endpoint);await new Promise((resolve,reject)=>{socket.onopen=resolve;socket.onerror=reject;});
  let id=0;const pending=new Map(),errors=[];
   let resolveFileChooser;
   socket.onclose=()=>{for(const request of pending.values())request.reject(Error('Chrome DevTools connection closed'));pending.clear();};
  socket.onmessage=e=>{const m=JSON.parse(e.data);if(m.method==='Runtime.exceptionThrown')errors.push(m.params.exceptionDetails);if(m.method==='Page.fileChooserOpened')resolveFileChooser?.(m.params);if(m.method==='Runtime.consoleAPICalled'){const text=m.params.args.map(a=>a.value||a.description||'').join(' ');if(m.params.type==='error'||/Failed to resolve component|Invalid vnode type/.test(text))errors.push({text});}if(pending.has(m.id)){const p=pending.get(m.id);pending.delete(m.id);m.error?p.reject(Error(m.error.message)):p.resolve(m.result);}};
  const send=(method,params={},sessionId)=>new Promise((resolve,reject)=>{const n=++id;pending.set(n,{resolve,reject});socket.send(JSON.stringify({id:n,method,params,...(sessionId?{sessionId}:{})}));});
  const {targetId}=await send('Target.createTarget',{url:'about:blank'});
  const {sessionId}=await send('Target.attachToTarget',{targetId,flatten:true});
  const cmd=(method,params)=>send(method,params,sessionId);
  const evaluate=async expression=>{const r=await cmd('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(JSON.stringify(r.exceptionDetails));return r.result.value;};
  const waitFor=expression=>evaluate('new Promise((resolve,reject)=>{const end=Date.now()+8000;function check(){if(('+expression+'))return resolve(true);if(Date.now()>end)return reject(Error("Condition timeout"));requestAnimationFrame(check)}check()})').catch(error=>{throw Error(`Condition not met: ${expression}`,{cause:error});});
  const settle=()=>evaluate('Promise.resolve(typeof Vue==="undefined"?undefined:Vue.nextTick()).then(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))).then(()=>Promise.all(document.getAnimations().filter(a=>a.effect && a.effect.getTiming().iterations!==Infinity).map(a=>a.finished.catch(()=>{}))))');
  const navigate=async file=>{await cmd('Page.navigate',{url:'http://127.0.0.1:'+server.address().port+'/fm/'+file});};
   const node = selector => `document.querySelector(${JSON.stringify(selector)})`;
   const visible = expression => `!!(${expression})?.getClientRects().length`;
   const clickNode=async expression=>{
    await waitFor(visible(expression));
    await evaluate(`(${expression}).scrollIntoView({block:'nearest',inline:'nearest'})`);
    const center=`(()=>{const el=${expression};if(!el)return null;const b=el.getBoundingClientRect();const x=b.x+b.width/2,y=b.y+b.height/2;const target=document.elementFromPoint(x,y);return {x,y,ready:!el.disabled&&el.contains(target),hit:target?.outerHTML.slice(0,220)}})()`;
    await waitFor(`(${center})?.ready`).catch(async error=>{
      throw Error(`Unreachable control ${expression}: ${JSON.stringify(await evaluate(center))}`,{cause:error});
    });
    const {x,y}=await evaluate(center);
    const point={x,y,button:'left',clickCount:1};
    await cmd('Input.dispatchMouseEvent',{type:'mousePressed',...point});
    await cmd('Input.dispatchMouseEvent',{type:'mouseReleased',...point});
   };
   const click=selector=>clickNode(node(selector));
   const textNode=(selector,text)=>`[...document.querySelectorAll(${JSON.stringify(selector)})].find(el=>el.getClientRects().length && el.textContent.trim()===${JSON.stringify(text)})`;
   const clickText=(selector,text)=>clickNode(textNode(selector,text));
   const menuLabels={workbench:'工作台',buckets:'文件区总览',files:'文件管理',trash:'回收站',shares:'我的分享','audit-logs':'操作日志',users:'用户管理',roles:'角色权限',config:'系统配置'};
   const selectMenu=menu=>clickNode(`[...document.querySelectorAll('.side-link')].find(el=>[el,...el.querySelectorAll('span')].some(label=>${JSON.stringify([menuLabels[menu]].flat())}.includes(label.textContent.trim())))`);
   const type=async (selector,text)=>{await click(selector);await cmd('Input.insertText',{text});};
   const pressKey=async (key,code=key,keyCode)=>{
    const params={key,code,windowsVirtualKeyCode:keyCode};
    await cmd('Input.dispatchKeyEvent',{type:'keyDown',...params});
    await cmd('Input.dispatchKeyEvent',{type:'keyUp',...params});
   };
   const toggleTheme=async (selector,theme)=>{await click(selector);await settle();assert.equal(await evaluate('document.documentElement.dataset.theme'),theme);};
   const dimensions=()=>evaluate(`({viewport:innerWidth,viewportHeight:innerHeight,document:document.documentElement.scrollWidth,body:document.body.scrollWidth,height:document.documentElement.scrollHeight,content:[...document.querySelectorAll('.login,.app,.workspace-main,#main-content,.page-content,.volume')].filter(el=>el.getClientRects().length).map(el=>({name:el.className,scroll:el.scrollWidth,client:el.clientWidth}))})`);
   const assertLayout=async label=>{
    const d=await dimensions();
    assert.ok(d.document<=d.viewport&&d.body<=d.viewport,`${label}: document overflow: ${JSON.stringify(d)}`);
    assert.ok(d.content.every(el=>el.scroll<=el.client),`${label}: application overflow: ${JSON.stringify(d)}`);
    return d;
   };
   const checkpoint=async label=>{
    await evaluate('document.getElementById("main-content")?.scrollTo(0,0)');
    await settle();await evaluate('document.fonts.ready');
    const d=await assertLayout(label);
    assert.equal(errors.length,0,JSON.stringify(errors));
    assert.deepEqual([...staticNotFound],[]);
    console.log(`Browser checkpoint ${label}: ${d.viewport}x${d.viewportHeight}; page errors=0; static 404=0; document/application horizontal overflow=0`);
    await observe(label,{cmd,evaluate,dimensions:d});
   };
   const layoutRegressions=[];
   const assertFileColumns=async label=>{
    const rows=await evaluate(`(() => [...document.querySelectorAll('.blueprint-file-table tbody tr')].map(row=>{
     const inside=(target,cell)=>{
      const a=target.getBoundingClientRect(),b=cell.getBoundingClientRect(),s=getComputedStyle(cell);
      return a.left>=b.left+parseFloat(s.paddingLeft)-1 && a.right<=b.right-parseFloat(s.paddingRight)+1;
     };
     const read=(column,selector)=>{
      const cell=row.cells[column].firstElementChild,el=cell.querySelector(selector);
      if(!el || !el.getClientRects().length)return {text:'',fits:false};
      const range=document.createRange();range.selectNodeContents(el);
      return {text:el.textContent.trim(),fits:range.getClientRects().length===1 && inside(range,cell) && inside(el,cell)};
     };
     const actions=row.querySelector('.file-row-actions');
     const buttons=[...actions.querySelectorAll('button')];
     const center=button=>{const r=button.getBoundingClientRect();return (r.top+r.bottom)/2;};
     return {type:read(2,'.file-type-label'),size:read(3,'span'),time:read(4,'span'),
      buttons:buttons.length,more:!!actions.querySelector('.file-row-more-trigger'),
      actionLine:new Set(buttons.map(button=>Math.round(center(button)))).size===1 && buttons.every(button=>inside(button,actions.closest('.cell')))};
    }))()`);
    const expected=[['文件夹','-','2026-11-16 09:24'],['PDF 文件','8.40 MB','2026-11-16 10:20'],['压缩包','412.80 MB','2026-11-16 10:32']];
    if(!rows.some(row=>row.more && row.buttons>=4) || !rows.every((row,i)=>row.actionLine &&
      [row.type,row.size,row.time].every((cell,j)=>cell.fits && cell.text===expected[i]?.[j]))) {
     layoutRegressions.push(`${label}: ${JSON.stringify(rows)}`);
    }
   };
   const luminance=color=>{
    const channels=color.match(/\d+/g).slice(0,3).map(value=>Number(value)/255);
    return channels.reduce((sum,c,i)=>sum+[.2126,.7152,.0722][i]*(c<=.04045?c/12.92:((c+.055)/1.055)**2.4),0);
   };
   const toolbarProbe=()=>evaluate('(()=>{const strip=document.querySelector(".path-strip"), field=strip.querySelector(".path-input-wrapper"), primary=strip.querySelector(".file-toolbar-upload"), more=strip.querySelector(".file-toolbar-more > summary");const box=e=>e?.getBoundingClientRect()?.toJSON();return {strip:box(strip),address:box(field),primary:box(primary),more:box(more),search:box(strip.querySelector(".file-search")),parent:box(strip.querySelector(".file-parent-button")),nav:[...strip.querySelectorAll(".nav-buttons button")].map(box).filter(x=>x.width>0),actions:[...strip.querySelectorAll(".action-buttons button")].map(box).filter(x=>x.width>0)}})()');
   const assertToolbar=async width=>{
    const p=await toolbarProbe();
    const inside=box=>box?.width>0&&box.left>=0&&box.right<=width&&box.top>=p.strip.top&&box.bottom<=p.strip.bottom;
    const sameLine=(a,b)=>Math.abs(a.top+a.height/2-b.top-b.height/2)<=5;
    assert.ok(p.address.width>=66&&[p.strip,p.address,p.search,p.primary,p.parent].every(inside),JSON.stringify(p));
    assert.ok(sameLine(p.parent,p.address),'Parent folder and address must share a row');
    if(width===1440){
     assert.ok(p.nav.length>=3&&p.actions.length>=7);
     assert.ok([...p.nav,...p.actions].every(box=>inside(box)&&sameLine(box,p.primary)),'Desktop actions must share a row with Upload');
    }
    if(width===390)assert.ok(inside(p.more)&&p.more.width>=40&&sameLine(p.more,p.primary),'Upload and more must share a row at 390px');
    console.log('Toolbar layout at '+width+'px',JSON.stringify({address:p.address.width,search:p.search.width,actions:p.actions.length}));
   };
   const assertResponsive=async name=>{
    for(const width of [1024,768,390]){
     await cmd('Emulation.setDeviceMetricsOverride',{width,height:width===390?844:width===768?1024:900,deviceScaleFactor:1,mobile:false});await settle();
     await assertLayout(`${name} at ${width}px`);
      if(name==='buckets' && width===390){
       const grid=await evaluate('(()=>{const panel=document.querySelector(".page-content--buckets .el-table"),row=panel.querySelector(".el-table__body tbody tr");return {cells:[...row.cells].map(e=>e.getBoundingClientRect().toJSON()), sort:[...panel.querySelectorAll("thead th.is-sortable")].filter(e=>e.getBoundingClientRect().width>0).length,card:panel.closest(".bucket-stats-card").getBoundingClientRect().toJSON()}})()');
       assert.equal(grid.cells.length,7);assert.ok(grid.card.left>=0&&grid.card.right<=390&&grid.cells.every(c=>c.width>0&&c.height>0),JSON.stringify(grid));assert.ok(grid.sort>=3,JSON.stringify(grid));
        const wrap = node('.bucket-stats-card .el-table__body-wrapper .el-scrollbar__wrap');
        assert.ok(await evaluate(`${wrap}.scrollWidth > ${wrap}.clientWidth`),'Zones table overflow must be local to the table');
        const action=node('.bucket-stats-card tbody tr button');
        await evaluate(`${action}.scrollIntoView({block:'nearest',inline:'nearest'})`);
        await waitFor(`(()=>{const el=${action};const b=el.getBoundingClientRect();return !el.disabled && el.contains(document.elementFromPoint(b.x+b.width/2,b.y+b.height/2))})()`);
        assert.ok(await evaluate(`${wrap}.scrollLeft > 0`),'Rightmost zone action must be reachable after table scrolling');
        await assertLayout('zones table scrolled at 390px');
        await evaluate(`${wrap}.scrollLeft=0`);
      }
      if(name==='files'){
       await assertToolbar(width);
       if(width===768){const v=await evaluate('(()=>{const box=s=>document.querySelector(s).getBoundingClientRect().toJSON();return {title:box(".topbar-path strong"), header:box(".topbar"), right:box(".topbar-actions")}})()');assert.ok(v.title.top>=v.header.top && v.right.bottom<=v.header.bottom,'Tablet header should not clip or overflow '+JSON.stringify(v));}
       if(width===390){const metrics=await evaluate('[...document.querySelectorAll(".drive-context .overview-card")].slice(1).map(e=>e.getBoundingClientRect().toJSON())');assert.equal(metrics.length,3);assert.ok(metrics.every(box=>box.width>0&&box.left>=0&&box.right<=390),JSON.stringify(metrics));assert.equal(new Set(metrics.map(box=>box.top)).size,1,'Mobile file metrics must occupy the same row');}
      }

    }
    await cmd('Emulation.setDeviceMetricsOverride',{width:1440,height:900,deviceScaleFactor:1,mobile:false});await settle();
   };
  await cmd('Page.enable');await cmd('Runtime.enable');
  await cmd('Emulation.setDeviceMetricsOverride',{width:1440,height:900,deviceScaleFactor:1,mobile:false});
   await navigate('index.html');await waitFor('document.querySelector(".login #login-username")');
   assert.equal(await evaluate('document.body.classList.contains("workspace-app")'),true);
   assert.equal(await evaluate('document.documentElement.dataset.theme'),'light');
   assert.equal(await evaluate('document.querySelectorAll(".login .feat > li").length'),4);
   assert.doesNotMatch(await evaluate('getComputedStyle(document.querySelector(".login")).backgroundImage+" "+getComputedStyle(document.body).backgroundImage'),/ground\.svg/,'Login must not use ground.svg');
   await evaluate('document.fonts.ready');
   assert.equal(await evaluate(`document.fonts.load('600 14px "Host Grotesk"', 'ABC').then(faces => faces.length > 0 && faces.every(face => face.status === 'loaded'))`),true,'Bundled local font must load');
   await settle();
   const desktopLogin = await dimensions();
   if(desktopLogin.height > 900){
    console.log('Login vertical layout:',JSON.stringify(await evaluate(`({styles:[...document.styleSheets].map(s=>s.href),boxes:[...document.querySelectorAll('body,#app,#app > *, .login > *, .feat')].map(el=>({name:el.className,rect:el.getBoundingClientRect().toJSON(),display:getComputedStyle(el).display,columns:getComputedStyle(el).gridTemplateColumns}))})`)),[...staticNotFound]);
   }
   assert.ok(desktopLogin.height <= 900, 'Desktop login should not have a redundant vertical scrollbar: '+JSON.stringify(desktopLogin));
   await checkpoint('login-light');
   await toggleTheme('.login .theme-toggle-btn','dark');
   assert.equal(await evaluate('document.documentElement.classList.contains("dark")'),true);
   await toggleTheme('.login .theme-toggle-btn','light');
   await assertResponsive('login');
   await cmd('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:1,mobile:false});await settle();
   await assertLayout('390px login');
   const loginBottom=await evaluate('document.querySelector(".login-submit").getBoundingClientRect().bottom');
   assert.ok(loginBottom<=844&&loginBottom>0,'Login button must be in the first viewport: '+loginBottom);
   await cmd('Emulation.setDeviceMetricsOverride',{width:1440,height:900,deviceScaleFactor:1,mobile:false});await settle();
   await type('#login-username',credentials.username);
   await type('#login-password',credentials.password);
   await click('.login-submit');
   await waitFor('document.querySelector(".app .side") && document.querySelector(".app .topbar") && document.querySelector(".workbench-directory-list--favorites .workbench-directory")');
   assert.equal(authenticated,true,'Login must send the real challenge proof to the loopback mock');
   assert.ok(requests.includes('/api/auth/current-permissions'),'The workspace must obtain its permissions through the mock API');
   await evaluate('window.ui = document.querySelector("#app").__vue_app__._instance.proxy');
   const state={currentBucket:'team-documents',currentFolder:'交付文件/'};
   const directoryButtons='[...document.querySelectorAll(".workbench-directory-list .workbench-directory")]';
   try {
    await Promise.race([
     bucketLoadStarted,
     new Promise((_,reject)=>setTimeout(()=>reject(Error('No initial bucket request reached the mock')),8000).unref())
    ]);
    await waitFor(`ui.bucketLoading && !ui.bucketListLoaded && ${directoryButtons}.length===3`);
    assert.ok(await evaluate(`${directoryButtons}.every(button=>button.disabled)`),'Recent and favorite directories must be disabled while the initial zones load');
   } finally {
    releaseBucketLoad();
   }
   await waitFor(`!ui.loginLoading && !ui.workbenchLoading && ui.bucketListLoaded && ${directoryButtons}.length===3 && ${directoryButtons}.every(button=>!button.disabled)`);
   console.log('Workbench directories: disabled before initial zone response, enabled afterwards');
   await settle();
   await click('.workbench-directory-list--favorites .workbench-directory');
   await waitFor('document.querySelector(".page-content--files .volume") && document.querySelectorAll(".page-content--files .el-table__body-wrapper tbody tr").length===3').catch(async error=>{
    const state = await evaluate(`({menu:ui.currentMenu,bucket:ui.currentBucket,folder:ui.currentFolder,loading:ui.fileLoading,rowCount:ui.fileList.length,text:document.querySelector('#main-content')?.innerText.slice(0,500)})`);
    throw Error('Opening the mock favorite did not render the volume and three rows: '+JSON.stringify({state, errors, requests}),{cause:error});
   });
   assert.equal(await evaluate('document.querySelectorAll(".action-buttons .el-button").length>=6'),true);
  const controls = await evaluate('({button:getComputedStyle(document.querySelector(".file-toolbar-upload")).borderRadius,input:getComputedStyle(document.querySelector(".el-input__wrapper")).borderRadius,secondary:getComputedStyle(document.querySelector(".action-buttons .el-button--success")).backgroundColor})');
  assert.ok(parseFloat(controls.button)>0 && parseFloat(controls.input)>0);
   assert.notEqual(controls.secondary,await evaluate('getComputedStyle(document.querySelector(".file-toolbar-upload")).backgroundColor'));
   await assertToolbar(1440);
   await assertFileColumns('files 1440px, drawer closed');
  const shell=await evaluate('({side:document.querySelector(".side").getBoundingClientRect().toJSON(),header:document.querySelector(".topbar").getBoundingClientRect().toJSON()})');
  assert.equal(shell.side.x,0);assert.equal(shell.side.y,0);assert.equal(shell.side.height,900);assert.ok(Math.abs(shell.header.x-shell.side.right)<=1);
  for(const name of ['View','Download','Share','Edit','Folder','ChatCircle'])assert.equal(await evaluate('!!ElementPlusIconsVue['+JSON.stringify(name)+']'),true,name);
  assert.equal(await evaluate('!!document.querySelector(".file-row-more-trigger svg")'),true,'More operations icon must actually render');
  assert.equal(await evaluate('!!document.querySelector(".message-center-trigger__icon svg")'),true,'Message icon must actually render');
  await cmd('DOM.enable');await cmd('CSS.enable');
  const {root:dom}=await cmd('DOM.getDocument');const {nodeId}=await cmd('DOM.querySelector',{nodeId:dom.nodeId,selector:'.topbar-path strong'});
  console.log('Rendered heading fonts:',JSON.stringify(await cmd('CSS.getPlatformFontsForNode',{nodeId})));
  const flat=await evaluate('(() => {const result={};for(const name of ["message-bubble","message-bubble message-bubble--unread","dialog-panel--sidebar","diagnostics-panel__toolbar","version-item active"]){const node=document.createElement("div");node.className=name;node.style.position="fixed";node.style.left="-10000px";document.body.appendChild(node);result[name]=getComputedStyle(node).backgroundImage;node.remove()}return result})()');
  assert.ok(Object.values(flat).every(value=>value==='none'),'Legacy surfaces must have flat computed backgrounds');
  console.log('Legacy computed surfaces:',JSON.stringify(flat));
   const pressTab=async()=>{await cmd('Input.dispatchKeyEvent',{type:'keyDown',key:'Tab',code:'Tab',windowsVirtualKeyCode:9});await cmd('Input.dispatchKeyEvent',{type:'keyUp',key:'Tab',code:'Tab',windowsVirtualKeyCode:9});};
   await evaluate("(()=>{const c=document.createElement('div');c.id='__focus_probes__';c.style.cssText='position:fixed;left:-10000px;top:0;width:40px;height:40px';c.innerHTML='<button id=\"__probe_start__\" tabindex=\"0\"></button><table class=\"el-date-table\"><tr><td id=\"probe-date\" tabindex=\"0\"></td></tr></table><table class=\"el-month-table\"><tr><td id=\"probe-month\" tabindex=\"0\"></td></tr></table><table class=\"el-year-table\"><tr><td id=\"probe-year\" tabindex=\"0\"></td></tr></table><div id=\"probe-dialog\" class=\"el-dialog\" tabindex=\"0\"></div><div id=\"__probe_negative__\" tabindex=\"-1\"></div>';document.body.appendChild(c);document.getElementById('__probe_start__').focus({preventScroll:true});})()");
   const negative=await evaluate("(()=>{const n=document.getElementById('__probe_negative__');const css=getComputedStyle(n);return {visible:n.matches(':focus-visible'),style:css.outlineStyle,outline:css.outlineWidth}})()");
   assert.equal(negative.visible,false,'Negative probe must not match :focus-visible');
   assert.equal(negative.style,'none','Negative probe must have no outline');
   const focus={};
   for(const [name,id] of [['el-date-table','probe-date'],['el-month-table','probe-month'],['el-year-table','probe-year'],['el-dialog','probe-dialog']]){
     await pressTab();
     const p=await evaluate("(()=>{const n=document.getElementById('"+id+"');const css=getComputedStyle(n);return {active:document.activeElement===n,visible:n.matches(':focus-visible'),outline:css.outlineWidth,style:css.outlineStyle,color:css.outlineColor}})()");
     assert.ok(p.active,name+' must receive focus on Tab');
     assert.ok(p.visible,name+' must match :focus-visible');
     assert.equal(p.style,'solid',name+' must have solid outline');
     assert.ok(parseFloat(p.outline)>0,name+' outline width must be positive: '+p.outline);
     focus[name]=p;
   }
   await evaluate("(()=>{document.getElementById('__focus_probes__')?.remove();})()");
   console.log('Keyboard focus probes:',JSON.stringify(focus),'Negative probe:',JSON.stringify(negative));
   const details = '#file-detail-drawer';
   const listDetail = '.blueprint-file-table .file-detail-trigger[aria-label="查看详情：产品使用手册.pdf"]';
   await click(listDetail);
   await waitFor(visible(node(details)));
   assert.match(await evaluate(`${node(details)}.innerText`),/产品使用手册\.pdf/);
   assert.equal(await evaluate(`${node(listDetail)}.getAttribute('aria-expanded')`),'true');
   await settle();
   const detailAndTransfer = await evaluate(`({drawer:${node(details)}.getBoundingClientRect().toJSON(),transfer:${node('.transfer-center-trigger')}.getBoundingClientRect().toJSON()})`);
   assert.ok(detailAndTransfer.transfer.width>0 && detailAndTransfer.transfer.right<=detailAndTransfer.drawer.left,
    'Desktop transfer control must leave the detail panel unobstructed: '+JSON.stringify(detailAndTransfer));
   await assertFileColumns('files 1440px, drawer open');
   await checkpoint('files-light');
   await pressKey('Escape','Escape',27);
   await waitFor(`!(${visible(node(details))})`);
   assert.equal(await evaluate(`document.activeElement === ${node(listDetail)}`),true,'Closing details restores focus');
   await click('[aria-label="网格视图"]');
   await waitFor('document.querySelectorAll(".file-grid .file-grid-card").length===3');
   const fileSearch='input[aria-label="搜索当前目录"]';
   await type(fileSearch,'产品使用手册');
   await waitFor('document.querySelectorAll(".file-grid .file-grid-card").length===1');
   await click('.file-grid .file-detail-trigger');
   await waitFor(visible(node(details)));
   assert.match(await evaluate(`${node(details)}.innerText`),/产品使用手册\.pdf/);
   await click('.file-detail-close');
   await waitFor(`!(${visible(node(details))})`);
   await click(fileSearch);
   await cmd('Input.dispatchKeyEvent',{type:'keyDown',modifiers:2,key:'a',code:'KeyA',windowsVirtualKeyCode:65});
   await cmd('Input.dispatchKeyEvent',{type:'keyUp',modifiers:2,key:'a',code:'KeyA',windowsVirtualKeyCode:65});
   await pressKey('Backspace','Backspace',8);
   await waitFor('document.querySelectorAll(".file-grid .file-grid-card").length===3');
   await click('[aria-label="列表视图"]');
   await waitFor('document.querySelectorAll(".blueprint-file-table .file-detail-trigger").length===3');
   await toggleTheme('.topbar .theme-toggle-btn','dark');
   const darkBadges=await evaluate(`[...document.querySelectorAll('.blueprint-file-table tbody .file-type-label')].map(el=>{
    const s=getComputedStyle(el);return {name:el.textContent.trim(),foreground:s.color,background:s.backgroundColor,image:s.backgroundImage};
   })`);
   if(darkBadges.length!==3 || !darkBadges.every(({foreground,background,image})=>{
    const bg=luminance(background);
    return bg<.08 && (luminance(foreground)+.05)/(bg+.05)>=4.5 && image==='none';
   })) layoutRegressions.push(`dark badges: ${JSON.stringify(darkBadges)}`);
   await checkpoint('files-dark');

   await click('.file-toolbar-upload');await settle();
  const darkUploadBackground=await evaluate('(()=>{const dialog=Array.from(document.querySelectorAll(".el-dialog")).find(e=>e.offsetHeight>0 && e.textContent.includes("上传文件"));return dialog ? getComputedStyle(dialog).backgroundColor : null})()');
  assert.ok(darkUploadBackground,'Dark upload dialog must be visible');
  assert.notEqual(darkUploadBackground,'rgb(255, 255, 255)','Dark upload dialog must not have a white background');

  await evaluate('ui.showUploadDialog=false');await settle();
  await waitFor('(()=>{const b=document.querySelector(".topbar .theme-toggle-btn")?.getBoundingClientRect();if(!b)return false;const el=document.elementFromPoint(b.left+b.width/2,b.top+b.height/2);return el && !el.closest(".el-overlay")})()');
  await toggleTheme('.topbar .theme-toggle-btn','light');
  await cmd('Emulation.setDeviceMetricsOverride',{width:2560,height:1440,deviceScaleFactor:1,mobile:false});await settle();
  assert.ok(await evaluate('document.querySelector("#main-content .page-content").getBoundingClientRect().width >= 2200'),'File page content must be at least 2200px wide at 2560px');

  await toggleTheme('.topbar .theme-toggle-btn','dark');

  await toggleTheme('.topbar .theme-toggle-btn','light');
  await cmd('Emulation.setDeviceMetricsOverride',{width:1440,height:900,deviceScaleFactor:1,mobile:false});await settle();
  await assertResponsive('files');
   const sampleFolder=path.join(profile,'chooser-fixture','浏览器验收目录');
   fs.mkdirSync(path.join(sampleFolder,'二级','三级'),{recursive:true});
   fs.writeFileSync(path.join(sampleFolder,'根目录.pdf'),'%PDF-1.0 mock');
   fs.writeFileSync(path.join(sampleFolder,'二级','三级','归档.zip'),'mock-only');
   const folderWrites=()=>requests.filter(name=>name==='/api/file/folder'||name.startsWith('/api/transfer/')).length;
   const beforeFolderWrites=folderWrites();
   const chooserOpened=new Promise(resolve=>{resolveFileChooser=resolve;});
   await evaluate(`document.addEventListener('change', ({target})=>{
    if(target.id==='file-folder-picker')window.__smokeDirectoryPaths=[...target.files].map(file=>file.webkitRelativePath);
   },{capture:true,once:true})`);
   await cmd('Page.setInterceptFileChooserDialog',{enabled:true});
   try {
    await click('.file-folder-upload');
    const chooser=await Promise.race([chooserOpened,new Promise((_,reject)=>setTimeout(()=>reject(Error('Directory chooser did not open')),8000).unref())]);
    const {node:picker}=await cmd('DOM.describeNode',{backendNodeId:chooser.backendNodeId});
    assert.equal(picker.nodeName,'INPUT');
    const attributeNames=picker.attributes.filter((_,i)=>i%2===0);
    assert.ok(attributeNames.includes('webkitdirectory'),'The actual native chooser must accept directories');
    await cmd('DOM.setFileInputFiles',{backendNodeId:chooser.backendNodeId,files:[sampleFolder]});
    const confirm=`[...document.querySelectorAll('.el-message-box')].find(el=>el.getClientRects().length&&el.innerText.includes('上传文件夹'))`;
    await waitFor(`(${confirm})?.innerText.includes('浏览器验收目录')`);
    assert.deepEqual((await evaluate('window.__smokeDirectoryPaths')).sort(),['浏览器验收目录/二级/三级/归档.zip','浏览器验收目录/根目录.pdf']);
    assert.match(await evaluate(`(${confirm}).innerText`),/2\s*(个|项)文件/);
    await clickText('.el-message-box button','取消');
    await waitFor(`!(${confirm})`);
    assert.equal(folderWrites(),beforeFolderWrites,'Cancelling directory upload must not write directories or files');
    console.log('Native directory chooser: nested paths preserved; manual cancellation makes no writes');
   } finally {
    resolveFileChooser=undefined;
    await cmd('Page.setInterceptFileChooserDialog',{enabled:false});
   }
   await click('.bucket-select-full input');
   await waitFor('document.querySelector(".bucket-select-popper .el-select-group__title")?.offsetHeight > 0');
   const groupLabels = await evaluate('[...document.querySelectorAll(".bucket-select-popper .el-select-group__title")].map(el=>el.textContent.trim()).sort()');
   assert.deepEqual(groupLabels,['发布归档','团队目录']);
   await clickNode(`[...document.querySelectorAll('.bucket-select-popper .el-select-dropdown__item')].find(option=>option.textContent.includes('只读'))`);
    await waitFor('ui.currentBucket === "zone-readonly" && !ui.fileLoading');
   assert.match(await evaluate('document.querySelector(".drive-context__item").innerText'),/只读/);
   assert.equal(await evaluate('document.querySelector(".file-toolbar-upload").disabled'),true);
   assert.equal(await evaluate(visible(node('.file-folder-upload'))),false,'Read-only zones must hide directory upload');
   assert.equal(await evaluate('ui.fileList.length'),0,'Switching zones must clear stale file rows before loading');
   await selectMenu('workbench');
   await click('.workbench-directory-list--favorites .workbench-directory');
   await waitFor('document.querySelector(".page-content--files .file-name[data-kind=folder]")');
  const originalFolder = state.currentFolder;
  const childFolder = items.find(item => item.isFolder).objectName;
  const waitForDirectory = folder => waitFor(`!ui.fileLoading && ui.currentBucket === ${JSON.stringify(state.currentBucket)} && ui.currentFolder === ${JSON.stringify(folder)}`);
  const backButton = '.nav-buttons button[aria-label="后退"]';
  const forwardButton = '.nav-buttons button[aria-label="前进"]';
  await click('.page-content--files .file-name[data-kind="folder"]');
  await waitForDirectory(childFolder);
  await waitFor('!document.querySelector(".page-content--files .file-name")');
  assert.equal(await evaluate('ui.canGoBack'), true, '进入首个子目录后应可后退');
  await click(backButton);
  await waitForDirectory(originalFolder);
  assert.equal(await evaluate('ui.canGoForward'), true, '返回原目录后应可前进');
  await click(forwardButton);
  await waitForDirectory(childFolder);
  await click(backButton);
  await waitForDirectory(originalFolder);
  await waitFor('document.querySelectorAll(".el-table__body-wrapper tbody tr").length===3');
   const selectTrash=()=>selectMenu('trash');
   await selectTrash();
   await waitFor('document.querySelector(".page-content--trash")?.innerText.includes("storage.type=local")').catch(async error=>{
     const state=await evaluate('({menu:ui.currentMenu,loggedIn:ui.isLoggedIn,accessible:ui.currentMenuAccessible,trash:ui.trash?.state,text:document.querySelector(".page-content--trash")?.innerText})');
     throw new Error('MinIO trash panel not ready: '+JSON.stringify({state,requests:requests.filter(path=>path.includes('/trash/'))}),{cause:error});
    });
   assert.ok(!requests.includes('/api/trash/list'),'MinIO must not request a local trash list');
   assert.equal(await evaluate('[...document.querySelectorAll(".page-content--trash button:not(:disabled)")].some(button=>/还原|彻底删除|清空/.test(button.textContent))'),false);

   trashSupported=true;
   await selectMenu('files');
   await selectTrash();
   const trashPanel='.page-content--trash';
   await waitFor(`document.querySelector("${trashPanel}")?.innerText.includes("待还原资料.pdf")`);

   await toggleTheme('.topbar .theme-toggle-btn','dark');

   await toggleTheme('.topbar .theme-toggle-btn','light');
   await assertResponsive('trash-local');
   await cmd('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:1,mobile:false});
   await evaluate(`ui.trash.state.bucket=${JSON.stringify(trashRow.bucketName)}; ui.trash.search()`);
   await settle();
   const trashWidth=await evaluate('(()=>{const el=document.querySelector(".main-content");return {scroll:el.scrollWidth,client:el.clientWidth}})()');
   assert.ok(trashWidth.scroll<=trashWidth.client+1,'Long trash bucket name overflows the main column: '+JSON.stringify(trashWidth));
   await cmd('Emulation.setDeviceMetricsOverride',{width:1440,height:900,deviceScaleFactor:1,mobile:false});
   await settle();

   await clickText(trashPanel+' button','彻底删除');
   await waitFor('[...document.querySelectorAll(".el-dialog")].some(dialog=>dialog.offsetHeight>0 && dialog.textContent.includes("确认彻底删除"))');
   await clickText('.el-dialog button','取消');
   await waitFor('!ui.trash.state.confirmation');
   assert.ok(!requests.includes('/api/trash/purge'),'Cancelling permanent deletion must not issue a request');
   await clickText(trashPanel+' button','还原');
   await waitFor('[...document.querySelectorAll(".el-dialog")].some(dialog=>dialog.offsetHeight>0 && dialog.textContent.includes("重命名还原"))');
   await clickText('.el-dialog button','重命名还原');
   await waitFor(`!document.querySelector("${trashPanel}")?.innerText.includes("待还原资料.pdf")`);
   assert.deepEqual(trashPolicies,[{ids:[trashRow.id],conflictPolicy:'ASK'},{ids:[trashRow.id],conflictPolicy:'RENAME'}]);
   await evaluate('ui.loadInbox()');await settle();
   for(const menu of ['workbench','buckets','shares','audit-logs','users','roles','config']){
   await selectMenu(menu);await settle();
   assert.equal(await evaluate('document.querySelector("#main-content .page-content").getBoundingClientRect().width>0'),true,menu);
   if(menu==='audit-logs'){
      const auditRows = `[...document.querySelectorAll('.page-content--audit .el-table__body tbody tr')]`;
      await waitFor(`${auditRows}.length===1 && ${auditRows}[0].textContent.includes('交付清单.xlsx')`);
      assert.match(await evaluate(`${auditRows}[0].innerText`),/editor[\s\S]+成功/);
      assert.deepEqual(await evaluate(`[...document.querySelectorAll('.page-content--audit .business-metrics dd')].map(el=>el.innerText)`),['1','1','0']);
     }
     if(menu==='workbench'){
     await waitFor('document.querySelector(".workbench-directory") && document.querySelector(".workbench-reminder")');
     assert.equal(await evaluate('document.querySelectorAll(".page-content--workbench .workspace-overview__kpi").length'),4);
      assert.ok(workbenchShareCountRequests.some(query=>query.page==='1'&&query.size==='4'&&query.validOnly==='true'));
      await waitFor('document.querySelector(".workbench-own-shares li")?.innerText.includes("产品使用手册.pdf")');
      await checkpoint('workbench-light');
      const sections=await evaluate('({dirs:document.querySelector(".workbench-directories").getBoundingClientRect().toJSON(), reminders:document.querySelector(".workbench-reminders").getBoundingClientRect().toJSON()})');
     assert.ok(sections.reminders.left>=sections.dirs.right && Math.abs(sections.reminders.top-sections.dirs.top)<=1,'Workbench reminders must occupy the right column '+JSON.stringify(sections));
    }
    if(menu==='buckets'){
     const bucketPage='.page-content--buckets';
     await waitFor(`document.querySelector('${bucketPage}')?.innerText.includes('发布交付归档')`);
     assert.equal(await evaluate('document.querySelectorAll(".page-content--buckets .workspace-overview__kpi").length'),4);
      const statsTime=await evaluate(`(() => {
       const cell=document.querySelector('.bucket-stats-card tbody tr')?.cells[5]?.firstElementChild;
       if(!cell)return null;
       const range=document.createRange();range.selectNodeContents(cell);
       const box=cell.getBoundingClientRect(),text=range.getBoundingClientRect(),style=getComputedStyle(cell);
       return {text:cell.textContent.trim(),wrap:style.whiteSpace,lines:range.getClientRects().length,
        fits:text.right<=box.right-parseFloat(style.paddingRight)+1};
      })()`);
      if(!statsTime || statsTime.text!=='2026-11-16 10:45:00' || statsTime.wrap!=='nowrap' ||
       statsTime.lines!==1 || !statsTime.fits)layoutRegressions.push(`zone stats time: ${JSON.stringify(statsTime)}`);
      await checkpoint('zones-light');
      const bucketRows = `[...document.querySelectorAll('${bucketPage} tbody tr')]`;
      await clickText('.bucket-filter-chip','只读');
      await waitFor(`${bucketRows}.length===1`);
      assert.match(await evaluate(`${bucketRows}[0].innerText`),/只读/);
      await clickText('.bucket-filter-chip','全部');
      await waitFor(`${bucketRows}.length===3`);
      const bucketText=await evaluate(`document.querySelector('${bucketPage}').innerText`);
     assert.match(bucketText,/数据源配置与文件区增删已收敛至服务主机配套管理客户端 \/ Agent 控制台/);
     assert.doesNotMatch(bucketText,/新建文件区|解除纳管|物理名称/);
     assert.equal(await evaluate('[...document.querySelectorAll(".side-link")].some(item=>item.textContent.includes("数据源管理"))'),false);
     assert.equal(await evaluate('ui.canAccessMenu("datasources")'),false);
     await click('.zone-datasource-filter input');
     await waitFor('[...document.querySelectorAll(".el-select-dropdown__item")].some(item=>item.offsetHeight && item.textContent.trim()==="发布归档")');
     await clickText('.el-select-dropdown__item','发布归档');
     const visibleSources=`[...document.querySelectorAll('${bucketPage} tbody tr')].map(row=>row.cells[1]?.innerText)`;
     await waitFor(`${visibleSources}.length===2`);
     assert.ok((await evaluate(visibleSources)).every(source=>source.includes('发布归档')));
     await evaluate('ui.zoneDatasourceFilter=null');
     await waitFor(`${visibleSources}.length===3`);
     await clickText(bucketPage+' button','刷新统计');
     await waitFor(`[...document.querySelectorAll('${bucketPage} tbody tr')].some(row=>row.innerText.includes('发布交付归档') && row.cells[3].innerText.trim()==='129')`);
     assert.ok(requests.includes('/api/file/buckets/stats/refresh'));
    }

    if(menu==='workbench'){
     await toggleTheme('.topbar .theme-toggle-btn','dark');

     await toggleTheme('.topbar .theme-toggle-btn','light');
     await cmd('Emulation.setDeviceMetricsOverride',{width:2560,height:1440,deviceScaleFactor:1,mobile:false});await settle();

     await cmd('Emulation.setDeviceMetricsOverride',{width:1440,height:900,deviceScaleFactor:1,mobile:false});await settle();
    }
    await assertResponsive(menu);
  }
  await selectMenu('files');
   await waitFor('document.querySelectorAll(".blueprint-file-table .file-detail-trigger").length===3');
  await click('.file-toolbar-upload');await settle();
  await waitFor('Array.from(document.querySelectorAll(".el-dialog")).some(e=>e.offsetHeight>0 && e.textContent.includes("上传文件"))');
  assert.equal(await evaluate('document.querySelectorAll(".upload-rename-toolbar .el-input").length===0'),true);
  await evaluate('ui.pendingUploadFiles=[{id:"test",name:"交付清单.xlsx",targetName:"交付清单.xlsx",size:120000}]');await settle();
  await waitFor('ui.fileConfig.uploadDialogMode === "MANUAL" && document.querySelectorAll(".upload-rename-toolbar .el-input").length===4');

  await evaluate('ui.showUploadDialog=false; ui.showShareDialog=true; ui.shareForm.targetType="LINK"');await settle();
  assert.equal(await evaluate('Array.from(document.querySelectorAll(".el-dialog")).some(e=>e.offsetHeight>0 && e.textContent.includes("提取码"))'),true);

   await evaluate('ui.shareForm.targetType="USER"');await settle();
  assert.equal(await evaluate('Array.from(document.querySelectorAll(".el-dialog")).some(e=>e.offsetHeight>0 && e.textContent.includes("接收用户"))'),true);

   await evaluate('ui.showShareDialog=false; ui.downloadCenterVisible=true; ui.downloadCenterMinimized=false; ui.downloadTasks=[{id:"test",name:"交付素材.zip",type:"single-file",status:"running",progress:68,downloadedBytes:280000,totalBytes:412000,step:"正在下载"}]');await settle();
  assert.equal(await evaluate('document.querySelector(".download-task-center__dialog").offsetWidth>0'),true);
  assert.equal(await evaluate('!!document.querySelector(".download-task-center__action[title=暂停下载]")'),true);
  assert.equal(await evaluate('!!document.querySelector(".download-task-center__action[title=取消下载]")'),true);

  await evaluate(`Object.assign(ui, {
    downloadCenterVisible: false,
    transferUploadTasks: [{id:'smoke-upload',name:'交付素材分片.zip',status:'running',progress:50,uploadedBytes:33554432,totalBytes:67108864,completedParts:2,totalParts:4,step:'正在上传'}],
    downloadTasks: [{id:'smoke-download',name:'产品使用手册.pdf',type:'single-file',status:'running',progress:50,downloadedBytes:4404019,totalBytes:8808038,step:'正在下载'}]
  })`);await settle();
  const transferTrigger='.transfer-center-trigger';
  const triggers=await evaluate(`(() => {
    const probe=selector=>{
      const el=document.querySelector(selector);
      return el && {rect:el.getBoundingClientRect().toJSON(),visibility:getComputedStyle(el).visibility};
    };
    return {transfer:probe('${transferTrigger}'),message:probe('.message-center-trigger')};
  })()`);
  for(const [name,trigger] of Object.entries(triggers)){
    assert.ok(trigger?.rect.width>0 && trigger.rect.height>0 && trigger.visibility==='visible',name+' trigger must be visible');
  }
  const {transfer:{rect:transfer},message:{rect:message}}=triggers;
  assert.ok(transfer.right<=message.left || message.right<=transfer.left || transfer.bottom<=message.top || message.bottom<=transfer.top,'Transfer and message triggers must not overlap');
  await click(transferTrigger);await settle();
  for(const theme of ['light','dark']){
    if(theme==='dark')await toggleTheme('.topbar .theme-toggle-btn','dark');
    const panel=await evaluate(`(() => {
      const el=document.querySelector('.transfer-center-panel');
      const content=el.querySelector('.transfer-center-content');
      const rect=el.getBoundingClientRect();
      return {width:rect.width,left:rect.left,right:rect.right,viewport:innerWidth,
        overflow:el.scrollWidth>el.clientWidth || content.scrollWidth>content.clientWidth,
        directions:[...el.querySelectorAll('.transfer-center-direction')].map(node=>node.textContent.trim()),
        text:el.innerText};
    })()`);
    assert.ok(panel.width>0 && panel.left>=0 && panel.right<=panel.viewport && !panel.overflow,'Transfer panel must fit without horizontal overflow in '+theme+' theme');
    assert.deepEqual(panel.directions,['上传','下载']);
    assert.match(panel.text,/分片 2\/4/);

  }
  await toggleTheme('.topbar .theme-toggle-btn','light');
  await click(transferTrigger);
  await evaluate('ui.transferUploadTasks=[]; ui.downloadTasks=[]');await settle();
  assert.equal(await evaluate('document.querySelector(".transfer-center-panel").offsetWidth'),0,'Transfer panel must be closed before mobile checks');
  await cmd('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:1,mobile:false});await settle();
  await checkpoint('mobile-390');
   const dock=await evaluate(`(()=>{const box=selector=>document.querySelector(selector).getBoundingClientRect().toJSON();return {message:box('.message-center-trigger'),transfer:box('.transfer-center-trigger'),main:box('#main-content')};})()`);
   assert.ok(dock.message.width>0&&dock.transfer.width>0&&dock.message.left>=0&&dock.transfer.right<=390
    && dock.message.right<dock.transfer.left && Math.abs(dock.message.bottom-dock.transfer.bottom)<=1
    && dock.main.bottom<=Math.min(dock.message.top,dock.transfer.top),
   'Mobile dock must place both controls below the scrollport without covering file rows: '+JSON.stringify(dock));
  const primary=await evaluate('document.querySelector(".file-toolbar-upload").getBoundingClientRect().toJSON()');assert.ok(primary.bottom<=844,'Primary upload action must be visible');

   const more='.file-toolbar-more > summary';
   await click(more);await waitFor('document.querySelector(".file-toolbar-more[open]")');await settle();
   const visibleTools=await evaluate('[...document.querySelectorAll("#file-toolbar-overflow button")].filter(e=>e.getBoundingClientRect().width>0).map(e=>e.textContent.trim())');
   for(const name of ['新建','分享','下载','移动','复制','删除'])assert.ok(visibleTools.includes(name), 'Mobile menu lacks '+name+' '+JSON.stringify(visibleTools));
   assert.ok(visibleTools.some(name=>name==='收藏目录'||name==='已收藏'),JSON.stringify(visibleTools));

   await cmd('Input.dispatchKeyEvent',{type:'keyDown',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});await cmd('Input.dispatchKeyEvent',{type:'keyUp',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});
   await waitFor('!document.querySelector(".file-toolbar-more[open]")');
   assert.equal(await evaluate('document.activeElement.matches(".file-toolbar-more > summary")'),true);
   await click(more);await waitFor('document.querySelector(".file-toolbar-more[open]")');
   await evaluate('document.querySelector(".workspace-nav-toggle").focus()');
   await waitFor('!document.querySelector(".file-toolbar-more[open]")');
   assert.equal(await evaluate('document.activeElement.matches(".workspace-nav-toggle")'),true,'Moving focus out must close the toolbar without taking focus back');
   await click('.path-edit-hotspot');await waitFor('document.activeElement.matches(".path-edit-input-native")');
   await cmd('Input.dispatchKeyEvent',{type:'keyDown',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});await cmd('Input.dispatchKeyEvent',{type:'keyUp',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});await waitFor('!document.querySelector(".path-edit-input-native")');
   console.log('Mobile file toolbar: hidden actions, expanded state, Escape, and address focus verified');
  assert.equal(await evaluate('document.querySelector(".page-content--files .el-table .el-scrollbar__wrap").scrollLeft'),0,'Mobile row actions must not require table scroll');
   const rowReach=await evaluate('document.querySelector(".page-content--files .file-row-more-trigger").getBoundingClientRect().toJSON()');
   assert.ok(rowReach.x>=0 && rowReach.right<=390 && rowReach.bottom<=844,JSON.stringify(rowReach));
   await click('.page-content--files .file-row-more-trigger');await settle();
   const rowMenu='Array.from(document.querySelectorAll(".el-dropdown__popper")).some(e=>e.offsetHeight>0 && e.textContent.includes("移动"))';
   assert.equal(await evaluate(rowMenu),true,'Mobile row menu must be reachable without horizontal scrolling');
   const rowEscape=async()=>{await cmd('Input.dispatchKeyEvent',{type:'keyDown',key:'ArrowDown',code:'ArrowDown',windowsVirtualKeyCode:40});await cmd('Input.dispatchKeyEvent',{type:'keyUp',key:'ArrowDown',code:'ArrowDown',windowsVirtualKeyCode:40});await settle();await cmd('Input.dispatchKeyEvent',{type:'keyDown',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});await cmd('Input.dispatchKeyEvent',{type:'keyUp',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});await settle();await waitFor('!('+rowMenu+')')};
   await rowEscape();await evaluate('document.querySelector(".page-content--files .file-row-more-trigger").focus()');
   assert.equal(await evaluate('document.activeElement.classList.contains("file-row-more-trigger")'),true);
   await cmd('Input.dispatchKeyEvent',{type:'keyDown',key:'Enter',code:'Enter',windowsVirtualKeyCode:13});await cmd('Input.dispatchKeyEvent',{type:'keyUp',key:'Enter',code:'Enter',windowsVirtualKeyCode:13});await settle();
   await waitFor(rowMenu);assert.equal(await evaluate(rowMenu),true,'Row menu must support keyboard Enter');await rowEscape();
   await click('.blueprint-file-table tbody tr:nth-child(2) .file-row-more-trigger');
   await waitFor(rowMenu);await rowEscape();
   await evaluate('document.querySelector(".page-content--files .el-table .el-scrollbar__wrap").scrollLeft=0');await settle();
   console.log('Mobile row operations: no horizontal scroll, click and keyboard Enter/Escape passed',rowReach);
   await click('.workspace-nav-toggle');await waitFor('ui.navigationOpen && document.querySelector(".side").getBoundingClientRect().left===0');
  await waitFor('document.activeElement?.classList.contains("workspace-nav-close")').catch(async error=>{
    const focus=await evaluate(`(()=>{const trigger=${node('.workspace-nav-close')};return {active:document.activeElement?.outerHTML.slice(0,220),button:trigger?.outerHTML.slice(0,250),rect:trigger?.getBoundingClientRect().toJSON(),display:getComputedStyle(trigger).display,visibility:getComputedStyle(trigger).visibility,inert:trigger.closest('[inert]')?.className}})()`);
    throw Error('Mobile navigation did not focus its close button: '+JSON.stringify(focus),{cause:error});
   });
  assert.equal(await evaluate('document.activeElement.classList.contains("workspace-nav-close")'),true);

  await cmd('Input.dispatchKeyEvent',{type:'keyDown',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});await cmd('Input.dispatchKeyEvent',{type:'keyUp',key:'Escape',code:'Escape',windowsVirtualKeyCode:27});await settle();
  assert.equal(await evaluate('ui.navigationOpen'),false);assert.equal(await evaluate('document.activeElement.classList.contains("workspace-nav-toggle")'),true);
  await click('.workspace-nav-toggle');await settle();
   await click('.side-account[aria-label="账户菜单"]');
   await clickText('.el-dropdown-menu__item','个人设置 / 修改密码');
   const profileDialog=`[...document.querySelectorAll('.el-dialog')].find(el=>el.getClientRects().length && el.textContent.includes('个人信息'))`;
   await waitFor(`!ui.navigationOpen && !!(${profileDialog})`);
   assert.equal(await evaluate(`${node('.workspace-nav-toggle')}.getAttribute('aria-expanded')`),'false');
   await clickNode(`(${profileDialog})?.querySelector('.el-dialog__headerbtn')`);
   await waitFor(`!(${profileDialog})`);
   await click('.workspace-nav-toggle');await settle();await selectMenu('files');await waitFor('!ui.navigationOpen && !ui.fileLoading');
  await click('.file-toolbar-upload');await settle();
  const upload=await evaluate('Array.from(document.querySelectorAll(".el-dialog")).filter(e=>e.offsetHeight>0).map(e=>({width:e.getBoundingClientRect().width,height:e.getBoundingClientRect().height}))');
  assert.ok(upload.every(d=>d.width<=390 && d.height<=844),'Upload dialog does not fit');
  await evaluate('ui.showUploadDialog=false; ui.permissionInfo={superAdmin:false,menuPermissions:["MENU_FILES"],apiPermissions:["API_FILE_BROWSE"],bucketPermissions:[{bucketName:"team-documents",actions:["READ"]}]}');await settle();
  assert.equal(await evaluate('!!document.querySelector(".file-toolbar-upload")'),false);
   await click('.file-toolbar-more > summary');await waitFor('document.querySelector(".file-toolbar-more[open]")');
   const restricted=await evaluate('[...document.querySelectorAll("#file-toolbar-overflow button")].filter(e=>e.getBoundingClientRect().width>0).map(e=>e.textContent.trim())');
   assert.ok(restricted.every(name=>!['上传','新建','分享','下载','移动','复制','删除'].includes(name)),JSON.stringify(restricted));
  await navigate('share.html?shareCode=visual-test');await waitFor('document.querySelectorAll("#itemList .item").length===3');
  const publicMobile=await dimensions();console.log('Mobile public share layout:',publicMobile);assert.ok(publicMobile.document<=390,'Public share overflows');
  assert.doesNotMatch(await evaluate('getComputedStyle(document.body).backgroundImage'),/ground\.svg/,'Public share must not use ground.svg');

  await cmd('Emulation.setDeviceMetricsOverride',{width:1280,height:860,deviceScaleFactor:1,mobile:false});await settle();
  assert.match(await evaluate('getComputedStyle(document.querySelector(".workspace-share")).backgroundImage'),/workspace-bg-light\.jpg/,'Light public share background');

  await toggleTheme('#shareThemeToggle','dark');
  assert.match(await evaluate('getComputedStyle(document.querySelector(".workspace-share")).backgroundImage'),/workspace-bg-dark\.jpg/,'Dark public share background');
  const publicDark=await dimensions();
  assert.ok(publicDark.document<=publicDark.viewport && publicDark.body<=publicDark.viewport,'Dark public share overflows');

  await toggleTheme('#shareThemeToggle','light');
  await cmd('Emulation.setDeviceMetricsOverride',{width:2560,height:1440,deviceScaleFactor:1,mobile:false});await settle();
  const public4k=await dimensions();
  assert.ok(public4k.document<=public4k.viewport && public4k.body<=public4k.viewport,'4K public share overflows');

  await cmd('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:1,mobile:false});await settle();
  for(const variant of ['password','empty','expired']){
    shareVariant=variant;await navigate('share.html?shareCode=visual-'+variant);
    await waitFor(variant==='password'?'!document.querySelector("#verifyBlock").classList.contains("hidden")':variant==='empty'?'!document.querySelector("#emptyState").classList.contains("hidden")':'document.querySelector("#error").textContent.includes("分享已过期")');
    await settle();
   }
   assert.deepEqual(retiredStorageRequests,[]);
   assert.deepEqual([...staticNotFound],[]);
   assert.equal(errors.length,0,JSON.stringify(errors));
  assert.deepEqual(layoutRegressions,[],layoutRegressions.join('\n'));
  console.log('PASS: 2.0 real login, shell, file list/grid/search/details, workbench, zones, grouped/read-only protection, storage handoff, manual upload/rename, LINK/USER share, transfers, local/MinIO trash with cancel/restore, management pages with paged audit data, restricted permissions, local fonts, mobile navigation/account/Escape/focus, /fm context path, public share');
  await send('Browser.close');
 } finally {
  releaseBucketLoad();
   clearTimeout(timer);if(socket)socket.close();
  if(browser.exitCode===null)await new Promise(resolve=>{browser.once('exit',resolve);browser.kill();});
  for(const socket of messageSockets)socket.destroy();
   await new Promise(resolve=>server.close(resolve));
  try{fs.rmSync(profile,{recursive:true,force:true,maxRetries:3,retryDelay:100});}catch{}
 }
}

module.exports = run;
if (require.main === module) run().catch(error => { console.error(error.stack); process.exitCode=1; });
