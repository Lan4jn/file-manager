const assert = require('node:assert/strict');
const { existsSync, readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');

const root = resolve(__dirname, '../../main/resources/static');
const html = readFileSync(resolve(root, 'index.html'), 'utf8');
const files = html.slice(html.indexOf('<!-- File Manager -->'), html.indexOf('<!-- Shares -->'));
const cssPath = resolve(root, 'css/workspace-files.css');
const typesPath = resolve(root, 'js/workspace-file-types.js');

function fileTypes() {
    assert.ok(existsSync(typesPath), '缺少独立的文件分类模块');
    return require(typesPath);
}

test('卷头为不渐变的深蓝并展示真实卷上下文、只读提示和返回上级', () => {
    assert.ok(existsSync(cssPath), '缺少独立的文件页样式');
    const css = readFileSync(cssPath, 'utf8');
    const volumeRule = css.match(/\.volume\s*\{([^}]+)\}/)?.[1] || '';
    assert.match(volumeRule, /background:\s*#172d4c\s*;/i);
    assert.doesNotMatch(volumeRule, /gradient\(/);
    for (const binding of ['name', 'source', 'type', 'readOnly']) assert.match(files, new RegExp(`currentVolume\\.${binding}`));
    assert.match(files, /class="volume-rack"[\s\S]*?<\/svg>/);
    assert.match(files, /:disabled="!currentFolder"\s+@click="goUp"\s+aria-label="返回上级"/);
    assert.match(files, /role="status"[^>]*>只读文件区/);
});

test('两种文件视图使用同样的文件数据、选择及详情入口', () => {
    for (const label of ['搜索当前目录', '排序方式', '列表视图', '网格视图']) assert.ok(files.includes(`aria-label="${label}"`), label);
    assert.match(files, /class="blueprint-file-table"\s+:data="fileList"/);
    assert.match(files, /v-for="row in fileList"[^>]*class="file-grid-card"/);
    assert.equal([...files.matchAll(/@change="toggleFileSelection\(row, \$event\.target\.checked\)"/g)].length, 2);
    assert.equal([...files.matchAll(/@click\.stop="openFileDetail\(row, \$event\)"/g)].length, 2);
    assert.match(files, /aria-label="全选当前结果"[^>]+:indeterminate\.prop="someVisibleFilesSelected"/);
    assert.match(files, /id="file-detail-drawer"[\s\S]*?:aria-modal="fileDetailModal \? 'true' : undefined"/);
});

test('文件分类识别大小写、复合扩展名和 MIME 兜底，未知类型不会误归为文档', () => {
    const { describe } = fileTypes();
    for (const [row, expected] of [
        [{ isFolder: true, fileName: 'name.pdf' }, 'DIR'], [{ fileName: '方案.DoCx' }, 'DOC'],
        [{ fileName: 'report.PDF' }, 'PDF'], [{ fileName: 'report.csv' }, 'XLS'],
        [{ fileName: 'layout.tsx' }, 'CODE'], [{ fileName: 'img.AVIF' }, 'IMG'],
        [{ fileName: 'test.tar.gz' }, 'ZIP'], [{ fileName: 'box.NX', contentType: 'image/png' }, 'FILE'],
        [{ fileName: 'box.DXF' }, 'CAD'], [{ fileName: '.gitignore' }, 'CODE'],
        [{ fileName: 'image', contentType: 'image/png; charset=utf-8' }, 'IMG'],
        [{ fileName: 'document.xyz', contentType: 'application/octet-stream' }, 'FILE'],
        [{ fileName: 'PDF' }, 'FILE'], [{ fileName: '.pdf' }, 'FILE'], [{}, 'FILE'],
    ]) assert.equal(describe(row).code, expected, row.fileName);
    const css = readFileSync(cssPath, 'utf8');
    assert.equal(new Set(['DIR', 'DOC', 'PDF', 'XLS', 'CODE', 'IMG', 'ZIP', 'CAD', 'FILE'].map(code => {
        const color = css.match(new RegExp(`data-file-type="${code}"[^}]*--file-type-ink:\\s*(#[0-9a-f]{6})`, 'i'))?.[1];
        assert.ok(color, `${code} 缺少颜色`);
        return color;
    })).size, 9, '九类应有可区分的色标');
});

test('当前目录检索跨页匹配，按相同排序分页且不修改原始数据', () => {
    const { searchPage } = fileTypes();
    const rows = [
        { fileName: 'Big.PDF', objectName: 'docs/Big.PDF', size: 200 },
        { fileName: 'pdf collection', objectName: 'docs/pdf collection/', isFolder: true },
        { fileName: 'Other', objectName: 'docs/Other', size: 30 },
        { fileName: 'small.pdf', objectName: 'docs/small.pdf', size: 5 },
    ];
    assert.deepEqual(searchPage(rows, { query: ' pdf ', sortBy: 'size', order: 'desc', folderFirst: false, page: 1, size: 2 }),
        { items: [rows[0], rows[3]], total: 3 });
    assert.deepEqual(searchPage(rows, { query: 'PDF', sortBy: 'name', order: 'asc', folderFirst: true, page: 2, size: 1 }),
        { items: [rows[0]], total: 3 });
    assert.deepEqual(searchPage(rows, { query: 'docs/', page: 1, size: 1 }), { items: [], total: 0 });
    assert.equal(rows[0].fileName, 'Big.PDF');
});

test('上传文件夹先计划父目录创建，保留实际文件的相对目标', () => {
    const { planFolderUpload } = fileTypes();
    const deep = { name: 'file.txt', webkitRelativePath: '目录/子级/三级/file.txt' };
    const direct = { name: '报告.pdf', webkitRelativePath: '目录/报告.pdf' };
    const second = { name: 'image.png', webkitRelativePath: '目录/子级/image.png' };
    assert.deepEqual(planFolderUpload([deep, direct, second]), {
        directories: ['目录', '目录/子级', '目录/子级/三级'],
        items: [{ raw: deep, folder: '目录/子级/三级/' }, { raw: direct, folder: '目录/' }, { raw: second, folder: '目录/子级/' }]
    });
});

test('上传目录拒绝绝对路径、跨目录、非法分段、重名及伪造文件名', () => {
    const { planFolderUpload } = fileTypes();
    for (const path of ['file.txt', '/root/file.txt', '../file.txt', 'root/../file.txt', 'root/./file.txt', 'root//file.txt', 'root/ /file.txt', 'C:/root/file.txt', 'root\\folder/file.txt', 'root/a\u0000/file.txt', 'root/other.txt']) {
        assert.throws(() => planFolderUpload([{ name: 'file.txt', webkitRelativePath: path }]), /路径/, path);
    }
    const file = { name: 'file.txt', webkitRelativePath: 'root/file.txt' };
    assert.throws(() => planFolderUpload([file, file]), /路径/);
});
