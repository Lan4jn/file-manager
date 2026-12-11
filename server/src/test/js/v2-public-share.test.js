const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { runInNewContext } = require('node:vm');

const root = join(__dirname, '../../main/resources/static/');
const html = readFileSync(root + 'share.html', 'utf8');
const css = Array.from(html.matchAll(/<style>([\s\S]*?)<\/style>/g), match => match[1]).join('\n');

function brandGeometry(svg) {
    return {
        viewBox: svg.match(/viewBox="([^"]+)"/)?.[1],
        rect: svg.match(/<rect\b([^>]+)>/)?.[1].replace(/\s+fill="[^"]+"/, ''),
        path: svg.match(/<path\b([^>]+)>/)?.[1]
    };
}

test('公开分享顶栏和 favicon 沿用阶段 1 的 32×32 叠层几何并使用钴蓝', () => {
    const mainBrand = readFileSync(root + 'index.html', 'utf8').match(/<svg class="brand-mark-svg brand-icon"[\s\S]*?<\/svg>/)[0];
    const shareBrand = html.match(/<svg class="brand-mark-svg[^\"]*"[\s\S]*?<\/svg>/)[0];
    const favicon = readFileSync(root + 'favicon.svg', 'utf8');
    const expected = brandGeometry(mainBrand);

    assert.equal(expected.viewBox, '0 0 32 32');
    for (const [name, svg] of [['分享页', shareBrand], ['favicon', favicon]]) {
        assert.deepEqual(brandGeometry(svg), expected, name);
        assert.match(svg, /<rect\b[^>]*fill="#(?:1d4ed8|2457dd)"/, name);
        assert.match(svg, /<svg\b[^>]*width="32"[^>]*height="32"/, name);
    }
});

test('公开分享顶栏同时显示产品名和 2.0，并保留主题开关', () => {
    const header = html.match(/<header class="share-brand"[^>]*>([\s\S]*?)<\/header>/)[1];
    const left = header.match(/<div class="share-brand__left">([\s\S]*?)<\/div>/)[1];
    const text = left.replace(/<[^>]+>/g, '').replace(/\s+/g, ' ').trim();

    assert.match(text, /文件管理器\s*·\s*2\.0/);
    assert.match(header, /<button\b[^>]*id="shareThemeToggle"/);
});

test('提取码卡保留可访问名称，窄屏输入和提交按钮纵向排列', () => {
    const section = html.match(/<section id="verifyBlock"[\s\S]*?<\/section>/)[0];

    assert.match(section, /aria-labelledby="verifyHeading"/);
    assert.match(section, /<h2 id="verifyHeading">验证提取码<\/h2>/);
    assert.match(section, /<label for="password">提取码<\/label>/);
    assert.match(section, /<input id="password"[^>]*autocomplete="off"/);
    assert.match(section, /<button id="verifyBtn"[^>]*>验证并进入<\/button>/);
    assert.ok(/#verifyBlock\s*\{[^}]*width:\s*min\(100%,\s*420px\)[^}]*background:\s*var\(--surface-panel\)/.test(css), '验证卡宽度受限且使用主题面板');
    assert.ok(/@media \(max-width: 480px\)\s*\{[\s\S]*?#verifyBlock\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/.test(css), '390px 验证表单为可收缩单列');
});

test('打包按钮说明 ZIP 格式，并保留下载任务和最小化控制', () => {
    const button = html.match(/<button id="downloadAllBtn"[^>]*>([\s\S]*?)<\/button>/)[1];
    assert.match(button, /打包下载[\s\S]*?ZIP/);
    for (const id of ['singleActions', 'downloadBtn', 'refreshBtn', 'backBtn', 'shareDownloadCenter',
        'shareDownloadTaskList', 'shareDownloadMinimizeBtn', 'shareDownloadToggle']) {
        assert.ok(html.includes(`id="${id}"`), `保留 ${id}`);
    }
});

test('验证后目录文件显示字节大小和已有时间，缺省时间不显示占位值', async () => {
    const nodes = new Map();
    const node = () => ({
        children: [],
        classList: { add() {}, remove() {}, toggle() {} },
        addEventListener(event, callback) { this.listeners ??= {}; this.listeners[event] = callback; },
        appendChild(child) { this.children.push(child); }
    });
    const element = id => {
        if (!nodes.has(id)) nodes.set(id, node());
        return nodes.get(id);
    };
    const shareInfo = { fileName: '共享目录', displayPath: '/', expireTime: '2026-06-30', isFolder: true, hasPassword: true };
    const rows = [
        { fileName: '<report>.pdf', objectName: 'report.pdf', isFolder: false, size: 3072, uploadTime: '2026-06-18T14:00:00' },
        { fileName: 'notes.txt', objectName: 'notes.txt', isFolder: false, size: 12 }
    ];
    const requested = [];
    const axios = { get(path, { params }) {
        requested.push([path, { ...params }]);
        return Promise.resolve({ data: { code: 200, data: path === '/api/share/items' ? rows : shareInfo } });
    } };
    const script = Array.from(html.matchAll(/<script>([\s\S]*?)<\/script>/g), match => match[1])
        .find(source => source.includes('function renderItems('));
    runInNewContext(script, {
        window: { __APP_CONTEXT_PATH__: '/', location: { search: '?shareCode=demo' } },
        document: { getElementById: element, createElement: node },
        axios, URLSearchParams
    });
    const flush = () => new Promise(setImmediate);
    await flush();
    assert.deepEqual(requested, [['/api/share/access-info', { shareCode: 'demo' }]]);

    element('password').value = 'a1b2';
    element('password').listeners.keydown({ key: 'Enter' });
    await flush();
    assert.deepEqual(requested.slice(1), [
        ['/api/share/info', { shareCode: 'demo', password: 'a1b2' }],
        ['/api/share/items', { shareCode: 'demo', password: 'a1b2', path: '' }]
    ]);
    const entries = element('itemList').children.map(row => row.children[0].children.map(cell => cell.textContent));
    assert.deepEqual(entries, [
        ['<report>.pdf', '3.00 KB · 2026-06-18 14:00:00'],
        ['notes.txt', '12 B']
    ]);
});
