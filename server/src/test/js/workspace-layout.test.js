const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const { join } = require('node:path');
const root = join(__dirname, '../../main/resources/static/');
const html = fs.readFileSync(root + 'index.html', 'utf8');
const app = fs.readFileSync(root + 'js/app.js', 'utf8');

test('workspace uses a full-height rail and 56px topbar, with an accessible drawer through 900px', () => {
    assert.match(html, /<div v-else class="app[^"\n]*"[^>]*>\s*<aside[^>]+id="workspace-navigation"/);
    assert.match(html, /<\/aside>[\s\S]*class="workspace-main"[\s\S]*<header class="topbar"[\s\S]*<main[^>]+id="main-content"/);
    assert.ok(html.includes('href="#main-content"'));
    assert.ok(html.includes('aria-controls="workspace-navigation"'));
    assert.match(html, /:aria-expanded="isNarrowFileWorkspace \? navigationOpen : !navigationCollapsed"/);
    assert.ok(html.includes('workspace-nav-backdrop'));
    const shell = fs.readFileSync(root + 'css/workspace-shell.css', 'utf8');
    assert.match(shell, /\.app\s*\{[^}]*grid-template-columns:\s*248px\s+minmax\(0,\s*1fr\)/);
    assert.match(shell, /\.app\.collapsed\s*\{[^}]*grid-template-columns:\s*60px\s+minmax\(0,\s*1fr\)/);
    assert.match(shell, /\.workspace-main\s*\{[^}]*grid-template-rows:\s*56px\s+minmax\(0,\s*1fr\)/);
    assert.match(shell, /@media\s*\(max-width:\s*900px\)[\s\S]*\.side\s*\{[^}]*position:\s*fixed/);
});

test('workspace keeps zone names logical and retains the gated system and identity actions', () => {
    const side = html.match(/<aside[^>]+id="workspace-navigation"[\s\S]*?<\/aside>/)?.[0] || '';
    assert.match(side, /v-for="group in zoneShortcutGroups"[\s\S]*{{ group.name }}[\s\S]*@click="openZoneShortcut\(zone.id\)"[\s\S]*{{ zone.name }}[\s\S]*v-if="zone.readOnly"/);
    assert.doesNotMatch(side, /{{ group\.type }}|{{ zone\.id }}|physicalPath|accessKey/);
    assert.match(side, /class="side-system"[\s\S]*canAccessMenu\(menu\)[\s\S]*handleMenuSelect\(menu\)/);
    assert.match(side, /class="side-foot"[\s\S]*@command="handleCommand"[\s\S]*command="profile"[\s\S]*v-if="clientCertEnabled" command="cert-mgmt"[\s\S]*command="logout"/);
    const topbar = html.match(/<header class="topbar"[\s\S]*?<\/header>/)?.[0] || '';
    for (const item of ['currentViewTitle', 'currentVolume.name', 'currentFolder', 'toggleTheme',
        'showVersionDialog', 'canOpenDiagnostics', 'showDiagnosticsDialog', 'showHelpDialog', '网络在线', '网络离线']) {
        assert.ok(topbar.includes(item), item);
    }
});

test('workspace actions keep their real business bindings', () => {
    for (const binding of ['@click="openUploadDialog"', '@click="batchShare"', '@click="batchDownload"', '@click="batchDelete"', 'v-model="shareForm.targetType"', 'v-model="showDiagnosticsDialog"']) assert.ok(html.includes(binding), binding);
});

test('interface fonts and Phosphor icons are local, licensed and loaded', () => {
    const font = root + 'fonts/geist-latin-variable.woff2';
    assert.ok(fs.existsSync(font), 'local Geist font');
    assert.equal(fs.readFileSync(font).subarray(0,4).toString(), 'wOF2');
    assert.ok(fs.existsSync(root + 'fonts/OFL.txt'));
    assert.ok(fs.existsSync(root + 'vendor/phosphor-LICENSE.txt'));
    assert.ok(html.includes('./js/workspace-icons.js'));
    assert.ok(fs.readFileSync(root + 'js/workspace-icons.js','utf8').includes('Phosphor'));
});

test('Phosphor registry covers all dynamic file actions and keyboard names are retained', () => {
    const vm = require('node:vm');
    const sandbox = {window: {Vue: {}}};
    vm.runInNewContext(fs.readFileSync(root+'js/workspace-icons.js','utf8'), sandbox);
    const registry = sandbox.window.ElementPlusIconsVue;
    const actionSource=fs.readFileSync(root+'js/file-action-visibility-helpers.js','utf8');
    for(const [,name] of actionSource.matchAll(/icon: '([^']+)'/g)) assert.ok(registry[name], name);
    assert.ok(html.includes(':aria-label="action.label"'));
    assert.ok(html.includes("<dots-three-vertical"));
    assert.ok(html.includes("<chat-circle"));
    assert.match(html, /<el-table-column prop="fileName" label="文件名称" min-width="\d+"/);
    assert.ok(html.includes('@keydown.enter.prevent="handleFileNameClick(row)"'));
    assert.ok(html.includes('@keydown.space.prevent="handleFileNameClick(row)"'));
    assert.match(html, /<button type="button" class="file-name file-grid-name"[^>]*@click="handleFileNameClick\(row\)"/);
});

test('workspace loads its shell stylesheet and retains entry and management semantics', () => {
    const share=fs.readFileSync(root+'share.html','utf8');
    for(const doc of [html,share]) {
        assert.ok(doc.includes('<html lang="zh-CN"'));
        assert.ok(doc.includes('name="site-kind" content="software"'));
    }
    assert.ok(share.includes('vendor/taste/motion/motion.css'));
    assert.ok(share.includes('workspace-motion.js'));
    assert.match(html, /href="\.\/css\/workspace-shell\.css\?v=build\d+"/);
    assert.ok(html.includes('class="login-panel"'));
    assert.ok(html.includes(':data-page="currentMenu"'));
    for(const page of ['buckets','shares','audit','users','roles','settings']) assert.ok(html.includes('page-content--'+page),page);
    for(const file of ['host-grotesk','jetbrains-mono']) assert.equal(fs.readFileSync(root+'fonts/'+file+'-latin-variable.woff2').subarray(0,4).toString(),'wOF2');
});

test('Chinese Select placeholders do not leak translation keys into file and paging controls', () => {
    assert.ok(app.includes('...window.ElementPlusLocaleZhCn?.el'));
    assert.ok(html.indexOf('./vendor/element-plus/zh-cn.js') < html.indexOf('./js/app.js'));
    const sandbox={};require('node:vm').runInNewContext(fs.readFileSync(root+'vendor/element-plus/zh-cn.js','utf8'),sandbox);
    assert.equal(sandbox.ElementPlusLocaleZhCn.el.table.emptyText,'暂无数据');
    assert.equal(sandbox.ElementPlusLocaleZhCn.el.select.placeholder,'请选择');
});
