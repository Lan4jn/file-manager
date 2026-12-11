'use strict';
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const vm = require('node:vm');
const source = readFileSync(path.join(__dirname, 'web', 'dialogs.js'), 'utf8');

function fixture() {
  const changes = [], calls = [];
  let frame;
  const el = (tag, cls, text) => ({
    tag, cls, text, children: [], listeners: {}, value: '', dataset: {}, classList: {add() {}},
    append(...children) { this.children.push(...children); },
    replaceChildren(...children) { this.children = children; },
    setAttribute() {}, addEventListener(event, cb) { this.listeners[event] = cb; },
    fire(event) { this.listeners[event]?.(); },
    reportValidity() { return this.disabled || !this.required || !!this.value; },
  });
  const hint = '明文 HTTP（无 TLS）';
  const ctx = vm.createContext({
    URL, element: el, typeLabels: {FS:'FS', REMOTE_AGENT:'REMOTE_AGENT'},
    button: (text, _glyph, click) => ({text, click}),
    selectOptions(control, _values, selected) { control.value = selected; return control; },
    cleartextHint: hint, isCleartext: value => /^http:\/\//i.test(value.trim()),
    changeProfile(action, payload) { changes.push({action, payload}); },
    call(op, params) { calls.push({op, params}); },
    state: {}, clearData() {}, connect() {}, status() {}, formatPin: value => value,
    profile: () => ctx.state.profiles?.find(p => p.name === ctx.state.active),
    render() {}, fixZone() {},
    acceptProfiles(snapshot) { ctx.state.profiles = snapshot.profiles; },
  });
  vm.runInContext(source, ctx);
  ctx.dialogFrame = () => {
    frame = {
      content:el('div'), foot:el('div'),
      save(_label, cb) { this.submit = cb; return {}; },
      run(cb) { return cb(); }, active() { return true; }, close() {},
    };
    frame.foot.prepend = (...children) => frame.foot.children.unshift(...children);
    return frame;
  };
  const descendants = (node) => [node, ...(node.children || []).flatMap(descendants)];
  const field = label => descendants(frame.content).find(node => node.tag === 'label' && node.children[0]?.text === label).children[1].children[0];
  const warning = () => descendants(frame.content).find(node => node.text === hint);
  return {ctx, changes, calls, current:() => frame, field, warning};
}

test('host dialog warns before accepting a non-loopback HTTP profile', async () => {
  const f = fixture();
  f.ctx.hostDialog();
  f.field('档案名称').value = 'lan';
  const url = f.field('Agent 地址');
  url.value = 'http://agent.intranet:19091';
  url.fire('input');
  assert.equal(f.warning()?.hidden, false);
  f.field('管理令牌').value = 'test-only-token';
  await f.current().submit();
  assert.equal(f.changes[0].action, 'add');
  assert.equal(f.changes[0].payload.url, url.value);
  f.ctx.hostDialog({name:'lan',url:url.value,revision:'v1'});
  const updated = f.field('Agent 地址');
  updated.value = 'https://another.intranet:19091';
  updated.fire('input');
  assert.equal(f.warning()?.hidden, true);
  await assert.rejects(f.current().submit(), /令牌/);
  f.field('管理令牌').value = 'replacement-test-token';
  await f.current().submit();
  assert.equal(f.changes[1].action, 'edit');
  assert.equal(f.changes[1].payload.revision, 'v1');
  assert.ok(!Object.hasOwn(f.changes[1].payload, 'pin'));
});

