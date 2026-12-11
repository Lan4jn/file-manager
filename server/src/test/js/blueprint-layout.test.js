const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');

const root = resolve(__dirname, '../../main/resources/static');
const html = readFileSync(resolve(root, 'index.html'), 'utf8');
const css = readFileSync(resolve(root, 'css/workspace-blueprint-layout.css'), 'utf8');
const filesCss = readFileSync(resolve(root, 'css/workspace-files.css'), 'utf8');
const overviewCss = readFileSync(resolve(root, 'css/workspace-overview.css'), 'utf8');
const files = html.slice(html.indexOf('<!-- File Manager -->'), html.indexOf('<!-- Shares -->'));
const buckets = html.slice(html.indexOf('<!-- 文件区管理 -->'), html.indexOf('<!-- File Manager -->'));

test('登录使用双区、四项能力说明，并保留真实登录和安全提示', () => {
    const login = html.slice(html.indexOf('<!-- Login Page -->'), html.indexOf('<!-- Main App -->'));
    assert.match(login, /<main v-if="!isLoggedIn" class="login"/);
    assert.match(login, /class="login-story"[\s\S]*class="feat"[\s\S]*class="login-panel"/);
    for (const feature of ['多源文件区', '加密存储', '公开分享', 'Agent 控制台']) assert.ok(login.includes(feature), feature);
    for (const binding of ['@submit.prevent="handleLogin"', 'v-model="loginForm.username"',
        'v-model="loginForm.password"', 'v-if="clientCertEnabled"', '@click="handleCertLogin"',
        'v-if="showHttpsNotice"', ':href="httpsSuggestionUrl"', '@click="toggleTheme"']) {
        assert.ok(login.includes(binding), binding);
    }
    assert.doesNotMatch(login, /演示账户|模拟登录|请输入 demo/);
    const shell = readFileSync(resolve(root, 'css/workspace-shell.css'), 'utf8');
    assert.match(shell, /\.login\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1\.1fr\)\s+minmax\(0,\s*1fr\)/);
    assert.match(shell, /\.feat\s*\{[^}]*grid-template-columns:\s*repeat\(2,/);
    assert.match(shell, /@media\s*\(max-width:\s*900px\)[\s\S]*\.login\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/);
});

test('工作台最近与收藏同主栏，提醒独立为副栏', () => {
    assert.match(html, /class="workbench-directories"\s*>\s*<section\b[^>]*class="workbench-panel workbench-panel--recent"[\s\S]*?workbenchOverview\.recentDirectories[\s\S]*?<\/section>\s*<section\b[^>]*class="workbench-panel workbench-panel--favorites"[\s\S]*?workbenchOverview\.favoriteDirectories[\s\S]*?<\/section>\s*<\/div>\s*<section class="workbench-panel workbench-reminders"/);
});

test('总览四项 KPI 在同一个细框统计带内分隔，窄屏换成两行', () => {
    assert.match(overviewCss, /\.workspace-overview__kpis\s*\{[^}]*repeat\(4,[^}]*border:\s*1px solid var\(--line\)/);
    assert.match(overviewCss, /\.workspace-overview__kpi\s*\{[^}]*border-inline-end:\s*1px solid var\(--line\)/);
    assert.match(overviewCss, /\.workspace-overview__kpi[^{}]*strong\s*\{[^}]*font-size:\s*28px/);
    assert.match(overviewCss, /\.workspace-overview__kpis\s*\{[^}]*repeat\(2,/);
});

test('工作台最近与收藏使用独立薄边框卡片，不把副栏并入主栏', () => {
    assert.match(overviewCss, /\.workbench-directories\s*\{[^}]*gap:/);
    assert.match(overviewCss, /\.workbench-panel\s*\{[^}]*border:\s*1px solid var\(--line\)[^}]*background:\s*var\(--panel\)/);
    assert.match(overviewCss, /\.workbench-grid\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)\s+320px/);
});

