'use strict';

// 这是本机页面会话证明，不是远端 Agent 令牌；仅当前标签页的同源会话可读。
const sessionProof = (() => {
  const proof = new URLSearchParams(location.hash.slice(1)).get('session');
  if (proof !== null) history.replaceState(history.state, '', location.pathname + location.search);
  try {
    if (proof !== null) sessionStorage.setItem('fmctl-session', proof);
    return proof ?? sessionStorage.getItem('fmctl-session') ?? '';
  } catch { return proof ?? ''; }
})();

const $ = id => document.getElementById(id);
const root = document.documentElement;
const state = {
  profiles: [], active: '', csrf: '', initialized: false, phase: 'idle', epoch: 0,
  tab: 'datasources', expanded: new Set(), profileStates: new Map(),
  info: null, health: null, sources: [], zones: [], overview: null, replicaCounts: new Map(),
  datasource: '', zone: '', replicaZone: '', filter: '', pinError: null, error: '', readErrors: {}, props: true,
  sort: {datasources: null, zones: null, replicas: null}
};
const tabInfo = {
  datasources: ['数据源管理', 'database'], zones: ['文件区管理', 'folder'], replicas: ['副本与容灾', 'shield']
};
const typeLabels = {FS: '文件系统', LOCAL_ENCRYPTED: '本地加密存储', MINIO: 'MinIO', REMOTE_AGENT: '远程 Agent'};
const array = value => Array.isArray(value) ? value : [];
const profile = () => state.profiles.find(p => p.name === state.active);
const source = () => state.sources.find(s => s.id === state.datasource);
const zone = () => state.zones.find(z => z.zoneId === state.zone);
const replicaZone = () => state.zones.find(z => z.zoneId === state.replicaZone) || state.zones[0];
const replicationZone = () => state.tab === 'replicas' ? replicaZone() : zone();
const writable = () => state.phase === 'connected' && state.info?.mainServerOnline !== false;
const status = (message) => text($('status-message'), message);
const count = n => Number.isFinite(n) ? new Intl.NumberFormat('zh-CN').format(n) : '—';
const time = value => {
  if (!value) return '—';
  const date = new Date(value);
  return Number.isNaN(date.valueOf()) ? String(value) : date.toLocaleString('zh-CN', {hour12:false});
};
function bytes(n) {
  if (!Number.isFinite(n) || n < 0) return '—';
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB', 'EiB'];
  let i = 0;
  while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
  return `${n.toLocaleString('zh-CN', {maximumFractionDigits: 1})} ${units[i]}`;
}
function text(element, value) {
  element.textContent = value ?? '';
  element.title = element.textContent;
  return element;
}
function element(tag, className, value) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (value != null) node.textContent = value;
  return node;
}
function icon(name) {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  const use = document.createElementNS(ns, 'use');
  const tones = {add:'green', check:'green', remove:'red', database:'teal', shield:'teal', folder:'amber', disconnect:'amber'};
  svg.setAttribute('class', `icon${tones[name] ? ` tone-${tones[name]}` : ''}`);
  svg.setAttribute('aria-hidden', 'true');
  use.setAttribute('href', `icons.svg#${name}`);
  svg.append(use);
  return svg;
}
function button(label, glyph, handler, disabled = false, cls = '') {
  const node = element('button', cls);
  node.type = 'button';
  node.disabled = disabled;
  if (glyph) node.append(icon(glyph));
  node.append(document.createTextNode(label));
  if (handler) node.addEventListener('click', handler);
  return node;
}
function selectOptions(control, values, selected) {
  control.replaceChildren(...values.map(([value, label]) => {
    const option = element('option', '', label);
    option.value = value;
    return option;
  }));
  if (values.some(([value]) => value === selected)) control.value = selected;
  return control;
}
function dot(tone) { return element('i', `dot ${tone || ''}`); }
function withDot(label, tone) {
  const node = element('span');
  node.append(dot(tone), label);
  node.title = label;
  return node;
}
function formatPin(value) {
  if (!value) return '';
  const pin = String(value).replaceAll(':', '').toUpperCase();
  return /^[A-F0-9]{64}$/.test(pin) ? pin.match(/../g).join(':') : String(value);
}
function message(error) { return error?.message || '请求失败，请检查控制台和 Agent 连接。'; }
function isPin(error) { return ['pin_required','pin_mismatch'].includes(error?.code); }
function pinMessage(error) {
  return error.code === 'pin_mismatch' ? '对端 TLS 指纹已变化，连接已阻止。请通过可信渠道核对新指纹，再决定是否显式信任。' : '首次连接需要显式信任 TLS 指纹。请先通过可信渠道独立核对。';
}
async function request(route, payload) {
  const headers = {'X-FMCTL-Session':sessionProof};
  const opts = {headers, cache:'no-store'};
  if (payload !== undefined) {
    Object.assign(headers, {'Content-Type':'application/json', 'X-FMCTL-CSRF':state.csrf});
    Object.assign(opts, {method:'POST', body:JSON.stringify(payload)});
  }
  let response;
  try { response = await fetch(`/local-api/${route}`, opts); }
  catch { throw Object.assign(new Error('无法连接本机控制台。'), {code:'network'}); }
  const body = await response.json().catch(() => null);
  if (!response.ok || body === null) {
    const error = new Error(body?.code === 'profile_changed' ? '档案已被修改或替换。请刷新档案并重新核对目标；不要直接重试写入。' : body?.message || body?.error || `控制台请求失败（HTTP ${response.status}）。`);
    Object.assign(error, {code:body?.code, actual:body?.actual, expected:body?.expected, status:response.status});
    throw error;
  }
  return body;
}
async function call(op, params = {}) {
  const target = profile(), epoch = state.epoch;
  if (!target) throw new Error('未选择主机档案。');
  try {
    const result = await request('call', {profile:target.name, revision:target.revision, op, params});
    if (epoch !== state.epoch || target !== profile()) throw new Error('节点连接已变更，已忽略旧请求结果。');
    return result;
  } catch (error) {
    if (epoch === state.epoch && target === profile() && isPin(error)) blockedByPin(error);
    throw error;
  }
}
function closeDialogs() {
  for (const id of ['submodal','modal']) if ($(id).open) $(id).close();
}
function acceptProfiles(data, prefer) {
  state.profiles = array(data.profiles);
  state.csrf = data.csrf;
  state.active = [prefer, data.selected, state.profiles[0]?.name].find(name => state.profiles.some(p => p.name === name)) || '';
  if (state.active) state.expanded.add(state.active);
}
const cleartextLabel = '明文 HTTP（无 TLS）';
const cleartextHint = `${cleartextLabel}：仅限隔离可信内网，令牌和数据会以明文传输。`;
const isCleartext = value => /^http:\/\//i.test((value || '').trim());
async function changeProfile(action, data, prefer = state.active) {
  const payload = ['add','edit'].includes(action) ? data : {name:data.name, revision:data.revision, pin:data.pin};
  const response = await request('profile', {action, ...payload});
  acceptProfiles(response, prefer);
}
async function reloadProfiles() {
  const old = profile();
  const epoch = ++state.epoch;
  closeDialogs(); state.phase = 'loading'; render(); status('正在刷新主机档案…');
  try {
    const snapshot = await request('profiles');
    if (epoch !== state.epoch) return;
    acceptProfiles(snapshot, old?.name);
    if (old?.name !== profile()?.name || old?.revision !== profile()?.revision) {
      Object.assign(state, {datasource:'',zone:'',replicaZone:'',filter:''}); clearData();
    }
    state.initialized = true;
    if (!profile()) Object.assign(state, {phase:'idle', pinError:null, error:''});
    await connect();
  } catch (error) {
    if (epoch !== state.epoch) return;
    state.phase = 'error'; state.error = `无法读取主机档案：${message(error)}`;
    clearData(); render(); status(state.error);
  }
}
function clearData() {
  Object.assign(state, {info:null, health:null, sources:[], zones:[], overview:null, replicaCounts:new Map(), readErrors:{}});
}
function blockedByPin(error) {
  state.epoch++; closeDialogs();
  state.phase = 'pin'; state.pinError = error; state.error = pinMessage(error);
  state.profileStates.set(state.active, 'pin');
  clearData(); render(); status(state.error);
}
function disconnect() {
  closeDialogs(); state.epoch++;
  state.profileStates.set(state.active, 'idle');
  state.phase = 'idle'; state.pinError = null; state.error = '';
  clearData(); render(); status('已断开连接');
}
async function connect() {
  const target = profile();
  if (!target) { render(); status('请新增主机档案。'); return; }
  closeDialogs();
  const epoch = ++state.epoch;
  Object.assign(state, {phase:'loading', pinError:null, error:'', readErrors:{}});
  state.profileStates.set(target.name, 'loading');
  render(); status(`正在连接 ${target.name}…`);
  const invoke = (op, params = {}) => request('call', {profile:target.name, revision:target.revision, op, params});
  try {
    await invoke('ping');
    if (epoch !== state.epoch) return;
    const refs = [['info','info'], ['health','health'], ['sources','datasource.list'], ['zones','zone.list'], ['overview','replica.overview']];
    const results = await Promise.allSettled(refs.map(([, op]) => invoke(op)));
    if (epoch !== state.epoch) return;
    const pin = results.find(r => r.status === 'rejected' && isPin(r.reason));
    if (pin) throw pin.reason;
    clearData();
    refs.forEach(([key], index) => {
      const result = results[index];
      if (result.status === 'fulfilled') state[key] = key === 'sources' || key === 'zones' ? array(result.value) : result.value;
      else state.readErrors[key] = message(result.reason);
    });
    state.phase = 'connected'; state.profileStates.set(target.name, 'connected');
    if (state.info?.mainServerOnline === false) state.error = '已连接 Agent，但主服务未在线，存储管理暂不可用。';
    if (!source()) state.datasource = state.sources[0]?.id || '';
    fixZone(); render();
    const errors = Object.keys(state.readErrors).length;
    status(errors ? `已连接 ${target.name}；${errors} 项数据未能加载。` : '就绪');
    if (state.tab === 'replicas') void loadReplicaCounts();
  } catch (error) {
    if (epoch !== state.epoch) return;
    if (isPin(error)) { blockedByPin(error); return; }
    clearData(); state.phase = 'error'; state.profileStates.set(target.name, 'error');
    state.error = `无法连接 ${target.name}：${message(error)}`;
    render(); status(state.error);
  }
}
function fixZone() {
  if (state.filter && !state.sources.some(s => s.id === state.filter)) state.filter = '';
  if (!zone() || (state.filter && zone().datasourceId !== state.filter)) state.zone = state.zones.find(z => !state.filter || z.datasourceId === state.filter)?.zoneId || '';
}
function selectHost(name, tab) {
  if (state.active === name) { if (tab) selectTab(tab); return; }
  state.profileStates.set(state.active, 'idle');
  Object.assign(state, {active:name, datasource:'', zone:'', replicaZone:'', filter:''});
  if (tab) state.tab = tab;
  state.expanded.add(name);
  clearData(); void connect();
}
function selectTab(tab, focus = false) {
  state.tab = tab;
  render();
  if (focus) $(`tab-${tab}`).focus();
  if (tab === 'replicas') void loadReplicaCounts();
}
async function loadReplicaCounts() {
  if (!writable() || !state.zones.length) return;
  const epoch = state.epoch;
  const queue = state.zones.filter(z => !state.replicaCounts.has(z.zoneId)).map(z => z.zoneId);
  const workers = Array.from({length: Math.min(4, queue.length)}, async () => {
    while (queue.length && epoch === state.epoch && writable() && state.tab === 'replicas') {
      const zoneId = queue.shift();
      if (state.replicaCounts.has(zoneId)) continue;
      state.replicaCounts.set(zoneId, '…');
      try {
        const items = array(await call('replica.list', {zoneId}));
        if (epoch === state.epoch && writable()) state.replicaCounts.set(zoneId, items.length);
      } catch {
        if (epoch === state.epoch && writable()) state.replicaCounts.set(zoneId, '读取失败');
      }
    }
  });
  await Promise.all(workers);
  if (epoch === state.epoch && writable()) renderGrids();
}
const mode = () => state.info?.controlMode === 'online' ? '在线热同步' : state.info?.controlMode === 'offline' ? '主服务离线' : '—';
const phases = {idle:'未连接', loading:'连接中', connected:'已连接', error:'连接失败', pin:'待核对指纹'};
const phaseTone = phase => ({connected:'on', loading:'warn-dot', pin:'warn-dot', error:'error-dot'})[phase];
const actionInfo = {
  connect:['连接','connect',connect,() => !profile() || state.phase === 'loading' || state.phase === 'connected'],
  disconnect:['断开','disconnect',disconnect,() => !['connected','loading'].includes(state.phase)],
  refresh:['刷新全部','refresh',reloadProfiles,() => state.phase === 'loading'],
  hostAdd:['新增主机','add',() => hostDialog(),() => !state.initialized],
  hostEdit:['编辑主机','edit',() => hostDialog(profile()),() => !profile()],
  hostRemove:['移除主机','remove',() => removeHost(),() => !profile()],
  agentInstall:['远程安装 Agent','host',() => agentInstallDialog(),() => !state.initialized],
  pinReset:['重置指纹','remove',() => resetPin(),() => !profile()?.pin],
  pinTrust:['核对并信任','shield',() => trustPin(),() => !state.pinError?.actual],
  copyPin:['复制指纹','copy',() => copy(formatPin(profile()?.pin)),() => !profile()?.pin],
  copyUrl:['复制地址','copy',() => copy(profile()?.url),() => !profile()],
  dsTab:['数据源管理','database',() => selectTab('datasources')],
  dsAdd:['新增数据源','add',() => datasourceDialog(),() => !writable()],
  dsEdit:['编辑','edit',() => datasourceDialog(source()),() => !writable() || !source()],
  dsTest:['测试连接','check',() => testSource(source()),() => !writable() || !source()],
  dsToggle:[() => source()?.enabled ? '停用' : '启用','check',() => toggleSource(source()),() => !writable() || !source() || !!source()?.defaultSource],
  dsDefault:['设为默认','check',() => defaultSource(source()),() => !writable() || !source()?.enabled || !!source()?.defaultSource],
  dsDelete:['删除数据源','remove',() => deleteSource(source()),() => !writable() || !source() || !!source()?.defaultSource],
  scan:['扫描导入','scan',() => scanDialog(),() => !writable() || !state.sources.length],
  zoneTab:['文件区管理','folder',() => selectTab('zones')],
  zoneAdd:['新建文件区','add',() => zoneDialog(),() => !writable() || !state.sources.some(s => s.enabled && !s.readOnly)],
  zoneEdit:['编辑','edit',() => zoneDialog(zone()),() => !writable() || !zone()],
  zoneDelete:['删除 / 解除纳管','remove',() => deleteZone(zone()),() => !writable() || !zone()],
  browse:['浏览目录','folder',() => browseDialog(),() => !writable()],
  replicaTab:['副本与容灾总览','shield',() => selectTab('replicas')],
  replicaOpen:['副本与容灾','shield',() => replicaDialog(replicationZone()),() => !writable() || !replicationZone()],
  theme:['切换主题','theme',toggleTheme],
  props:['节点属性',null,() => toggleProps()],
  help:['操作指南','help',() => guideDialog()]
};
function action(key, label) {
  const [name, glyph, fn, disabled] = actionInfo[key];
  const b = button(label || (typeof name === 'function' ? name() : name), glyph, fn, disabled?.(), glyph === 'remove' ? 'danger' : '');
  b.dataset.action = key;
  return b;
}
const menuDefs = [
  ['文件(F)', ['refresh']], ['主机(H)', ['connect','disconnect','hostAdd','agentInstall','hostEdit','hostRemove','copyUrl','pinReset','pinTrust']],
  ['数据源(D)', ['dsTab','dsAdd','dsEdit','dsTest','dsToggle','dsDefault','scan','dsDelete']],
  ['文件区(Z)', ['zoneTab','zoneAdd','zoneEdit','browse','scan','zoneDelete']],
  ['容灾(R)', ['replicaTab','replicaOpen']], ['视图(V)', ['props','theme']], ['帮助', ['help']]
];
function renderMenus() {
  $('menubar').replaceChildren(...menuDefs.map(([label, keys]) => {
    const menu = element('details','menu');
    const items = element('div','menu-items');
    items.append(...keys.map(key => action(key)));
    items.addEventListener('click', event => { if (event.target.closest('button')) menu.open = false; });
    menu.append(element('summary','',label), items);
    menu.addEventListener('toggle', () => {
      if (menu.open) for (const other of $('menubar').querySelectorAll('details[open]')) if (other !== menu) other.open = false;
    });
    return menu;
  }));
}
function renderTree() {
  const names = state.profiles;
  text($('hostcount'), String(names.length).padStart(2,'0'));
  $('hosttools').replaceChildren(action('hostAdd','新增'), action('hostEdit','编辑'), action('hostRemove','移除'));
  $('hosts').replaceChildren(...names.flatMap(p => {
    const active = p.name === state.active;
    const phase = active ? state.phase : state.profileStates.get(p.name) || 'idle';
    const expanded = state.expanded.has(p.name);
    const row = element('div', `tree-row${active ? ' active' : ''}`);
    const twist = button(expanded ? '▾' : '▸', null, () => {
      if (expanded) state.expanded.delete(p.name); else state.expanded.add(p.name);
      renderTree();
      [...$('hosts').querySelectorAll('.twist')].find(b => b.dataset.profile === p.name)?.focus();
    }, false, 'twist');
    twist.setAttribute('aria-label', `展开或折叠 ${p.name}`);
    twist.setAttribute('aria-expanded', expanded);
    twist.dataset.profile = p.name;
    const host = button('', 'host', () => selectHost(p.name), false, 'tree-host');
    host.append(text(element('span','truncate'), p.name), withDot(({idle:'未连接', connected:'在线', loading:'连接中', error:'离线', pin:'未信任'})[phase], phaseTone(phase)));
    if (active) host.setAttribute('aria-current', 'true');
    row.append(twist, host);
    if (!expanded) return [row];
    return [row, ...Object.entries(tabInfo).map(([key, [label, glyph]]) => {
      const size = active && writable() && key !== 'replicas' ? ` (${key === 'datasources' ? state.sources.length : state.zones.length})` : '';
      const item = button(`${label}${size}`, glyph, () => selectHost(p.name, key), false, `tree-row child${active && key === state.tab ? ' active' : ''}`);
      if (active && key === state.tab) item.setAttribute('aria-current','page');
      return item;
    })];
  }));
  if (!names.length) $('hosts').append(element('p','empty-hosts', state.initialized ? '尚无主机档案。请选择「新增」。' : '正在读取主机档案…'));
  const p = profile();
  const safety = !p ? '—' : isCleartext(p.url) ? cleartextHint : p.pin ? '指纹已固定' : '尚未固定';
  const rows = [['连接地址',p?.url || '—'],['管理令牌',p ? '由本机档案管理' : '—'],['连接安全',safety]];
  $('connection').replaceChildren(...rows.flatMap(([key,value], i) => [element('dt','',key), text(element('dd', i === 0 ? 'mono' : ''), value)]));
}
function toggleProps() {
  state.props = !state.props;
  renderProps();
}
function property(key, value, monospace = false) {
  const wrap = element('span');
  wrap.append(`${key} `, text(element('b', monospace ? 'mono' : ''), value || '—'));
  return wrap;
}
function renderProps() {
  const p = profile(), info = state.info;
  $('node-label').replaceChildren(property('主机',info?.hostName || p?.name));
  $('node-extra').replaceChildren(property('系统',[info?.osName,info?.osArch].filter(Boolean).join(' ')), property('Agent',info?.version,true), property('PID',info?.mainServerPid,true), property('模式', mode()));
  $('node-extra').hidden = !state.props;
  $('tls-line').hidden = !state.props;
  $('props-toggle').textContent = state.props ? '▾' : '▸';
  $('props-toggle').setAttribute('aria-expanded', state.props);
  $('node-state').dataset.state = state.phase;
  $('node-state').replaceChildren(withDot(phases[state.phase], phaseTone(state.phase)));
  const http = isCleartext(p?.url);
  $('transport-label').textContent = http ? '连接协议' : 'TLS SHA-256';
  $('fingerprint').value = http ? cleartextLabel : formatPin(p?.pin) || '未固定指纹';
  $('fingerprint').title = http ? cleartextHint : $('fingerprint').value;
  $('tls-actions').replaceChildren(...(http ? [] : [action('copyPin'), ...(p?.pin ? [action('pinReset')] : []), ...(state.pinError?.actual ? [action('pinTrust')] : [])]));
  const notice = $('connection-error');
  notice.replaceChildren();
  if (state.error) notice.append(element('span','',state.error));
  if (state.pinError?.actual) notice.append(' ', action('pinTrust'));
  const metaErrors = [state.readErrors.info, state.readErrors.health].filter(Boolean);
  if (!state.error && metaErrors.length) notice.append(`部分节点信息读取失败：${metaErrors.join('；')}`);
  notice.hidden = !notice.hasChildNodes();
}
function renderBars() {
  const p = profile(), stats = state.overview;
  text($('caption'), p ? ` — ${p.name} [${phases[state.phase]}]` : '');
  $('quick-actions').replaceChildren(action('connect'), action('disconnect'), action('refresh'), action('agentInstall'), element('span','sep'), action('dsAdd'), action('zoneAdd'), action('scan'), action('replicaOpen'));
  $('quick-mode').replaceChildren(withDot(state.phase === 'connected' ? mode() : phases[state.phase], phaseTone(state.phase)));
  const observed = array(state.health?.datasources);
  const lists = observed.length ? observed : state.sources;
  text($('quick-health'), `存储健康 ${writable() && (state.health || !state.readErrors.sources) ? `${lists.filter(s => s.healthy).length}/${lists.length}` : '—'}`);
  $('status-url').replaceChildren(withDot(p?.url || '无节点',phaseTone(state.phase)));
  text($('status-mode'), state.phase === 'connected' ? mode() : phases[state.phase]);
  text($('status-replica'), `副本 ${count(stats?.replicaCount)} · 待处理 ${count(stats?.pendingTaskCount)} · 死信 ${count(stats?.deadTaskCount)}`);
}
function capacity(s) {
  if (!Number.isFinite(s.totalSpaceBytes) || !Number.isFinite(s.usableSpaceBytes) || s.totalSpaceBytes <= 0 || s.usableSpaceBytes < 0) return '—';
  const used = Math.max(0, s.totalSpaceBytes - s.usableSpaceBytes);
  const percent = Math.min(100, Math.round(used / s.totalSpaceBytes * 100));
  const wrap = element('span','capacity');
  const label = `${bytes(used)} / ${bytes(s.totalSpaceBytes)}`;
  const progress = element('progress'); progress.max = 100; progress.value = percent;
  progress.setAttribute('aria-label', `已使用 ${percent}%`);
  wrap.append(text(element('span','mono truncate'), label), progress);
  wrap.title = `${label} · ${percent}%`;
  return wrap;
}
function sourceDetail(item) {
  return item.config?.rootDir || item.config?.endpoint || item.description || item.healthMessage || item.id;
}
const statsLabels = {READY:'正常', FRESH:'正常', PENDING:'待统计', STALE:'统计未更新', UNAVAILABLE:'不可用', ERROR:'错误'};
const columns = {
  datasources: [
    ['名称',x=>x.name,x=>named('database',x.name)], ['类型',x=>x.type], ['状态',x=>Number(x.enabled),x=>withDot(`${x.enabled ? '已启用' : '已停用'}${x.defaultSource ? ' · 默认' : ''}`,x.enabled ? 'on' : '')],
    ['访问模式',x=>x.readOnly?'只读':'可读写'], ['健康',x=>Number(x.healthy),x=>withDot(!x.enabled ? '停用' : x.healthy ? '健康' : '异常',x.enabled ? (x.healthy ? 'on' : 'error-dot') : '')],
    ['容量占用',x=>x.totalSpaceBytes ? 1-x.usableSpaceBytes/x.totalSpaceBytes : -1,capacity], ['描述',x=>x.description || '—']
  ],
  zones: [
    ['文件区名称',x=>x.displayName || x.name || x.zoneId,x=>named('folder',x.displayName || x.name || x.zoneId)],
    ['所属数据源',x=>x.datasourceName || x.datasourceId], ['访问模式',x=>x.readOnly?'只读':'可读写'],
    ['统计状态',x=>statsLabels[x.statsStatus] || x.statsStatus || '—'], ['文件数',x=>x.objectCount ?? -1,x=>count(x.objectCount)], ['总容量',x=>x.totalSize ?? -1,x=>bytes(x.totalSize)], ['最后统计',x=>x.statsUpdatedAt || '',x=>time(x.statsUpdatedAt)]
  ],
  replicas: [
    ['文件区名称',x=>x.displayName || x.name || x.zoneId,x=>named('shield',x.displayName || x.name || x.zoneId)],
    ['主数据源',x=>x.datasourceName || x.datasourceId], ['访问模式',x=>x.readOnly?'只读':'可读写'],
    ['绑定副本',x=>state.replicaCounts.get(x.zoneId) ?? '…'], ['总容量',x=>x.totalSize ?? -1,x=>bytes(x.totalSize)], ['最后统计',x=>x.statsUpdatedAt || '',x=>time(x.statsUpdatedAt)]
  ]
};
function named(glyph, name) {
  const label = element('span'); label.append(icon(glyph), name ?? '—'); return label;
}
function gridHeader(key, target) {
  const row = element('tr');
  const number = element('th','num','#'); number.scope = 'col'; row.append(number);
  columns[key].forEach(([label], index) => {
    const sorted = state.sort[key];
    const current = sorted?.index === index;
    const cell = element('th'); cell.scope = 'col';
    if (current) cell.setAttribute('aria-sort', sorted.dir === 1 ? 'ascending' : 'descending');
    const control = button(`${label}${current ? (sorted.dir === 1 ? ' ↑' : ' ↓') : ''}`, null, () => {
      state.sort[key] = {index, dir: current ? -sorted.dir : 1}; renderGrids();
      target.querySelectorAll('button')[index]?.focus();
    });
    cell.append(control); row.append(cell);
  });
  target.replaceChildren(row);
}
function gridRows(key, body, records, idKey, picked) {
  const cols = columns[key];
  const sorted = state.sort[key];
  const items = [...records];
  if (sorted) {
    const value = cols[sorted.index][1];
    items.sort((a,b) => {
      const x = value(a), y = value(b);
      return sorted.dir * (typeof x === 'number' && typeof y === 'number' ? x-y : String(x ?? '').localeCompare(String(y ?? ''),'zh-CN',{numeric:true}));
    });
  }
  const choose = id => {
    if (idKey === 'id') state.datasource = id;
    else if (key === 'replicas') state.replicaZone = id;
    else state.zone = id;
    for (const row of body.rows) {
      const selected = row.dataset.id === id;
      row.setAttribute('aria-selected', selected); row.tabIndex = selected ? 0 : -1;
      if (selected) row.focus();
    }
    details(key, records.length, items.find(item => item[idKey] === id));
    renderControls(); renderMenus(); renderBars();
  };
  body.replaceChildren(...items.map((item, index) => {
    const row = element('tr'); const id = item[idKey]; row.dataset.id = id;
    row.setAttribute('aria-selected', id === picked); row.tabIndex = id === picked || (!picked && index === 0) ? 0 : -1;
    row.append(element('td','num',index+1));
    cols.forEach(([, raw, display]) => {
      const value = (display || raw)(item);
      const td = element('td');
      if (value instanceof Node) { td.append(value); td.title = value.title || value.textContent; }
      else text(td, value ?? '—');
      row.append(td);
    });
    row.addEventListener('click', () => choose(id));
    row.addEventListener('dblclick', () => {
      if (key === 'datasources') void datasourceDialog(item);
      else if (key === 'zones') zoneDialog(item);
      else void replicaDialog(item);
    });
    row.addEventListener('keydown', event => {
      const offset = event.key === 'ArrowDown' ? 1 : event.key === 'ArrowUp' ? -1 : 0;
      if (offset && items[index+offset]) { event.preventDefault(); choose(items[index+offset][idKey]); }
      if (event.key === 'Enter') { event.preventDefault();
        if (key === 'datasources') void datasourceDialog(item); else if (key === 'zones') zoneDialog(item); else void replicaDialog(item);
      }
    });
    return row;
  }));
  if (!items.length) {
    const cell = element('td','empty', emptyMessage(key)); cell.colSpan = cols.length+1;
    const row = element('tr'); row.append(cell); body.append(row);
  }
}
function emptyMessage(key) {
  const error = state.readErrors[key === 'datasources' ? 'sources' : 'zones'];
  if (!state.initialized || state.phase === 'loading') return '正在读取节点数据…';
  if (error) return `读取失败：${error}。可使用「刷新全部」重试。`;
  if (!writable()) return profile() ? '连接主机后可管理此视图。' : '新增主机档案后可连接 Agent。';
  return key === 'datasources' ? '没有数据源。请选择「新增数据源」。' : key === 'zones' ? '没有匹配的文件区。可新建文件区，或扫描现有存储。' : '没有可配置副本的文件区。';
}
function details(key, size, picked) {
  const ds = key === 'datasources';
  const bar = $(`detail-${key}`);
  const name = ds ? picked?.name : picked?.displayName || picked?.name || picked?.zoneId;
  const info = ds && picked ? sourceDetail(picked) : picked ? `${picked.datasourceName || picked.datasourceId} / ${picked.physicalName || '—'}` : '';
  bar.replaceChildren(element('span','',`${size} 项`), text(element('strong'),name || '未选择'));
  if (info) bar.append(text(element('span','mono'),info), button('复制行','copy',() => copy([name, info].join('\t'))));
}
function renderGrids() {
  const shown = state.zones.filter(z => !state.filter || z.datasourceId === state.filter);
  const currentReplica = replicaZone();
  gridHeader('datasources',$('datasource-head')); gridRows('datasources',$('datasource-rows'),state.sources,'id',state.datasource);
  gridHeader('zones',$('zone-head')); gridRows('zones',$('zone-rows'),shown,'zoneId',state.zone);
  gridHeader('replicas',$('replica-head')); gridRows('replicas',$('replica-rows'),state.zones,'zoneId',currentReplica?.zoneId);
  details('datasources',state.sources.length,source()); details('zones',shown.length,zone()); details('replicas',state.zones.length,currentReplica);
  if (state.readErrors.overview) $('detail-replicas').prepend(text(element('span','danger'),'复制总览读取失败'));
}
function renderControls() {
  $('actions-datasources').replaceChildren(...['dsAdd','dsEdit','dsTest','dsToggle','dsDefault','scan','dsDelete'].map(key=>action(key)));
  selectOptions($('zone-filter'), [['','全部数据源'], ...state.sources.map(x=>[x.id,x.name])], state.filter);
  $('zone-filter').disabled = !writable();
  $('zone-buttons').replaceChildren(...['zoneAdd','zoneEdit','scan','browse','replicaOpen','zoneDelete'].map(key=>action(key)));
  $('actions-replicas').replaceChildren(action('replicaOpen','配置副本 / 任务'), action('refresh','刷新总览'));
}
function render() {
  renderMenus(); renderTree(); renderBars(); renderProps(); renderControls();
  for (const [key,[label]] of Object.entries(tabInfo)) {
    const selected = key === state.tab;
    const tab = $(`tab-${key}`);
    tab.tabIndex = selected ? 0 : -1; tab.setAttribute('aria-selected',selected);
    const number = writable() ? key === 'datasources' ? state.sources.length : key === 'zones' ? state.zones.length : state.overview?.replicaCount : null;
    tab.querySelector('span').textContent = number == null ? label : `${label} (${number})`;
    $(`panel-${key}`).hidden = !selected;
  }
  renderGrids();
}
async function copy(value) {
  if (!value) return;
  try { await navigator.clipboard.writeText(value); status('已复制到剪贴板'); }
  catch { status('无法访问剪贴板，请选中内容后手工复制。'); }
}
function applyTheme(theme) {
  root.dataset.theme = theme;
  $('theme-toggle').setAttribute('aria-pressed', theme === 'dark');
  $('theme-toggle').title = theme === 'dark' ? '切换到浅色主题' : '切换到深色主题';
}
function toggleTheme() {
  const theme = root.dataset.theme === 'dark' ? 'light' : 'dark';
  applyTheme(theme);
  try { localStorage.setItem('fmctl-theme',theme); } catch { /* 不依赖本地存储 */ }
}
function bindShell() {
  try { applyTheme(localStorage.getItem('fmctl-theme') === 'dark' ? 'dark' : 'light'); }
  catch { applyTheme('light'); }
  $('theme-toggle').addEventListener('click',toggleTheme);
  $('props-toggle').addEventListener('click',toggleProps);
  $('zone-filter').addEventListener('change',event => { state.filter = event.target.value; fixZone(); render(); });
  const tabs = Object.keys(tabInfo);
  tabs.forEach((key, i) => {
    const tab = $(`tab-${key}`);
    tab.addEventListener('click',()=>selectTab(key));
    tab.addEventListener('keydown',event=>{
      const next = {ArrowRight:(i+1)%tabs.length, ArrowLeft:(i+tabs.length-1)%tabs.length, Home:0, End:tabs.length-1}[event.key];
      if (next != null) { event.preventDefault(); selectTab(tabs[next],true); }
    });
  });
  document.addEventListener('click', event => {
    if (!event.target.closest('#menubar')) $('menubar').querySelectorAll('details[open]').forEach(menu=>menu.open=false);
  });
  document.addEventListener('keydown', event => {
    if (event.key !== 'Escape') return;
    $('menubar').querySelectorAll('details[open]').forEach(menu=>{ menu.open=false; menu.querySelector('summary').focus(); });
  });
  const splitter = $('splitter');
  let width = 240, x, original;
  const resize = next => {
    width = Math.max(188, Math.min(320, next));
    splitter.setAttribute('aria-valuenow', width);
    splitter.parentElement.style.setProperty('--tree-width', width);
  };
  splitter.addEventListener('pointerdown',event=>{ x=event.clientX; original=width; splitter.setPointerCapture(event.pointerId); });
  splitter.addEventListener('pointermove',event=>{ if (splitter.hasPointerCapture(event.pointerId)) resize(original+event.clientX-x); });
  splitter.addEventListener('keydown',event=>{
    if (['ArrowLeft','ArrowRight','Home','End'].includes(event.key)) {
      event.preventDefault(); resize(({ArrowLeft:width-12,ArrowRight:width+12,Home:188,End:320})[event.key]);
    }
  });
}
async function init() {
  bindShell(); render();
  try {
    acceptProfiles(await request('profiles'));
    state.initialized = true;
    await connect();
  } catch (error) {
    state.error = `无法读取主机档案：${message(error)}`; state.phase = 'error'; render(); status(state.error);
  } finally { root.dataset.ready = 'true'; }
}
document.addEventListener('DOMContentLoaded', init);