test('HTTP public URL does not weaken the datasource HTTPS endpoint pin', async () => {
  const f = fixture();
  await f.ctx.datasourceDialog();
  const type = f.field('存储类型');
  type.value = 'REMOTE_AGENT';
  type.fire('change');
  f.field('数据源名称').value = 'remote';
  f.field('数据令牌').value = 'test-data-token';
  const endpoint = f.field('端点'), publicURL = f.field('公开地址'), pin = f.field('证书 SHA-256');
  endpoint.value = 'https://127.0.0.1:19091';
  endpoint.fire('input');
  publicURL.value = 'http://files.intranet/share';
  publicURL.fire('input');
  assert.equal(f.warning()?.hidden, false);
  assert.equal(pin.required, true);
  await assert.rejects(f.current().submit(), /证书/);
  pin.value = 'AB:'.repeat(31) + 'AB';
  pin.disabled = true; // dialogFrame.run temporarily disables enabled controls.
  await f.current().submit();
  assert.equal(f.calls[0].params.body.config.certSha256, pin.value);
  assert.equal(f.calls[0].params.body.config.publicUrl, publicURL.value);
  endpoint.value = 'http://agent.intranet:19091';
  endpoint.fire('input');
  assert.equal(pin.required, false);
  assert.equal(pin.disabled, true);
  await f.current().submit();
  assert.equal(f.calls[1].params.body.config.certSha256, '');
});

test('remote install submits a data Agent for the connected main node and refreshes its datasource list', async () => {
  const f = fixture();
  const target = {name:'main', revision:'main-rev'};
  Object.assign(f.ctx.state, {active:'main', profiles:[target], phase:'connected', info:{mainServerOnline:true}});
  const requests = [];
  f.ctx.request = async (route, payload) => {
    requests.push({route, payload});
    return {installed:true, registration:{status:'succeeded'}, logs:[]};
  };
  f.ctx.call = async op => { f.calls.push(op); return [{id:'new-remote'}]; };
  f.ctx.agentInstallDialog();
  f.field('SSH 目标').value = 'operator@node.lan';
  f.field('控制台本机 JAR 路径').value = '/tmp/agent.jar';
  f.field('数据根目录').value = '/srv/agent-data';
  await f.current().submit();
  assert.equal(requests[0].route, 'agent-install');
  assert.equal(requests[0].payload.profile, 'main');
  assert.equal(requests[0].payload.revision, 'main-rev');
  assert.equal(requests[0].payload.autoRegister, true);
  assert.equal(requests[0].payload.jar, '/tmp/agent.jar');
  assert.deepEqual(f.calls, ['datasource.list']);
  assert.equal(f.ctx.state.sources[0].id, 'new-remote');
});

test('control backfill requires a name and an explicit confirmation for that exact existing profile', async () => {
  const f = fixture();
  f.ctx.state.profiles = [{name:'existing', revision:'rev-existing'}, {name:'other', revision:'rev-other'}];
  const sent = [];
  f.ctx.request = async (_route, payload) => { sent.push(payload); return {installed:true, registration:{status:'skipped'}, logs:[]}; };
  f.ctx.agentInstallDialog();
  f.field('SSH 目标').value = 'operator@node.lan';
  f.field('控制台本机 JAR 路径').value = '/tmp/agent.jar';
  f.field('运行模式').value = 'control';
  f.field('运行模式').fire('change');
  const name = f.field('回填名称');
  await assert.rejects(f.current().submit(), /档案名称/);
  name.value = 'existing'; name.fire('input');
  await assert.rejects(f.current().submit(), /确认/);
  const confirm = f.field('确认更新同名档案');
  confirm.checked = true; confirm.fire('change');
  await f.current().submit();
  assert.equal(sent[0].profileName, 'existing');
  assert.equal(sent[0].replaceRevision, 'rev-existing');
  f.ctx.state.profiles[0].revision = 'rev-updated';
  await assert.rejects(f.current().submit(), /确认/);
  name.value = 'other'; name.fire('input');
  await assert.rejects(f.current().submit(), /确认/);
  assert.equal(sent.length, 1);
});

test('manual command uses the remote JAR path without auto-registering or requiring SSH', async () => {
  const f = fixture();
  const requests = [];
  f.ctx.request = async (route, payload) => { requests.push({route, payload}); return {command:'run install'}; };
  f.ctx.agentInstallDialog();
  f.field('目标机 JAR 路径').value = '/opt/agent.jar';
  f.field('数据根目录').value = '/var/lib/agent';
  await f.current().foot.children.find(b => b.text === '生成手动命令').click();
  assert.equal(requests[0].route, 'agent-install-cmd');
  assert.equal(requests[0].payload.jar, '/opt/agent.jar');
  assert.equal(requests[0].payload.ssh, undefined);
  assert.equal(requests[0].payload.autoRegister, undefined);
});