test('工作台宽屏最近目录使用双列，收藏目录保持整行清单', () => {
    assert.match(html, /class="workbench-directory-list workbench-directory-list--recent"\s*>[\s\S]*?v-for="item in workbenchOverview\.recentDirectories"/);
    assert.match(html, /class="workbench-directory-list workbench-directory-list--favorites"\s*>[\s\S]*?v-for="item in workbenchOverview\.favoriteDirectories"/);
    assert.match(overviewCss, /@media \(min-width: 901px\)\s*\{\s*[^{}]*\.workbench-directory-list--recent\s*\{[^}]*grid-template-columns:\s*repeat\(2,\s*minmax\(0,\s*1fr\)\)/);
    assert.doesNotMatch(overviewCss, /\.workbench-directory-list--favorites\s*\{[^}]*grid-template-columns/);
});

test('桌面文件区表格优先保留身份与来源宽度，紧凑统计列放入独立薄边框卡片', () => {
    const columns = [...buckets.matchAll(/<el-table-column\b[^>]*>/g)].map(([tag]) => tag);
    assert.equal(columns.length, 7);
    assert.match(columns[0], /label="文件区"[^>]*min-width="\d+"/);
    assert.match(columns[1], /label="来源 \/ 驱动"[^>]*min-width="\d+"/);
    assert.match(columns[2], /label="访问权限"/);
    assert.match(overviewCss, /\.bucket-stats-card\s*\{[^}]*border:\s*1px solid var\(--line\)/);
});

test('更多控制导航与次要动作，真实命令只绑定一次', () => {
    assert.ok(/aria-controls="file-toolbar-overflow"[\s\S]*id="file-toolbar-overflow"[\s\S]*class="nav-buttons"[\s\S]*class="action-buttons"/.test(files), '没有复用导航与操作的更多面板');
    for (const click of ['goBack', 'goForward', 'goUp', 'refreshFiles', 'openUploadDialog', 'showFolderDialog = true', 'toggleCurrentDirectoryFavorite', 'batchShare', 'batchDownload', 'batchMove', 'batchCopy', 'batchDelete']) {
        assert.equal(files.split(`@click="${click}"`).length - 1, 1, click);
    }
    assert.match(files, /:disabled="!canGoBack"/);
    assert.match(files, /:disabled="!canGoForward"/);
    assert.match(files, /ref="pathEditInputRef"[\s\S]*@keydown\.enter="confirmPathEdit"[\s\S]*@keydown\.esc="cancelPathEdit"[\s\S]*@blur="confirmPathEdit"/);
});

test('窄屏文件行在同一行卡保留名称、元数据和操作', () => {
    assert.ok(/class="[^"\n]*blueprint-file-table/.test(files), '缺少独立文件列表布局');
    assert.match(filesCss, /@container\s*\(max-width:\s*759px\)[\s\S]*?grid-template-areas:\s*"select name ops"\s*"\. size ops"\s*"\. date ops"/);
    assert.match(html, /tokens\.css\?v=build162[\s\S]*workspace-theme\.css\?v=build162[\s\S]*workspace-files\.css\?v=build162/);
});

test('更多从工具栏外收到 Escape、点击后关闭，离开文件页后解绑', () => {
    assert.ok(html.includes('workspace-file-toolbar.js'), '未加载文件工具栏的关闭控制');
    const win = new EventTarget();
    const vm = require('node:vm');
    vm.runInNewContext(readFileSync(resolve(root, 'js/workspace-file-toolbar.js'), 'utf8'), { window: win, AbortController });
    let focusCount = 0;
    const summary = { focus: () => { focusCount++; } };
    const details = { open: true, firstElementChild: summary, getClientRects: () => [1] };
    const panel = new EventTarget();
    const toolbar = {
        ownerDocument: { defaultView: win },
        querySelector: (selector) => selector === '.file-toolbar-more' ? details : panel,
        contains: (target) => target === summary,
    };
    const send = (node, type, data) => node.dispatchEvent(Object.assign(new Event(type, { cancelable: true }), data));
    win.WorkspaceFileToolbar.mount(toolbar);
    assert.equal(send(win, 'keydown', { key: 'Escape' }), false);
    assert.equal(details.open, false);
    assert.equal(focusCount, 1);
    details.open = true;
    win.matches = (selector) => selector === '.path-edit-input-native';
    assert.equal(send(win, 'keydown', { key: 'Escape' }), true, '地址编辑的 Escape 必须继续传给原绑定');
    assert.equal(details.open, false);
    assert.equal(focusCount, 1);
    win.matches = () => false;
    details.open = true;
    assert.equal(send(win, 'pointerdown'), true, '外部点击不能被吞掉');
    assert.equal(details.open, false);
    assert.equal(focusCount, 1, '外部点击不抢焦');
    details.open = true;
    panel.closest = () => null;
    send(panel, 'click');
    assert.equal(details.open, true);
    panel.closest = () => ({});
    send(panel, 'click');
    assert.equal(details.open, false);
    assert.equal(focusCount, 2);
    win.WorkspaceFileToolbar.unmount(toolbar);
    details.open = true;
    send(win, 'keydown', { key: 'Escape' });
    assert.equal(details.open, true, '卸载后不再拦截全局事件');
});

test('提醒副栏不继承旧模板的整行跨列', () => {
    assert.match(overviewCss, /\.workbench-grid\s+\.workbench-reminders\s*\{[^}]*grid-column:\s*auto/);
});

test('文件大小与日期单独使用不换行的数值样式', () => {
    for (const prop of ['size', 'uploadTime']) {
        assert.match(files, new RegExp(`prop="${prop}"[^>]*class-name="file-row-number"`));
    }
    assert.match(filesCss, /\.file-row-number\)?\s+\.cell\s*\{[^}]*white-space:\s*nowrap/);
});

test('布局样式包含 1920px 宽屏规则', () => {
    assert.match(css, /@media\s*\(\s*min-width\s*:\s*1920px\s*\)\s*\{/);
});
