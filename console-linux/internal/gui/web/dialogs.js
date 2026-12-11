'use strict';

function dialogFrame(title, {wide = false, nested = false} = {}) {
  const dialog = $(nested ? 'submodal' : 'modal');
  const target = profile(), epoch = state.epoch;
  const validContext = () => target === profile() && epoch === state.epoch;
  const form = element('form');
  const header = element('header','dialog-head');
  const heading = element('h2','',title); heading.id = nested ? 'subdialog-title' : 'dialog-title';
  const content = element('section','dialog-content');
  const error = element('div','dialog-error'); error.setAttribute('role','alert');
  const foot = element('footer','dialog-foot');
  const dismiss = button('关闭',null,()=>dialog.close());
  const close = button('×',null,()=>dialog.close()); close.setAttribute('aria-label','关闭');
  let busy = false;
  header.append(heading,close); foot.append(dismiss); form.append(header,content,error,foot);
  dialog.replaceChildren(form); dialog.classList.toggle('wide',wide);
  const cancel = event => { if (busy) event.preventDefault(); };
  dialog.addEventListener('cancel',cancel);
  dialog.addEventListener('close',() => {
    dialog.removeEventListener('cancel',cancel);
    if (!dialog.open && dialog.firstChild === form) dialog.replaceChildren();
  }, {once:true});
  form.addEventListener('submit',event=>event.preventDefault());
  dialog.showModal();
  function report(err) { error.textContent = typeof err === 'string' ? err : message(err); }
  async function run(fn, writes = false) {
    if (busy || !dialog.open || dialog.firstChild !== form) return;
    if (!validContext()) { report('所选节点已变更，请关闭并重新打开此窗口。'); return; }
    busy = true; report('');
    const controls = [...form.elements].filter(control=>!control.disabled);
    const busyStatus = result(); busyStatus.textContent = writes ? '正在处理。关闭窗口不会撤销已发出的请求。' : '正在读取…';
    foot.prepend(busyStatus);
    for (const control of controls) control.disabled = true;
    form.setAttribute('aria-busy','true');
    try { return await fn(); }
    catch (err) {
      if (dialog.open && dialog.firstChild === form) {
        if (writes && (['network','timeout','maintenance_unknown'].includes(err?.code) || err?.status >= 500)) {
          report(`${message(err)} 操作结果可能未知，请先刷新并核对节点实际状态，不要立即重试。`);
        } else report(err);
      }
    } finally {
      busy = false;
      busyStatus.remove();
      for (const control of controls) control.disabled = false;
      form.removeAttribute('aria-busy');
    }
  }
  function save(label, fn, {danger = false, disabled = false, dismissLabel = '取消'} = {}) {
    const submit = button(label,null,null,disabled,danger ? 'danger' : 'primary'); submit.type = 'submit';
    dismiss.textContent = dismissLabel; foot.prepend(submit);
    form.addEventListener('submit',event=>{
      if (event.submitter && event.submitter !== submit) return;
      void run(fn, true);
    });
    return submit;
  }
  return {dialog, form, content, foot, report, run, save, close:()=>{ if (dialog.firstChild === form) dialog.close(); }, active:()=>dialog.open && dialog.firstChild === form};
}
function note(value) { return element('p','dialog-note',value); }
function result() { const p = element('p','dialog-result'); p.setAttribute('role','status'); return p; }
function input(type = 'text', value = '', attrs = {}) {
  const control = element('input'); control.type = type; control.value = value ?? '';
  for (const [key,val] of Object.entries(attrs)) control[key] = val;
  return control;
}
function checkbox(checked = false) { return input('checkbox','',{checked}); }
function choice(values, selected) { return selectOptions(element('select'),values,selected); }
function entry(label, control, extra) {
  const field = element('label','field'); const wrap = element('span','field-control');
  wrap.append(control); field.append(element('span','',label),wrap);
  if (extra) {
    const row = element('div','field'); const caption = element('label','',label);
    const id = `field-${++controlSeq}`; control.id = id; caption.htmlFor = id; wrap.append(extra); row.append(caption,wrap);
    return row;
  }
  return field;
}
let controlSeq = 0;
const multiline = (value = '', placeholder = '') => {
  const field = element('textarea'); field.value = value; field.placeholder = placeholder; field.rows = 2; return field;
};
function mustText(control, what) {
  const value = control.value.trim();
  if (!value) throw new Error(`请输入${what}。`);
  return value;
}
function confirmDialog(title, lines, action, options = {}) {
  const frame = dialogFrame(title,options);
  frame.content.append(...lines.map(line=>typeof line === 'string' ? note(line) : line));
  frame.save(options.label || '确认',async()=>{
    await action(frame);
    frame.close();
  }, {danger:options.danger});
  return frame;
}
function hostDialog(saved) {
  const frame = dialogFrame(saved ? '编辑主机档案' : '新增主机档案');
  const name = input('text',saved?.name,{required:true, readOnly:!!saved, autocomplete:'off'});
  const url = input('url',saved?.url,{required:true, placeholder:'https://agent.intranet:19091', autocomplete:'off'});
  const token = input('password','',{required:!saved, autocomplete:'new-password', placeholder:saved ? '地址不变时可留空' : ''});
  const warning = note(cleartextHint);
  const syncWarning = () => { warning.hidden = !isCleartext(url.value); };
  url.addEventListener('input',syncWarning);
  syncWarning();
  frame.content.append(entry('档案名称',name),entry('Agent 地址',url),entry('管理令牌',token),warning,note('令牌由本机档案管理。改变地址必须重新填写令牌；首次连接 HTTPS 或改变 HTTPS 地址后，需独立核对新证书指纹。'));
  frame.save(saved ? '保存并连接' : '新增并连接',async()=>{
    const hostname = mustText(name,'档案名称');
    const address = url.value.trim();
    const origin = new URL(address);
    if (!['http:','https:'].includes(origin.protocol) || origin.username || origin.password || origin.pathname !== '/' || origin.hash || origin.search) throw new Error('Agent 地址仅支持 HTTP(S)，应只包含协议、主机和端口。');
    if (saved && origin.origin !== saved.url && !token.value) throw new Error('改变 Agent 地址时必须重新填写管理令牌。');
    const writing = changeProfile(saved ? 'edit' : 'add',{name:hostname,url:address,token:token.value,...(saved ? {revision:saved.revision} : {})},hostname);
    token.value = '';
    await writing;
    state.datasource = ''; state.zone = ''; state.filter = ''; clearData();
    frame.close(); await connect();
  });
}
function removeHost() {
  const {name,revision} = profile();
  confirmDialog('移除主机档案',[`从本机移除「${name}」的连接档案、令牌和证书指纹。不会删除 Agent 上的数据。`],async frame=>{
    await changeProfile('remove',{name,revision},'');
    disconnect(); frame.close(); await connect();
    if (!profile()) status(`已移除 ${name}`);
  },{label:'移除档案',danger:true});
}
function resetPin() {
  const p = profile();
  confirmDialog('重置已固定的 TLS 指纹',[`清除「${p.name}」当前固定的指纹。重置后必须重新核对并明确确认，才能连接此节点。`, `已固定：${formatPin(p.pin)}`],async frame=>{
    await changeProfile('reset-pin',{name:p.name,revision:p.revision});
    frame.close(); await connect();
  },{label:'重置指纹',danger:true});
}
function trustPin() {
  const p = profile(), error = state.pinError;
  if (!p || !error?.actual) return;
  if (p.pin) {
    confirmDialog('TLS 证书指纹不匹配',[
      '连接已停止，管理令牌未发给此证书。若未计划轮换证书，请联系节点管理员。',
      `已固定：${formatPin(error.expected || p.pin)}`, `实际收到：${formatPin(error.actual)}`,
      '仅在通过可信渠道确认是合法轮换后，才重置旧指纹。重置不会自动信任新证书。'
    ],async frame=>{ await changeProfile('reset-pin',{name:p.name,revision:p.revision}); frame.close(); await connect(); },{label:'重置旧指纹',danger:true});
    return;
  }
  const frame = dialogFrame('核对并信任 TLS 证书');
  const preview = input('text',formatPin(error.actual),{readOnly:true,className:'mono'});
  const verified = checkbox();
  frame.content.append(note(`节点：${p.name} · ${p.url}`),note('请与 Agent 启动日志或节点管理员提供的可信指纹逐字核对。仅凭当前连接返回的值无法证明对端身份。'),entry('实际握手指纹',preview),entry('我已独立核对指纹',verified));
  const save = frame.save('信任并连接',async()=>{
    if (!verified.checked) throw new Error('请先确认已独立核对证书指纹。');
    await changeProfile('trust-pin',{name:p.name,revision:p.revision,pin:error.actual});
    frame.close(); await connect();
  },{disabled:true});
  verified.addEventListener('change',()=>save.disabled = !verified.checked);
}
function guideDialog() {
  const frame = dialogFrame('操作指南');
  frame.content.append(note('在主机树选择档案，使用「连接」或「刷新全部」。首次连接 HTTPS 节点时，应通过可信渠道核对证书指纹。'),note('用数据源和文件区 Tab 管理存储。扫描导入只为已有目录建立纳管登记，不复制数据。'),note('在副本与容灾 Tab 选中文件区，配置副本、查看任务、发起对账或显式确认回迁。'));
}

