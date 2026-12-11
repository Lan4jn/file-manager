const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { createContext, runInContext } = require('node:vm');

const root = join(__dirname, '../../main/resources/static/');
const html = readFileSync(root + 'index.html', 'utf8');
const zone = (zoneId, attributes) => ({ zoneId, displayName: zoneId.toUpperCase(), datasourceId: 'local', datasourceName: '默认存储', datasourceType: 'FS', ...attributes });
const local = zone('local');
const archive = zone('archive', { datasourceId: 'remote', datasourceName: '异地存储', datasourceType: 'REMOTE_AGENT', readOnly: true });
const rowA = { objectName: 'notes/report.pdf', fileName: 'report.pdf', size: 3072, uploadTime: '2026-06-18 14:00:00' };
const rowB = { objectName: 'notes/other.txt', fileName: 'other.txt', size: 12 };

function workspace(actions = ['LIST_FILE', 'DOWNLOAD', 'SHARE', 'BATCH'], dom = {}, viewport) {
    let setup, mount;
    const noop = () => {};
    const window = {
        location: { origin: 'https://files.example', pathname: '/', protocol: 'https:' },
        localStorage: { getItem: key => key === 'token' ? 'session-token' : null },
        matchMedia: () => ({ matches: false }), ...viewport
    };
    const context = createContext({
        window, URL, AbortController,
        axios: { create: () => ({ interceptors: { request: { use: noop }, response: { use: noop } }, get: path =>
            viewport && path !== '/file/list' ? new Promise(noop) : Promise.resolve({ code: 200, data: [] }) }) },
        document: { createElement: () => ({}), querySelector: () => null, addEventListener: noop, ...dom },
        createClientCertificateHelpers: () => ({}), StandardCertUi: { component: {} }, ElementPlusIconsVue: {},
        ElementPlus: { ElMessage: { warning: noop, error: noop } }
    });
    for (const script of ['vue.global.js', 'file-zone-helpers.js', 'folder-history-helpers.js', 'file-action-visibility-helpers.js']) {
        runInContext(readFileSync(root + 'js/' + script, 'utf8'), context);
    }
    context.Vue.createApp = component => { setup = component.setup; return { component: noop, use: noop, mount: noop }; };
    context.Vue.onMounted = callback => { mount = callback; };
    context.Vue.onUnmounted = noop;
    runInContext(readFileSync(root + 'js/app.js', 'utf8'), context);
    const app = setup();
    app.isLoggedIn.value = true;
    app.permissionInfo.value = {
        menuPermissions: ['MENU_FILES'], apiPermissions: ['API_FILE_BROWSE', 'API_FILE_OPERATE', 'API_SHARE_MANAGE'],
        bucketPermissions: [local, archive].map(item => ({ bucketName: item.zoneId, actions: [...actions] }))
    };
    app.bucketList.value = [local, archive];
    app.currentMenu.value = 'files';
    app.currentBucket.value = 'local';
    app.currentFolder.value = 'notes/';
    app.fileList.value = [rowA, rowB];
    if (viewport) mount();
    return app;
}

const plain = value => JSON.parse(JSON.stringify(value));

test('快捷入口只投影已加载且可浏览的文件区，且通过现有入口切换', () => {
    const app = workspace();
    app.bucketList.value = [...app.bucketList.value,
        zone('secret', { physicalPath: 'C:/private', accessKey: 'hidden' }),
        zone('invalid', { datasourceType: 'MINIO', compatible: false })];
    app.permissionInfo.value.bucketPermissions.push({ bucketName: 'unloaded', actions: ['LIST_FILE'] }, { bucketName: 'invalid', actions: ['LIST_FILE'] });
    assert.deepEqual(plain(app.zoneShortcutGroups.value), [
        { key: 'local', name: '默认存储', type: '原生目录 / LUKS 挂载', zones: [{ id: 'local', name: 'LOCAL', readOnly: false }] },
        { key: 'remote', name: '异地存储', type: '远程 Agent 存储', zones: [{ id: 'archive', name: 'ARCHIVE', readOnly: true }] }
    ]);
    app.openZoneShortcut('secret');
    assert.equal(app.currentBucket.value, 'local');
    app.openZoneShortcut('archive');
    assert.equal(app.currentBucket.value, 'archive');
    assert.equal(app.currentFolder.value, '');
    assert.deepEqual(plain(app.currentVolume.value), { name: 'ARCHIVE', source: '异地存储', type: '远程 Agent 存储', readOnly: true });
    app.permissionInfo.value.bucketPermissions = [];
    assert.equal(app.currentVolume.value, null);
    assert.equal(app.zoneShortcutGroups.value.length, 0);
});

test('详情绑定当前行的元数据，从原分享、重命名等动作继承权限和同步限制', async () => {
    const app = workspace();
    app.openFileDetail(rowA);
    assert.equal(app.fileDetail.value.fileName, 'report.pdf');
    assert.equal(app.describeFileType(rowA), 'PDF 文件');
    assert.deepEqual(Array.from(app.fileDetailActions.value, action => action.code).sort(), ['DOWNLOAD', 'PREVIEW', 'RENAME', 'SHARE']);
    app.runFileDetailAction('RENAME');
    assert.equal(app.showRenameDialog.value, true);
    assert.equal(app.renameState.value.sourcePath, 'notes/report.pdf');
    app.fileList.value = [{ ...rowA, syncing: true }, rowB];
    app.openFileDetail(app.fileList.value[0]);
    assert.ok(app.fileDetailActions.value.every(action => action.disabled));
    app.showRenameDialog.value = false;
    app.runFileDetailAction('RENAME');
    assert.equal(app.showRenameDialog.value, false);
    app.currentBucket.value = 'archive';
    app.fileList.value = [rowA];
    app.openFileDetail(rowA);
    assert.equal(app.currentVolume.value.readOnly, true);
    assert.ok(app.fileDetailActions.value.find(action => action.code === 'RENAME').disabled);
    app.permissionInfo.value.bucketPermissions[1].actions = ['LIST_FILE'];
    assert.equal(app.fileDetail.value, null);
    assert.deepEqual(Array.from(app.fileDetailActions.value), []);
    app.openFileDetail(rowA);
    assert.deepEqual(Array.from(app.fileDetailActions.value), []);
    app.permissionInfo.value.apiPermissions = ['API_FILE_OPERATE', 'API_SHARE_MANAGE'];
    assert.equal(app.fileDetail.value, null);
    assert.equal(app.currentVolume.value, null);
    assert.equal(app.zoneShortcutGroups.value.length, 0);
});

