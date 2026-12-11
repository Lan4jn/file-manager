const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const app = fs.readFileSync(path.join(__dirname, '../../main/resources/static/js/app.js'), 'utf8');
const methods = (names, context) => {
    const source = names.map(name => {
        const match = app.match(new RegExp(`^        const ${name} = [^\\n]*?=> \\{[\\s\\S]*?^        \\};`, 'm'));
        assert.ok(match, `缺少 ${name}`);
        return match[0];
    }).join('\n');
    return vm.runInNewContext(`${source}\n({${names.join(',')}})`, context);
};
const notify = { ElMessage: { warning() {}, error() {}, success() {} } };
const firstZone = { zoneId: 'zone-a', name: 'legacy-a', displayName: '项目资料', datasourceId: 'ds-a', datasourceName: '北区', datasourceType: 'FS', compatible: false };
const secondZone = { zoneId: 'zone-b', name: 'legacy-b', displayName: '项目资料', datasourceId: 'ds-b', datasourceName: '南区', datasourceType: 'MINIO', readOnly: true };

function helpers() {
    return require('../../main/resources/static/js/file-zone-helpers.js');
}

test('同名文件区分到各自数据源，选项仍用 zoneId', () => {
    const zones = helpers().groupFileZones([firstZone, secondZone, { name: 'legacy' }]);
    assert.deepEqual(zones.map(group => [group.value, group.label, group.zones.map(zone => [helpers().zoneId(zone), helpers().zoneDisplayName(zone)])]), [
        ['ds-a', '北区', [['zone-a', '项目资料']]],
        ['ds-b', '南区', [['zone-b', '项目资料']]],
        ['', '未标注数据源', [['legacy', 'legacy']]]
    ]);
});

test('文件区展示名称兼容旧 name，但不使用物理名', () => {
    assert.equal(helpers().zoneDisplayName({ zoneId: 'z', name: '旧名', physicalName: 'path' }), '旧名');
});

test('FS 文件区不受 S3 兼容标记影响；旧 MinIO 桶仍遵守兼容限制', () => {
    assert.equal(helpers().canEnterFileZone(firstZone), true);
    assert.equal(helpers().canEnterFileZone({ zoneId: 'minio', datasourceType: 'MINIO', compatible: false }), false);
    assert.equal(helpers().canEnterFileZone({ name: 'old', compatible: false }), false);
    assert.equal(helpers().canEnterFileZone(undefined), false);
});

test('远程 Agent 类型有单独标记，且目录名不受 MinIO 兼容限制', () => {
    const { datasourceTypeBadge, canEnterFileZone } = helpers();
    assert.equal(datasourceTypeBadge('REMOTE_AGENT').label, '远程 Agent 存储');
    assert.equal(datasourceTypeBadge('unexpected').label, '未知类型');
    assert.equal(canEnterFileZone({ zoneId: 'remote', datasourceType: 'REMOTE_AGENT', compatible: false }), true);
});

test('回收站 DTO 优先使用服务端历史文件区和数据源名称', () => {
    const item = { bucketName: 'zone-a', zoneName: '历史展示名', datasourceName: '历史数据源' };
    assert.equal(helpers().trashZoneDisplayName(item, firstZone), '历史展示名');
    assert.equal(helpers().trashDatasourceDisplayName(item, firstZone), '历史数据源');
    assert.equal(helpers().trashZoneDisplayName({ bucketName: 'zone-a', zoneName: 'zone-a' }, firstZone), '项目资料');
});

test('只读时写操作在确认和请求之前被拦截', async () => {
    const calls = [];
    const currentBucket = { value: 'zone-b' };
    const context = {
        currentBucket,
        ensureWritableZone: (zoneId = currentBucket.value) => zoneId !== 'zone-b',
        ElementPlus: { ElMessage: notify.ElMessage, ElMessageBox: { confirm() { calls.push('confirm'); throw 'cancel'; } } },
        api: { post() { calls.push('POST'); }, delete() { calls.push('DELETE'); } },
        selectedFiles: { value: [{ objectName: 'old.txt' }] },
        renameState: { value: { file: { objectName: 'old.txt' }, newName: 'new.txt' } },
        newFolderName: { value: 'new-folder' },
        transferState: { value: { operation: 'COPY', targetBucket: 'zone-b', sources: [] } }
    };
    const actions = methods(['runUploadBatch', 'submitRename', 'deleteFile', 'batchDelete', 'createFolder', 'confirmTransfer'], context);
    await actions.runUploadBatch([{ name: 'upload.txt' }]);
    await actions.submitRename();
    await actions.deleteFile({ objectName: 'old.txt' });
    await actions.batchDelete();
    await actions.createFolder();
    await actions.confirmTransfer();
    assert.deepEqual(calls, []);
});

test('文件视图位置改变后不暴露旧行、选择或写对话框', () => {
    const fields = ['fileList', 'selectedFiles', 'fileTotal', 'showFolderDialog', 'showRenameDialog', 'showTransferDialog', 'showUploadDialog', 'pendingUploadFiles'];
    const context = Object.fromEntries(fields.map(name => [name, { value: '旧文件区内容' }]));
    context.fileLocationRevision = 0;
    methods(['resetFileLocation'], context).resetFileLocation();
    assert.equal(context.fileLocationRevision, 1);
    for (const name of ['fileList', 'selectedFiles', 'pendingUploadFiles']) assert.equal(context[name].value.length, 0);
    for (const name of ['showFolderDialog', 'showRenameDialog', 'showTransferDialog', 'showUploadDialog']) assert.equal(context[name].value, false);
    assert.equal(context.fileTotal.value, 0);
});