function agentInstallDialog() {
  const frame = dialogFrame('远程安装 Agent', {wide:true});
  frame.content.classList.add('install-content');
  const ssh = input('text','',{placeholder:'operator@node.lan',autocomplete:'off'});
  const sshPort = input('number','',{placeholder:'22',min:1,max:65535});
  const sshKey = input('text','',{placeholder:'留空使用 SSH 默认密钥',autocomplete:'off'});
  const sudo = checkbox();
  const mode = choice([['data','data · 存储节点'],['control','control · 控制节点']],'data');
  const bind = input('text');
  const port = input('number','',{placeholder:'19091',min:1,max:65535});
  const endpointHost = input('text','',{placeholder:'留空自动探测'});
  const rootDir = input('text','',{placeholder:'/srv/file-manager/agent-storage'});
  const dataRoot = entry('数据根目录',rootDir);
  const sourceKind = choice([['jar','JAR 文件路径'],['url','内网下载 URL']],'jar');
  const jar = input('text','',{placeholder:'/opt/packages/agent.jar'});
  const manualJar = input('text','',{placeholder:'/opt/packages/agent.jar'});
  const url = input('url','',{placeholder:'http://packages.lan/agent.jar'});
  const sha256 = input('text','',{placeholder:'可选，64 位十六进制'});
  const pathRow = entry('控制台本机 JAR 路径',jar);
  const manualRow = entry('目标机 JAR 路径',manualJar);
  const urlRow = entry('内网 JAR 下载 URL',url);
  const autoRegister = checkbox(true);
  const name = input('text');
  const nameRow = entry('回填名称',name);
  const replaceProfile = checkbox();
  let confirmedControlRevision = '';
  const replaceRow = entry('确认更新同名档案',replaceProfile);
  const existingControlProfile = () => state.profiles?.find(p => p.name === name.value.trim());
  replaceProfile.addEventListener('change',() => {
    confirmedControlRevision = replaceProfile.checked ? existingControlProfile()?.revision || '' : '';
  });
  const hint = note('');
  const outcome = result();
  const logs = element('pre','install-logs mono');
  logs.setAttribute('aria-label','安装日志');
  logs.hidden = true;

  const cmd = multiline(); cmd.readOnly = true; cmd.rows = 3; cmd.className = 'mono';
  cmd.setAttribute('aria-label','手动安装命令');
  const copied = result();
  const copyCommand = button('复制命令','copy',async () => {
    try { await navigator.clipboard.writeText(cmd.value); copied.textContent = '已复制命令。'; }
    catch { cmd.focus(); cmd.select(); copied.textContent = '请使用键盘快捷键复制选中的命令。'; }
  });
  const commandTools = element('div','dialog-tools'); commandTools.append(copyCommand,copied);
  const commandPanel = element('section','install-command'); commandPanel.hidden = true;
  commandPanel.append(element('h3','','手动安装命令'),note('请在目标 Linux 主机上先放置本项目的 install-agent.sh，再于同一目录执行命令。手动安装不会自动回填。'),cmd,commandTools);

  function group(title, ...fields) {
    const panel = element('section','install-group');
    const grid = element('div','install-fields'); grid.append(...fields);
    panel.append(element('h3','',title),grid);
    return panel;
  }
  function registrationTarget() {
    return state.phase === 'connected' && state.info?.mainServerOnline === true ? profile() : undefined;
  }
  function sync() {
    const data = mode.value === 'data', localJar = sourceKind.value === 'jar';
    pathRow.hidden = manualRow.hidden = !localJar;
    urlRow.hidden = url.disabled = localJar;
    dataRoot.hidden = !data;
    bind.placeholder = data ? '默认 0.0.0.0' : '默认 127.0.0.1';
    const main = registrationTarget();
    autoRegister.disabled = data && !main;
    nameRow.hidden = !autoRegister.checked || autoRegister.disabled;
    name.placeholder = data ? '默认使用 SSH 主机名' : '请输入主机档案名称';
    const replacing = !data && autoRegister.checked && !!existingControlProfile();
    replaceRow.hidden = replaceProfile.disabled = !replacing;
    hint.textContent = data ? (main ? `自动回填时，将把 data Agent 注册为「${main.name}」的数据源。` : '未连接在线主节点；可执行安装，但暂不能自动注册为数据源。') : [
      'control 默认监听回环地址，远程连接需 SSH 转发或可信代理。',
      replacing ? '更新将替换同名档案的连接地址、令牌及证书指纹。' : '',
    ].filter(Boolean).join('\n');
  }
  const resetConfirmation = () => { replaceProfile.checked = false; confirmedControlRevision = ''; sync(); };
  mode.addEventListener('change',() => { name.value = ''; resetConfirmation(); });
  sourceKind.addEventListener('change',sync);
  autoRegister.addEventListener('change',resetConfirmation);
  name.addEventListener('input',resetConfirmation);
  frame.content.append(
    note('SSH 须已验证目标主机指纹。远程安装读取控制台本机 JAR；生成手动命令时请填写目标机上的 JAR 路径。'),
    group('SSH 连接',entry('SSH 目标',ssh),entry('SSH 端口',sshPort),entry('本机 SSH 私钥路径',sshKey),entry('使用 sudo',sudo)),
    group('安装包',entry('JAR 来源',sourceKind),entry('JAR SHA-256',sha256),pathRow,manualRow,urlRow),
    group('Agent 设置',entry('运行模式',mode),entry('监听地址',bind),entry('监听端口',port),entry('对外访问主机',endpointHost),dataRoot),
    group('自动回填',entry('安装成功后自动回填',autoRegister),nameRow,replaceRow),hint,
    outcome,logs,commandPanel,
  );
  sync();
  ssh.focus?.();

  function options(manual) {
    const payload = {
      mode:mode.value, sudo:sudo.checked, sha256:sha256.value.trim(), bind:bind.value.trim(), port:Number(port.value),
      endpointHost:endpointHost.value.trim(), rootDir:mode.value === 'data' ? rootDir.value.trim() : '',
    };
    if (sourceKind.value === 'url') payload.url = mustText(url,'内网 JAR 下载 URL');
    else payload.jar = manual ? mustText(manualJar,'目标主机 JAR 路径') : mustText(jar,'控制台本机 JAR 路径');
    if (!manual) {
      const main = registrationTarget(), data = mode.value === 'data';
      Object.assign(payload, {ssh:mustText(ssh,'SSH 目标'), sshPort:Number(sshPort.value), sshKey:sshKey.value.trim()});
      if (autoRegister.checked && (!data || main)) {
        payload.autoRegister = true;
        if (data) Object.assign(payload,{profile:main.name,revision:main.revision,datasourceName:name.value.trim()});
        else {
          payload.profileName = mustText(name,'主机档案名称');
          const existing = existingControlProfile();
          if (existing) {
            if (!replaceProfile.checked || confirmedControlRevision !== existing.revision) throw new Error('请确认更新同名档案，或换一个名称。');
            payload.replaceRevision = confirmedControlRevision;
          }
        }
      }
    }
    return payload;
  }

  const manual = button('生成手动命令',null,() => frame.run(async () => {
    const response = await request('agent-install-cmd', options(true));
    if (!frame.active()) return;
    cmd.value = response.command;
    copied.textContent = '';
    commandPanel.hidden = false;
    commandPanel.scrollIntoView?.({block:'nearest'});
  }));
  frame.foot.prepend(manual);
  frame.save('开始远程安装',async () => {
    const payload = options(false);
    outcome.textContent = '';
    logs.hidden = true;
    const response = await request('agent-install',payload);
    if (!frame.active()) return;
    outcome.textContent = [response.message, response.endpoint, response.registration?.message].filter(Boolean).join('\n');
    outcome.dataset.state = !response.installed ? 'failed' : ['failed','partial'].includes(response.registration?.status) ? 'warning' : 'succeeded';
    logs.textContent = (response.logs || []).join('\n');
    logs.hidden = !logs.textContent;
    try {
      if (['succeeded','partial'].includes(response.registration?.status)) await refreshAfterAgentInstall(payload);
    } catch {
      outcome.textContent += '\n已完成回填尝试，但无法刷新当前界面。关闭弹窗后可使用「刷新全部」。';
    }
    if (payload.mode === 'control') resetConfirmation();
    outcome.scrollIntoView?.({block:'nearest'});
  },{dismissLabel:'关闭'});
}

