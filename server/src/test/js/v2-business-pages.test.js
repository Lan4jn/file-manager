const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');
const { runInNewContext } = require('node:vm');

const root = resolve(__dirname, '../../main/resources/static');
const html = readFileSync(resolve(root, 'index.html'), 'utf8');
const { Vue } = runInNewContext(readFileSync(resolve(root, 'js/vue.global.js'), 'utf8') + '\n;({ Vue });');
const content = html.slice(html.indexOf('<!-- Shares -->'), html.indexOf('</main>', html.indexOf('<!-- Config -->')));

function renderMetrics(label, state) {
    const fragment = [...content.matchAll(/<dl\b[^>]*>[\s\S]*?<\/dl>/g)]
        .map(([markup]) => markup)
        .find(markup => markup.includes(`aria-label="${label}"`));
    assert.ok(fragment, `缺少 ${label} 的摘要区`);
    // 无浏览器 DOM，且摘要片段不含 HTML 实体；保留原生 JavaScript 表达式。
    const metrics = Vue.compile(fragment, { decodeEntities: value => value })(state, []);
    const text = (node) => !node ? '' : typeof node.children === 'string' ? node.children : (node.children || []).map(text).join('');
    return Object.fromEntries(metrics.children.filter(node => node.type === 'div').map(({ children }) => [text(children[0]), text(children[1])]));
}

test('分享摘要区分筛选总数与本页提取码、浏览次数', () => {
    const state = {
        shareLoading: false,
        shareTotal: 47,
        shareList: [
            { targetType: 'PUBLIC', hasPassword: true, viewCount: 4 },
            { targetType: 'USER', hasPassword: false, viewCount: 9 },
            { targetType: 'PUBLIC', hasPassword: false, viewCount: null }
        ]
    };
    assert.deepEqual(renderMetrics('分享摘要', state), { '符合筛选的分享': '47', '本页有提取码': '1', '本页浏览次数': '13' });
    assert.deepEqual(renderMetrics('收件箱摘要', { inboxLoading: false, inboxTotal: 28, inboxUnreadCount: 3 }), {
        '符合筛选的消息': '28', '本页未读': '3'
    });
});

test('回收站摘要使用服务端汇总和当前选择', () => {
    const state = {
        trash: { state: { status: { supported: true, retentionDays: 14, itemCount: 37, totalStoredSize: 2048, totalPlainSize: 1024 } } },
        trashSelection: { count: 2 },
        formatSize: (bytes) => `${bytes} B`
    };
    const metrics = renderMetrics('回收站汇总', state);
    assert.equal(metrics['保留天数'], '14 天');
    assert.equal(metrics['条目数'], '37 项');
    assert.match(metrics['占用空间'], /2048 B.*1024 B/);
    assert.equal(metrics['已选项目'], '2 项');
});

test('日志摘要使用筛选总数，不冒充全量成功率', () => {
    const state = { auditLogLoading: false, auditLogTotal: 51, auditLogList: [{ success: true }, { success: true }, { success: false }] };
    assert.deepEqual(renderMetrics('审计日志摘要', state), { '命中记录': '51', '本页成功': '2', '本页失败': '1' });
    assert.deepEqual(renderMetrics('审计日志摘要', { ...state, auditLogLoading: true }), { '命中记录': '—', '本页成功': '—', '本页失败': '—' });
});

test('用户摘要区分已启用和登录封禁，二者可以重叠', () => {
    const state = { userLoading: false, userList: [{ enabled: true, locked: true }, { enabled: true, locked: false }, { enabled: false, locked: true }] };
    assert.deepEqual(renderMetrics('用户摘要', state), { '用户总数': '3', '已启用': '2', '登录封禁': '2' });
    assert.deepEqual(renderMetrics('用户摘要', { ...state, userList: [] }), { '用户总数': '0', '已启用': '0', '登录封禁': '0' });
});

test('六张业务列表使用有细边界和短行距的表格', () => {
    const tables = [...content.matchAll(/<el-table\s[^>]*>/g)].map(([tag]) => tag);
    assert.equal(tables.length, 6);
    for (const table of tables) {
        assert.match(table, /class="[^"]*\bbusiness-table\b/);
        assert.match(table, /\bsize="small"/);
    }
    const css = readFileSync(resolve(root, 'css/workspace-business.css'), 'utf8');
    assert.match(css, /\.workspace-app\s+\.business-table\s*\{[^}]*border:\s*1px solid var\(--border-default\)/);
    assert.match(css, /\.workspace-app\s+\.business-table\s+\.el-table__cell\s*\{[^}]*padding-block:\s*var\(--space-2\)/);
});

test('系统设置按实际表单分成双列，窄屏合并为一列', () => {
    assert.match(content, /class="business-settings-grid"[\s\S]*?<section[^>]+aria-labelledby="settings-file"[\s\S]*?saveFileConfig[\s\S]*?<\/section>\s*<div class="business-settings-stack">[\s\S]*?<section[^>]+aria-labelledby="settings-share"[\s\S]*?saveShareConfig[\s\S]*?<\/section>\s*<section[^>]+aria-labelledby="settings-download"[\s\S]*?saveShareConfig[\s\S]*?<\/section>/);
    const css = readFileSync(resolve(root, 'css/workspace-business.css'), 'utf8');
    assert.match(css, /\.business-settings-grid\s*\{[^}]*display:\s*grid\b[^}]*grid-template-columns:\s*minmax\(0, [^)]+\) minmax\(0, [^)]+\)/);
    assert.match(css, /@media\s*\(max-width:\s*\d+px\)\s*\{\s*\.workspace-app \.business-settings-grid\s*\{[^}]*grid-template-columns:\s*minmax\(0, 1fr\)/);
});