test('详情不随多选错指其他行，并在目录、页面、账号和可见文件集变化时清除', () => {
    const app = workspace();
    app.openFileDetail(rowA);
    app.handleSelectionChange([rowA, rowB]);
    assert.equal(app.fileDetail.value, null);
    app.openFileDetail(rowA);
    assert.equal(app.fileDetail.value, null);
    app.handleSelectionChange([rowB]);
    app.openFileDetail(rowA);
    assert.equal(app.fileDetail.value, null);
    app.handleSelectionChange([]);
    for (const leave of [() => { app.currentFolder.value = 'new/'; }, () => { app.currentMenu.value = 'workbench'; }, () => { app.isLoggedIn.value = false; }, () => { app.fileList.value = [rowB]; }]) {
        app.currentMenu.value = 'files';
        app.isLoggedIn.value = true;
        app.fileList.value = [rowA, rowB];
        app.openFileDetail(rowA);
        assert.equal(app.fileDetail.value.objectName, rowA.objectName);
        leave();
        assert.equal(app.fileDetail.value, null);
    }
});

test('关闭恢复触发键焦点，权限撤销时退出隐藏抽屉并聚焦主内容', async () => {
    const focused = [];
    const drawerClose = { focus: () => focused.push('drawer') };
    const main = { focus: () => focused.push('main') };
    const opener = { isConnected: true, focus: () => focused.push('trigger') };
    const els = { '.file-detail-close': drawerClose, '#main-content': main, '#file-detail-drawer': { contains: node => node === drawerClose } };
    const app = workspace(undefined, { activeElement: drawerClose, querySelector: selector => els[selector] || null });
    const nextRender = () => new Promise(setImmediate);
    app.openFileDetail(rowA, { currentTarget: opener });
    await nextRender();
    app.closeFileDetail();
    await nextRender();
    app.openFileDetail(rowA, { currentTarget: opener });
    await nextRender();
    app.permissionInfo.value.apiPermissions = [];
    await nextRender();
    assert.deepEqual(focused, ['drawer', 'trigger', 'drawer', 'main']);
});

test('缩窄窗口时让已打开的系统对话框优先于详情，不夺焦点', async () => {
    let narrow = false, resize;
    const focused = [];
    const drawerClose = { focus: () => focused.push('drawer') };
    const originalDialogButton = { focus: () => focused.push('dialog') };
    const dom = {
        activeElement: originalDialogButton,
        querySelector: selector => selector === '.file-detail-close' ? drawerClose : null,
        querySelectorAll: selector => selector.includes('.el-dialog') ? [{ getClientRects: () => [{}] }] : []
    };
    const app = workspace(undefined, dom, {
        matchMedia: query => ({ matches: query.includes('max-width') && narrow }),
        addEventListener: (name, callback) => { if (name === 'resize') resize = callback; }
    });
    app.openFileDetail(rowA);
    await new Promise(setImmediate);
    assert.equal(app.fileDetail.value.objectName, rowA.objectName);
    assert.deepEqual(focused, ['drawer']);
    narrow = true;
    resize();
    await new Promise(setImmediate);
    assert.equal(app.fileDetail.value, null);
    assert.equal(app.fileDetailModal.value, false);
    assert.deepEqual(focused, ['drawer']);
});

test('登录与主导航使用同款钴蓝 SVG，文件详情入口独立于名称和更多操作', () => {
    const login = html.match(/<main v-if="!isLoggedIn"[\s\S]*?<\/main>/)?.[0];
    const nav = html.match(/<aside class="sidebar"[\s\S]*?<\/aside>/)?.[0];
    const mark = /<svg[^>]*class="[^"]*brand-icon[^"]*"[\s\S]*?<\/svg>/;
    assert.match(login, /class="brand-version">2\.0/);
    assert.match(nav, /class="brand-version">2\.0/);
    assert.doesNotMatch(login, /<aside\b/);
    assert.equal(login.match(mark)?.[0], nav.match(mark)?.[0]);
    assert.match(login.match(mark)?.[0], /#204ca8/);
    const detailTrigger = html.match(/<button[^>]*class="file-detail-trigger"[\s\S]*?<\/button>/)?.[0];
    assert.match(detailTrigger, /@click\.stop="openFileDetail\(row, \$event\)"/);
    assert.match(detailTrigger, /<svg\b[^>]*aria-hidden="true"/, '详情使用本地 SVG，避免依赖图标注册表');
    assert.match(html, /class="file-name"[\s\S]*?@keydown\.enter\.prevent="handleFileNameClick\(row\)"/);
    assert.match(html, /class="file-detail-drawer"/);
    assert.match(html, /class="file-detail-backdrop"/);
    assert.match(html, /class="volume-rack"/);
});