async function refreshAfterAgentInstall(payload) {
  const previous = profile(), epoch = state.epoch;
  if (payload.mode === 'control') {
    const snapshot = await request('profiles');
    if (epoch !== state.epoch || previous !== profile()) return;
    // Preserve the live snapshot when only another profile was added.
    snapshot.profiles = snapshot.profiles.map(p => p.name === previous?.name && p.revision === previous.revision ? previous : p);
    acceptProfiles(snapshot,previous?.name);
    if (previous && previous !== profile()) {
      state.epoch++;
      state.phase = 'idle';
      clearData();
    }
  } else if (previous?.name === payload.profile && previous.revision === payload.revision && state.phase === 'connected') {
    const sources = await call('datasource.list');
    if (epoch !== state.epoch || previous !== profile()) return;
    state.sources = sources;
    if (!state.sources.some(s => s.id === state.datasource)) state.datasource = state.sources[0]?.id || '';
    fixZone();
  }
  render();
}

const fsConfig = [
  ['rootDir','根目录','path',true], ['minFreeSpaceBytes','最低可用空间（字节）','number'], ['trashRetentionDays','回收站保留天数','number']
];
const connectionConfig = [
  ['endpoint','端点','url',true], ['publicUrl','公开地址','url'], ['connectTimeoutMs','连接超时（ms）','number'], ['writeTimeoutMs','写入超时（ms）','number'], ['readTimeoutMs','读取超时（ms）','number']
];
const configs = {
  FS:fsConfig,
  LOCAL_ENCRYPTED:[...fsConfig,['encryptionEnabled','启用加密','check'],['chunkSizeBytes','加密块大小（字节）','number'],['activeKeyId','启用密钥 ID','text'],['masterKey','主密钥','password'],['masterKeyFile','主密钥文件','password'],['keyRing','密钥环（JSON）','password']],
  MINIO:[...connectionConfig.slice(0,2),['accessKey','访问键','password',true],['secretKey','密钥','password',true],...connectionConfig.slice(2)],
  REMOTE_AGENT:[...connectionConfig.slice(0,2),['certSha256','证书 SHA-256','text'],['dataToken','数据令牌','password',true],...connectionConfig.slice(2)]
};
function sourceOptions(accept = () => true) {
  return state.sources.filter(accept).map(s=>[s.id,`${s.name} (${s.type})`]);
}
async function datasourceDialog(item) {
  const frame = dialogFrame(item ? '编辑数据源' : '新增数据源');
  let saved = item;
  const configRows = element('div','form-fields');
  const name = input('text',item?.name,{required:true});
  const type = choice(Object.entries(typeLabels).map(([id,label])=>[id,`${label} (${id})`]),item?.type || 'FS');
  type.disabled = !!item;
  const readonly = checkbox(item?.readOnly);
  const description = multiline(item?.description);
  const output = result();
  const tools = element('div','dialog-tools');
  let controls = new Map();
  function renderConfig() {
    const config = saved?.config || {};
    controls = new Map();
    configRows.replaceChildren(...(configs[type.value] || []).map(([key,label,kind,required])=>{
      const secret = kind === 'password';
      const control = kind === 'check' ? checkbox(config[key] ?? true) : input(kind === 'path' ? 'text' : kind,secret ? '' : config[key],{required:!!required && (!secret || !saved),autocomplete:secret ? 'new-password' : 'off'});
      if (secret && saved) control.placeholder = '留空以保留现有值';
      if (kind === 'number') { control.min = '0'; control.step = '1'; control.max = '9007199254740991'; }
      if (key === 'chunkSizeBytes') { control.min = '65536'; control.max = '4194304'; }
      if (key === 'certSha256') control.placeholder = 'HTTPS 端点必填，32 组冒号分隔字节';
      controls.set(key,[kind,control]);
      return entry(label,control,kind === 'path' ? button('浏览目录…','folder',()=>browseDialog(control.value,selected=>{ control.value=selected; },true)) : null);
    }));
    if (type.value === 'REMOTE_AGENT') {
      const endpoint = controls.get('endpoint')[1], publicUrl = controls.get('publicUrl')[1];
      const pin = controls.get('certSha256')[1], warning = note(cleartextHint);
      const syncTransport = () => {
        const http = isCleartext(endpoint.value);
        if (http) pin.value = '';
        pin.disabled = http;
        pin.required = /^https:\/\//i.test(endpoint.value.trim());
        warning.hidden = !(http || isCleartext(publicUrl.value));
      };
      endpoint.addEventListener('input',syncTransport);
      publicUrl.addEventListener('input',syncTransport);
      configRows.append(warning);
      syncTransport();
    }
  }
  function payload(includeName) {
    const config = {};
    for (const [key,[kind,control]] of controls) {
      const raw = control.value;
      if (key === 'certSha256') {
        const endpoint = controls.get('endpoint')[1].value;
        if (isCleartext(endpoint)) { config[key] = ''; continue; }
        if (/^https:\/\//i.test(endpoint.trim()) && !raw.trim()) throw new Error('HTTPS 端点必须填写证书 SHA-256 指纹。');
      }
      if (kind === 'check') { config[key] = control.checked; continue; }
      if (!raw.trim()) continue;
      if (kind === 'number') {
        const value = Number(raw);
        if (!Number.isSafeInteger(value) || value < Number(control.min) || value > Number(control.max)) throw new Error(`${control.parentElement.parentElement.textContent}超出有效整数范围。`);
        config[key] = value;
      } else if (key === 'keyRing') {
        let ring;
        try { ring = JSON.parse(raw); } catch { throw new Error('密钥环必须是有效的 JSON 对象。'); }
        if (!ring || typeof ring !== 'object' || Array.isArray(ring) || Object.values(ring).some(value=>typeof value !== 'string')) throw new Error('密钥环的键与值必须是字符串。');
        config[key] = ring;
      } else if (key === 'certSha256') {
        const pin = formatPin(raw.trim());
        if (!/^(?:[A-F0-9]{2}:){31}[A-F0-9]{2}$/.test(pin)) throw new Error('证书指纹必须是有效的 SHA-256 值。');
        config[key] = pin;
      } else if (key === 'dataToken') {
        if (raw.trim().startsWith('enc:') || (!/^(env|file):/.test(raw) && !/^[\x21-\x7E]+$/.test(raw))) throw new Error('数据令牌必须为不含空格的可打印 ASCII 字符，或 env:/file: 引用。');
        config[key] = raw;
      } else config[key] = kind === 'path' || kind === 'password' ? raw : raw.trim();
    }
    const body = {type:type.value, readOnly:readonly.checked, config};
    if (includeName) Object.assign(body,{name:mustText(name,'数据源名称'),description:description.value});
    else if (saved) body.id = saved.id;
    return body;
  }
  type.addEventListener('change',renderConfig);
  tools.append(button('测试当前配置','check',()=>{
    if ([...controls.values()].some(([,control])=>!control.reportValidity())) return;
    void frame.run(async()=>{ output.textContent = '正在测试连接…'; try { output.textContent = probeMessage(await call('datasource.test',{body:payload(false)})); } catch (error) { output.textContent = ''; throw error; } });
  }));
  frame.content.append(entry('数据源名称',name),entry('存储类型',type),entry('只读访问',readonly),entry('描述',description),configRows,tools,output);
  renderConfig();
  const save = frame.save('保存',async()=>{
    const body = payload(true);
    if (saved) await call('datasource.update',{id:saved.id,body});
    else await call('datasource.create',{body});
    frame.close(); await connect(); status(`已保存数据源「${body.name}」`);
  });
  if (item) {
    save.disabled = true;
    tools.querySelector('button').disabled = true;
    try {
      saved = await call('datasource.get',{id:item.id});
      if (!frame.active()) return;
      renderConfig(); save.disabled = false; tools.querySelector('button').disabled = false;
    } catch (error) { frame.report(error); }
  }
}
function probeMessage(probe) {
  const capacityText = Number.isFinite(probe.totalSpaceBytes) ? ` · 可用 ${bytes(probe.usableSpaceBytes)} / ${bytes(probe.totalSpaceBytes)}` : '';
  return `${probe.healthy ? '连接正常' : '连接异常'}${probe.message ? `：${probe.message}` : ''}${capacityText}`;
}
function testSource(item) {
  const frame = dialogFrame('测试数据源连接');
  const output = result();
  frame.content.append(note(`数据源：${item.name} (${item.type})`),output);
  void frame.run(async()=>{ output.textContent='正在测试连接…'; try { output.textContent=probeMessage(await call('datasource.test',{body:{id:item.id}})); } catch (error) { output.textContent=''; throw error; } });
}
function sourceChange(item,title,line,op,params,danger = false) {
  confirmDialog(title,[line],async frame=>{
    await call(op,{id:item.id,...params}); frame.close(); await connect(); status(`${title}：${item.name}`);
  },{label:title,danger});
}
function toggleSource(item) {
  const verb = item.enabled ? '停用数据源' : '启用数据源';
  sourceChange(item,verb,`要${verb}「${item.name}」吗？`, 'datasource.toggle',{body:{enabled:!item.enabled}});
}
function defaultSource(item) {
  sourceChange(item,'设为默认',`将「${item.name}」设为节点的默认数据源。`, 'datasource.default',{});
}
function deleteSource(item) {
  sourceChange(item,'删除数据源',`删除数据源「${item.name}」的配置。若仍有文件区或副本依赖此数据源，服务端将阻止删除。`, 'datasource.delete',{},true);
}

function browseDialog(start = '', onPick, nested = false) {
  const frame = dialogFrame('浏览 Agent 目录',{wide:true,nested});
  const path = input('text',start,{className:'mono',autocomplete:'off'});
  const roots = choice([['','可用根目录']]);
  let shown = null;
  const up = button('上一级','folder',()=>load(shown?.parentPath),true);
  const go = button('打开路径','folder',()=>load(path.value));
  const all = button('回到根目录','host',()=>load());
  const tools = element('div','dialog-tools'); tools.append(roots,up,go,all);
  roots.addEventListener('change',()=>{ if (roots.value) load(roots.value); });
  const listing = element('div','dialog-tables');
  frame.content.append(entry('Agent 路径',path),tools,listing,note('显示的是远端 Agent 可见的目录，而不是当前浏览器所在计算机的目录。'));
  const use = onPick ? frame.save('使用当前目录',()=>{
    if (!shown?.currentPath || shown.currentPath !== path.value) throw new Error('请先打开并确认要使用的目录。');
    onPick(shown.currentPath); frame.close();
  },{disabled:true}) : null;
  function load(dir) {
    void frame.run(async()=>{
      const data = await call('fs.browse',dir ? {path:dir} : {});
      if (!frame.active()) return;
      shown = data;
    }).then(()=>{
      if (!frame.active() || !shown) return;
      path.value = shown.currentPath || '';
      up.disabled = !shown.parentPath;
      if (use) use.disabled = !shown.currentPath;
      selectOptions(roots,[['','可用根目录'],...array(shown.roots).map(value=>[value,value])],shown.currentPath);
      const entries = array(shown.entries);
      listing.replaceChildren(simpleTable(['目录','可读','可写','属性'],entries.map(item=>[
        button(item.name || item.path,'folder',()=>load(item.path),!item.readable),item.readable?'是':'否',item.writable?'是':'否',item.hidden?'隐藏':'—'
      ]),'此目录没有可列出的子目录。',['dir-name']));
    });
  }
  path.addEventListener('keydown',evt=>{ if(evt.key==='Enter'){ evt.preventDefault(); load(path.value); } });
  load(start);
}
function simpleTable(headings, rows, empty, widths = []) {
  const table = element('table','grid');
  if (widths.length) {
    const cols = element('colgroup');
    cols.append(...headings.map((_,i)=>element('col',widths[i]))); table.append(cols);
  }
  const head = element('thead'); const heading = element('tr');
  headings.forEach(label=>{ const cell = element('th','',label); cell.scope='col'; heading.append(cell); });
  head.append(heading);
  const body = element('tbody');
  for (const row of rows) {
    const tr = element('tr');
    for (const value of row) {
      const cell = element('td');
      if (value instanceof Node) { cell.append(value); if (value.textContent) cell.title = value.textContent; }
      else text(cell,value ?? '—');
      tr.append(cell);
    }
    body.append(tr);
  }
  if (!rows.length) { const row=element('tr'); const cell=element('td','empty',empty); cell.colSpan=headings.length; row.append(cell); body.append(row); }
  table.append(head,body); return table;
}
function zoneName(z) { return z.displayName || z.name || z.zoneId; }
function zoneDialog(item) {
  const frame = dialogFrame(item ? '编辑文件区' : '新建文件区');
  const ds = choice(sourceOptions(s=>item ? s.id === item.datasourceId : s.enabled && !s.readOnly),item?.datasourceId || state.filter || state.datasource);
  ds.disabled = !!item;
  const name = input('text',item ? zoneName(item) : '',{required:true});
  const physical = input('text',item?.physicalName,{maxLength:255,placeholder:'留空由服务端生成',readOnly:!!item});
  const desc = multiline(item?.description);
  const readonly = checkbox(item?.readOnly);
  frame.content.append(entry('所属数据源',ds),entry('文件区名称',name),entry('物理名称',physical),entry('只读访问',readonly),entry('描述',desc));
  frame.save('保存',async()=>{
    const body = {name:mustText(name,'文件区名称'),description:desc.value,readOnly:readonly.checked};
    if (!item) { if (!ds.value) throw new Error('请选择所属数据源。'); Object.assign(body,{datasourceId:ds.value,physicalName:physical.value.trim() || null}); }
    if (item) await call('zone.update',{zoneId:item.zoneId,body}); else await call('zone.create',{body});
    frame.close(); await connect(); status(`已保存文件区「${body.name}」`);
  });
}
function deleteZone(item) {
  const frame = dialogFrame('删除文件区 / 解除纳管');
  const policy = choice([['keep','解除纳管：保留物理数据'],['delete','删除文件区及全部物理数据']]);
  const verify = input('text','',{autocomplete:'off'});
  const confirmation = entry('输入文件区名称确认',verify); confirmation.hidden = true;
  const warning = note('删除物理数据不可撤销。请先确认备份。'); warning.classList.add('danger'); warning.hidden = true;
  policy.addEventListener('change',()=>{ warning.hidden = confirmation.hidden = policy.value !== 'delete'; verify.required = !confirmation.hidden; });
  frame.content.append(note(`文件区：${zoneName(item)} · ${item.datasourceName || item.datasourceId} / ${item.physicalName || '—'}`),entry('处理方式',policy),warning,confirmation);
  frame.save('确认处理',async()=>{
    const deleteData = policy.value === 'delete';
    if (deleteData && verify.value !== zoneName(item)) throw new Error('确认名称与文件区不一致。');
    await call('zone.delete',{zoneId:item.zoneId,deleteData});
    frame.close(); await connect(); status(deleteData ? '已删除文件区及物理数据' : '已解除纳管，保留物理数据');
  },{danger:true});
}
function scanDialog() {
  const frame = dialogFrame('扫描与零拷贝导入',{wide:true});
  const ds = choice(sourceOptions(),state.tab === 'zones' ? state.filter || zone()?.datasourceId : state.datasource);
  const list = element('div','dialog-tables'); const output = result();
  let candidates = [];
  const save = frame.save('导入选中项',async()=>{
    const seen = new Set();
    const items = candidates.filter(c=>c.eligible && c.pick.checked && !seen.has(c.item.physicalName) && seen.add(c.item.physicalName)).map(({item,name,readonly,description})=>({
      physicalName:item.physicalName, displayName:name.value.trim() || item.suggestedName || item.physicalName, description:description.value, readOnly:readonly.checked
    }));
    if (!items.length) throw new Error('请选择至少一个未纳管的目录。');
    const applied = await call('zone.import',{datasourceId:ds.value,body:{items}});
    frame.close(); await connect(); status(`导入完成：${Array.isArray(applied) ? applied.length : items.length} 项`);
  },{disabled:true});
  function reset() { candidates=[]; save.disabled=true; list.replaceChildren(); output.textContent=''; }
  ds.addEventListener('change',reset);
  function scan() {
    if (!ds.value) return;
    reset(); output.textContent='正在扫描数据源…';
    void frame.run(async()=>{
      try { return array(await call('datasource.scan',{id:ds.value})); }
      catch (error) { output.textContent=''; throw error; }
    }).then(items=>{
      if (!items || !frame.active()) return;
      candidates=items.map(item=>{
        const eligible = !!item.physicalName && !item.alreadyImported;
        return {item,eligible,pick:checkbox(),name:input('text',item.suggestedName || item.physicalName),readonly:checkbox(),description:input()};
      });
      const checkAll = checkbox(); checkAll.setAttribute('aria-label','选中全部未纳管目录');
      const sync = ()=>{ save.disabled=!candidates.some(c=>c.eligible && c.pick.checked); };
      checkAll.disabled = !candidates.some(c=>c.eligible);
      checkAll.addEventListener('change',()=>{ candidates.forEach(c=>{ if(c.eligible) c.pick.checked=checkAll.checked; }); sync(); });
      const rows = candidates.map(c=>{
        c.pick.disabled = c.name.disabled = c.readonly.disabled = c.description.disabled = !c.eligible;
        c.pick.setAttribute('aria-label',`导入 ${c.item.physicalName}`); c.name.setAttribute('aria-label','显示名称'); c.readonly.setAttribute('aria-label','只读'); c.description.setAttribute('aria-label','描述');
        c.pick.addEventListener('change',()=>{ checkAll.checked=candidates.filter(x=>x.eligible).every(x=>x.pick.checked); sync(); });
        return [c.pick,c.item.physicalName,c.name,c.readonly,c.description,c.eligible?'可导入':'已纳管'];
      });
      const table = simpleTable(['选择','物理名称','显示名称','只读','描述','状态'],rows,'没有找到可纳管的目录。',['row-num']);
      table.querySelector('th').replaceChildren(checkAll);
      list.replaceChildren(table); output.textContent=`找到 ${items.length} 项，其中 ${candidates.filter(c=>c.eligible).length} 项可导入。`;
    });
  }
  frame.content.append(entry('数据源',ds,button('扫描','scan',scan,!ds.value)),note('导入只登记已有目录，不移动或复制文件。已纳管的目录不会重复导入。'),list,output);
  scan();
}

const taskStatuses = {PENDING:'待处理',RUNNING:'运行中',COMPLETED:'已完成',FAILED:'失败',DEAD:'死信'};
const pageSize = 20;
function replicaSpot(replica) { return `${replica.replicaDatasourceName || replica.replicaDatasourceId} / ${replica.replicaPhysicalName}`; }
function replicaDialog(item) {
  if (!item) return;
  const frame = dialogFrame('副本与容灾',{wide:true});
  const pane = element('div','form-fields');
  const group = element('div','tabs dialog-tabs'); group.setAttribute('role','tablist'); group.setAttribute('aria-label','副本管理视图');
  const table = element('div','dialog-tables');
  const tools = element('div','dialog-tools');
  const output = result();
  let view = 'bindings', selected = '', replicas = [], page = 0, filter = '', taskPage = null;
  const current = () => replicas.find(r=>r.id === selected);
  const bindings = button('备副本','shield',()=>switchView('bindings'));
  const tasks = button('复制任务','refresh',()=>switchView('tasks'));
  bindings.id = 'bindings-tab'; tasks.id = 'tasks-tab'; pane.id = 'replication-content';
  for (const tab of [bindings,tasks]) {
    tab.setAttribute('role','tab'); tab.setAttribute('aria-controls',pane.id);
    tab.addEventListener('keydown',event=>{
      if (!['ArrowLeft','ArrowRight','Home','End'].includes(event.key)) return;
      event.preventDefault();
      const next = event.key === 'Home' ? bindings : event.key === 'End' ? tasks : tab === bindings ? tasks : bindings;
      next.focus(); switchView(next === bindings ? 'bindings' : 'tasks');
    });
  }
  pane.setAttribute('role','tabpanel'); pane.append(tools,table);
  group.append(bindings,tasks);
  frame.content.append(note(`主文件区：${zoneName(item)} · ${item.datasourceName || item.datasourceId} / ${item.physicalName || '—'}`),group,pane,output);
  function updateTabs() {
    for (const [tab,key] of [[bindings,'bindings'],[tasks,'tasks']]) {
      tab.setAttribute('aria-selected',view === key); tab.tabIndex = view === key ? 0 : -1;
    }
    pane.setAttribute('aria-labelledby',view === 'bindings' ? bindings.id : tasks.id);
  }
  function renderPanel() {
    updateTabs();
    if (view === 'bindings') {
      const chosen = current();
      tools.replaceChildren(
        button('绑定副本','add',()=>replicaEditor(item,undefined,afterChange)),
        button('编辑','edit',()=>replicaEditor(item,chosen,afterChange),!chosen),
        button('解除绑定','remove',()=>unbind(chosen),!chosen,'danger'),
        button('对账与自愈','refresh',reconcile,!replicas.some(r=>r.enabled)),
        button('备 → 主回迁','shield',()=>recover(chosen),!chosen || !chosen.enabled,'danger'),
        button('刷新','refresh',()=>reload())
      );
      table.replaceChildren(simpleTable(['选择','副本数据源','物理名称','同步模式','优先级','状态','最后同步','最近错误'],replicas.map(r=>{
        const pick = input('radio','',{name:'active-replica',checked:r.id === selected});
        pick.setAttribute('aria-label',`选择 ${replicaSpot(r)}`);
        pick.addEventListener('change',()=>{ selected=r.id; renderPanel(); table.querySelector('input:checked')?.focus(); });
        return [pick,r.replicaDatasourceName || r.replicaDatasourceId,r.replicaPhysicalName,r.syncMode === 'SYNC' ? '同步' : '异步',r.priority,r.enabled?'启用':'停用',time(r.lastSyncedAt),r.lastError || '—'];
      }),'尚未绑定备副本。',['row-num']));
      return;
    }
    const selector = choice([['','全部状态'],...Object.entries(taskStatuses)],filter);
    selector.setAttribute('aria-label','按任务状态筛选');
    selector.addEventListener('change',()=>{ filter=selector.value; page=0; void reload(); });
    const pages = taskPage?.totalPages || 0;
    tools.replaceChildren(selector,
      button('刷新任务','refresh',()=>reload()),
      button('重试死信','check',retryDead),
      button('上一页',null,()=>{page--; void reload();},!page),
      element('span','badge',`第 ${pages ? page+1 : 0} / ${pages} 页 · ${count(taskPage?.total)} 项`),
      button('下一页',null,()=>{page++; void reload();},page+1 >= pages)
    );
    table.replaceChildren(simpleTable(['操作','对象键','目标键','状态','重试','更新时间','最近错误'],array(taskPage?.items).map(t=>[
      t.operation,t.objectKey,t.targetKey || '—',taskStatuses[t.status] || t.status,`${t.retryCount ?? 0} / ${t.maxRetries ?? 0}`,time(t.updateTime),t.lastError || '—'
    ]),'此条件下没有复制任务。'));
  }
  async function reload() {
    await frame.run(async()=>{
      if (view === 'bindings') {
        replicas = array(await call('replica.list',{zoneId:item.zoneId}));
        if (!current()) selected=replicas[0]?.id || '';
        state.replicaCounts.set(item.zoneId,replicas.length);
      } else {
        const params = {zoneId:item.zoneId,page,size:pageSize};
        if (filter) params.status=filter;
        taskPage=await call('replica.tasks',params);
        const last = Math.max(0,(taskPage.totalPages || 0)-1);
        if (page>last) { page=last; taskPage=await call('replica.tasks',{...params,page}); }
      }
    });
    if (frame.active()) renderPanel();
  }
  function switchView(next) {
    if (view === next) return;
    view=next; updateTabs(); void reload();
  }
  async function afterChange(summary, failures = []) {
    output.textContent = [summary,...failures.map(f=>[f.replicaId,f.objectKey,f.message].filter(Boolean).join(' · '))].join('\n');
    status(summary);
    await reload();
    try { state.overview = await call('replica.overview'); render(); }
    catch (err) { if (frame.active()) frame.report(`操作已完成，但刷新总览失败：${message(err)}`); }
  }
  function unbind(replica) {
    confirmDialog('解除备副本绑定',[
      `解除「${replicaSpot(replica)}」的绑定。此副本的复制任务将被清除，物理数据保留。`
    ],async sub=>{
      await call('replica.unbind',{zoneId:item.zoneId,replicaId:replica.id}); sub.close(); await afterChange('已解除副本绑定，物理数据已保留。');
    },{label:'解除绑定',danger:true,nested:true});
  }
  function retryDead() {
    confirmDialog('重试死信任务',[`将「${zoneName(item)}」的死信复制任务重新入队。`],async sub=>{
      const report=await call('replica.retry-dead',{zoneId:item.zoneId}); sub.close(); await afterChange(`已重新入队 ${count(report.retriedCount)} 项死信任务。`);
    },{label:'重试死信',nested:true});
  }
  function reconcile() {
    confirmDialog('对账与自愈',[
      `对账以「${zoneName(item)}」主文件区为准，将不一致对象加入修复队列。备副本独有的对象可能被删除。`,
      '如果主文件区数据损坏、丢失或意外变空，请先从备节点恢复主节点，不要先对账。'
    ],async sub=>{
      const report = await call('replica.reconcile',{zoneId:item.zoneId}); sub.close();
      const failures = array(report.failures);
      await afterChange(`检查副本 ${count(report.checkedReplicaCount)}，比较对象 ${count(report.comparedObjectCount)}；修复 ${count(report.repairTasksQueued)}，删除 ${count(report.deleteTasksQueued)}，失败 ${failures.length}。`,failures);
    },{label:'以主文件区对账',danger:true,nested:true});
  }
  function recover(replica) {
    const sub=dialogFrame('警告：备副本 → 主文件区',{nested:true});
    const sha=checkbox(true), acknowledged=checkbox();
    sub.content.append(note('此操作从备副本写入主文件区，不会覆盖已有冲突对象。'),note(`来源（备）：${replicaSpot(replica)}`),note(`目标（主）：${item.datasourceName || item.datasourceId} / ${item.physicalName || '—'}`),entry('使用 SHA-256 校验',sha),entry('我已核对恢复方向和目标',acknowledged));
    const save=sub.save('确认回迁',async()=>{
      if (!acknowledged.checked) throw new Error('请先确认来源和目标。');
      const report=await call('replica.recover',{
        zoneId:item.zoneId,expectedDatasourceId:replica.replicaDatasourceId,expectedPhysicalName:replica.replicaPhysicalName,
        body:{replicaId:replica.id,verifySha256:sha.checked}
      });
      sub.close(); const failures=array(report.failures);
      await afterChange(`回迁成功 ${count(report.successCount)}，跳过 ${count(report.skippedCount)}，失败 ${failures.length}；已复制 ${bytes(report.bytesCopied)}。`,failures);
    },{danger:true,disabled:true});
    acknowledged.addEventListener('change',()=>save.disabled=!acknowledged.checked);
  }
  updateTabs(); void reload();
}
function replicaEditor(item, replica, afterChange) {
  const frame=dialogFrame(replica?'编辑备副本':'绑定备副本',{nested:true});
  const sourceChoices=sourceOptions(s=>s.id !== item.datasourceId && (s.enabled && !s.readOnly || s.id === replica?.replicaDatasourceId));
  if (replica && !sourceChoices.some(([id])=>id === replica.replicaDatasourceId)) sourceChoices.unshift([replica.replicaDatasourceId,replica.replicaDatasourceName || replica.replicaDatasourceId]);
  const ds = choice(sourceChoices,replica?.replicaDatasourceId);
  const physical=input('text',replica?.replicaPhysicalName || item.physicalName || '',{required:true,maxLength:255});
  const sync=choice([['ASYNC','异步 (ASYNC)'],['SYNC','同步 (SYNC)']],replica?.syncMode);
  const priority=input('number',replica?.priority ?? 0,{required:true,min:'0',max:'2147483647',step:'1'});
  const enabled=checkbox(replica?.enabled ?? true), agree=checkbox();
  const hasMoved=()=>replica && (ds.value !== replica.replicaDatasourceId || physical.value.trim() !== replica.replicaPhysicalName);
  const moveWarning=entry('确认变更位置并清空历史任务',agree);
  function updateWarning() { moveWarning.hidden=!hasMoved(); agree.required=!!hasMoved(); if (moveWarning.hidden) agree.checked=false; }
  ds.addEventListener('change',updateWarning); physical.addEventListener('input',updateWarning); updateWarning();
  frame.content.append(entry('副本数据源',ds),entry('副本物理名称',physical),entry('同步模式',sync),entry('优先级',priority),entry('启用',enabled),moveWarning);
  if (!sourceChoices.length) frame.content.append(note('没有可用的备用数据源。请先新增或启用一个可写数据源。'));
  if (replica) frame.content.append(note('更换副本位置会清空该副本的复制任务和同步历史，但会保留原位置的物理数据。'));
  frame.save('保存',async()=>{
    if (!ds.value) throw new Error('请选择副本数据源。');
    const body={replicaDatasourceId:ds.value,replicaPhysicalName:mustText(physical,'副本物理名称'),syncMode:sync.value,priority:Number(priority.value),enabled:enabled.checked};
    const params={zoneId:item.zoneId,body};
    if (replica) params.replicaId=replica.id;
    await call(replica ? 'replica.update' : 'replica.bind',params);
    frame.close(); await afterChange('已保存备副本。');
  },{disabled:!sourceChoices.length});
}
