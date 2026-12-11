const { before, describe, test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const staticDir = path.resolve(__dirname, '../../main/resources/static');

describe('目录历史栈', () => {
    let history;
    before(() => {
        history = require(path.join(staticDir, 'js/folder-history-helpers.js'));
    });

    test('第一次进入子目录即可后退到桶根目录', () => {
        const initial = history.createHistoryState();
        const state = history.pushHistory(initial, ' team-documents ', '', 'team-documents', '项目文档/');

        assert.deepEqual(initial, { entries: [], index: -1 });
        assert.equal(history.canStepBack(state), true);
        const back = history.stepBack(state);
        assert.deepEqual(back.target, { bucket: 'team-documents', folder: '' });
        assert.equal(back.state.index, 0);
        assert.equal(history.stepBack(back.state).target, null);
    });

    test('后退后可以前进到原来的目录', () => {
        const root = history.seedHistory(history.createHistoryState(), 'team-documents', '');
        const state = history.pushHistory(root, 'team-documents', '', 'team-documents', '项目文档/');
        const back = history.stepBack(state);
        assert.equal(history.canStepForward(back.state), true);

        const forward = history.stepForward(back.state);
        assert.deepEqual(forward.target, { bucket: 'team-documents', folder: '项目文档/' });
        assert.equal(forward.state.index, 1);
        assert.equal(history.stepForward(forward.state).target, null);
    });

    test('后退后跳转到新目录会截断原前进分支', () => {
        const root = history.seedHistory(history.createHistoryState(), 'team-documents', '');
        const old = history.pushHistory(root, 'team-documents', '', 'team-documents', '旧目录/');
        const back = history.stepBack(old);
        const next = history.pushHistory(back.state, 'team-documents', '', 'team-documents', '新目录/');

        assert.deepEqual(next, {
            entries: [{ bucket: 'team-documents', folder: '' }, { bucket: 'team-documents', folder: '新目录/' }],
            index: 1
        });
        assert.equal(history.canStepForward(next), false);
        assert.equal(history.stepForward(back.state).target.folder, '旧目录/');
    });

    test('重复跳转同一目录不增加历史项，也不截断前进分支', () => {
        const root = history.seedHistory(history.createHistoryState(), 'team-documents', '');
        const child = history.pushHistory(root, 'team-documents', '', 'team-documents', '项目文档/');
        const back = history.stepBack(child).state;
        const duplicate = history.pushHistory(back, 'team-documents', '', ' team-documents ', null);

        assert.equal(duplicate.index, 0);
        assert.equal(duplicate.entries.length, 2);
        assert.deepEqual(history.stepForward(duplicate).target, { bucket: 'team-documents', folder: '项目文档/' });
    });

    test('跨桶后退和前进都会恢复桶名与路径', () => {
        const start = history.seedHistory(history.createHistoryState(), ' team-documents ', '项目文档/');
        const next = history.pushHistory(start, 'team-documents', '项目文档/', 'release-archive', '验收材料/');
        const back = history.stepBack(next);
        assert.deepEqual(back.target, { bucket: 'team-documents', folder: '项目文档/' });
        assert.deepEqual(history.stepForward(back.state).target, { bucket: 'release-archive', folder: '验收材料/' });
    });

    test('忽略空桶名，并保留目录名中的空格', () => {
        const initial = history.createHistoryState();
        assert.deepEqual(history.seedHistory(initial, '  ', '目录/'), { entries: [], index: -1 });
        assert.equal(history.canStepForward(initial), false);
        const state = history.seedHistory(initial, 'team-documents', ' 名称带空格 /');
        assert.strictEqual(history.pushHistory(state, 'team-documents', ' 名称带空格 /', '  ', '无效/'), state);
        assert.deepEqual(state.entries, [{ bucket: 'team-documents', folder: ' 名称带空格 /' }]);
    });
});

test('index.html 在 app.js 前加载 build162 目录历史模块', () => {
    const html = fs.readFileSync(path.join(staticDir, 'index.html'), 'utf8');
    const helpers = html.indexOf('<script src="./js/folder-history-helpers.js?v=build162"></script>');
    const app = html.indexOf('<script src="./js/app.js?v=build162"></script>');
    assert.ok(helpers >= 0 && app > helpers, '目录历史模块应在 app.js 前加载');
});

const getNavigationBody = (name) => {
    const app = fs.readFileSync(path.join(staticDir, 'js/app.js'), 'utf8');
    const body = app.match(new RegExp(`^        const ${name} = .*? => \\{([\\s\\S]*?)^        \\};`, 'm'))?.[1];
    assert.ok(body, `缺少 ${name}`);
    return body;
};

for (const name of ['navigateToNode', 'applyPathNavigation']) {
    test(`${name} 追加历史而不清空现有历史栈`, () => {
        const body = getNavigationBody(name);
        assert.doesNotMatch(body, /folderHistory\.value\s*=\s*\[\s*\]|historyIndex\.value\s*=\s*-1/);
        assert.match(body, /\bpushFolderHistory\(/);
    });
}

test('地址栏拒绝已知不兼容的桶，不切换目录或追加历史', () => {
    const currentBucket = { value: 'team-documents' };
    const currentFolder = { value: '项目文档/' };
    const confirmPath = vm.runInNewContext(`(rawPath) => {${getNavigationBody('applyPathNavigation')}}`, {
        currentBucket, currentFolder,
        ...require(path.join(staticDir, 'js/file-zone-helpers.js')),
        bucketList: { value: [{ name: 'legacy-bucket', compatible: false }] },
        showBucketCompatibilityWarning: (name) => assert.equal(name, 'legacy-bucket'),
        pushFolderHistory: () => assert.fail('不兼容桶不得写入目录历史')
    });

    confirmPath('/legacy-bucket/归档/');
    assert.equal(currentBucket.value, 'team-documents');
    assert.equal(currentFolder.value, '项目文档/');
});
