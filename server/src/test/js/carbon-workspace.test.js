const { readFileSync } = require('node:fs');
const test = require('node:test');
const assert = require('node:assert/strict');
const { join } = require('node:path');
const root = join(__dirname, '../../main/resources/static');
const read = file => readFileSync(join(root, file), 'utf8');

test('主应用入口使用定稿的本地资源与纯色画布，不加载旧展示动效', () => {
    const html = read('index.html');
    assert.doesNotMatch(html, /vendor\/taste\/motion|m-enter|login-single-build/);
    const authorStyles = [...html.matchAll(/href="\.\/(css\/[^"?]+\.css)(?:\?[^" ]*)?"/g)]
        .map(([, file]) => file).filter(file => file !== 'css/element-plus.css');
    assert.ok(authorStyles.includes('css/workspace-files.css'));
    const css = authorStyles.map(read).join('\n');
    assert.doesNotMatch(css, /\.workspace-app\s+\.(?:header|login-container|login-entry|sidebar)\s*\{/);
    assert.doesNotMatch(css, /\.workspace-app\s+\.main-content\s*\{[^}]*background-image/);
    assert.doesNotMatch(html, /(?:src|href)="(?:https?:)?\/\//i);
    assert.doesNotMatch(css, /(?:linear|radial)-gradient\s*\(|backdrop-filter\s*:[^;{}]*\bblur\s*\(/i);
});

test('HTTP 登录总是提示风险，只有服务端启用 HTTPS 时才给出跳转', () => {
    const html = read('index.html');
    const login = html.slice(html.indexOf('<!-- Login Page -->'), html.indexOf('<!-- Main App -->'));
    const app = read('js/app.js');
    assert.match(app, /showHttpsNotice = computed\(\(\) => window\.location\.protocol === 'http:'\s*&&\s*\(!isLoggedIn\.value \|\| runtimeConfig\.value\.forceHttps\)\)/);
    assert.match(app, /canSuggestHttps = computed\(\(\) => Boolean\(runtimeConfig\.value\.forceHttps \|\| runtimeConfig\.value\.httpsPort\)\)/);
    assert.match(login, /<el-alert v-if="showHttpsNotice"[\s\S]*?<a v-if="canSuggestHttps" :href="httpsSuggestionUrl"/);
});

test('浮动传输入口避让桌面详情，移动端底部预留操作区', () => {
    const theme = read('css/workspace-theme.css');
    assert.match(theme, /:has\(\.file-workspace\.is-open\) \.transfer-center-shell\s*\{[^}]*inset-inline-end:[^}]*var\(--file-drawer-width\)/);
    assert.match(theme, /@media \(max-width: 900px\)[\s\S]*?\.workspace-main\s*\{[^}]*padding-block-end:\s*var\(--mobile-dock-height\)/);
    assert.match(theme, /@media \(max-width: 900px\)[\s\S]*?\.message-center-shell\s*\{[^}]*inset-inline:\s*var\(--space-3\) auto/);
});

test('定稿本机字体、4/6/8px 圆角与 Element Plus 细框覆盖按语义令牌定义', () => {
    const tokens = read('css/tokens.css');
    const theme = read('css/workspace-theme.css');
    assert.match(tokens, /--f-ui:\s*"PingFang SC","HarmonyOS Sans SC","Microsoft YaHei UI"/);
    assert.match(tokens, /--f-display:\s*"Bahnschrift","DIN Alternate"/);
    assert.match(tokens, /--r1:\s*4px/);
    assert.match(tokens, /--r2:\s*6px/);
    assert.match(tokens, /--r3:\s*8px/);
    assert.match(theme, /\.el-drawer\s*\{[^}]*border-inline-start:\s*1px solid var\(--line\)/);
    assert.match(theme, /\.el-dialog,\s*\n[^}]*border-radius:\s*var\(--r3\)/);
    assert.match(theme, /\.el-pagination[^{]*\{[^}]*flex-wrap:\s*wrap/);
    assert.match(theme, /\.el-dropdown__popper[^}]*border-radius:\s*var\(--r2\)/);
});
