const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '../../main/resources/static');
const status = { supported: true, providerType: 'local', itemCount: 27, totalPlainSize: 4096, totalStoredSize: 1024, retentionDays: 30 };
const item = { id: 'one', bucketName: 'team', originalKey: '北区/report.txt', fileName: 'report.txt', folder: false, plainSize: 4096, storedSize: 1024,
    deletedAt: '2026-07-03T09:00:00Z', expireAt: '2026-08-02T09:00:00Z', deletedBy: 'alice', sha256: 'a'.repeat(64) };
const other = { ...item, id: 'two', originalKey: 'archive/', fileName: 'archive', folder: true, plainSize: 0, storedSize: 0, sha256: null };
const list = (items = [item, other], total = 27, page = 1, size = 20) => ({ items, total, page, size, pages: Math.ceil(total / size) });
const result = data => ({ code: 200, message: '成功', data });

function workspace({ get, post, bucketLabel } = {}) {
    const requests = [];
    const { createTrashWorkspace } = require(path.join(root, 'js/trash-helpers.js'));
    const trash = createTrashWorkspace({
        bucketLabel,
        api: {
            get: async (url, config) => {
                requests.push(['GET', url, config?.params]);
                return get ? get(url, config?.params) : result(url === '/trash/status' ? status : list());
            },
            post: async (url, body) => {
                requests.push(['POST', url, body]);
                if (post) return post(url, body);
                if (url === '/trash/purge' || url === '/trash/empty') return result({ purgedCount: 4 });
                throw new Error(`意外的请求：${url}`);
            }
        }
    });
    return { trash, requests };
}

async function confirmAction(trash, action, accepted = true) {
    const pending = action();
    const message = trash.state.confirmation?.message;
    assert.ok(message, '操作应先显示本页确认');
    trash.finishConfirmation(accepted);
    await pending;
    return message;
}

const deferred = () => {
    let resolve;
    const promise = new Promise(done => { resolve = done; });
    return { promise, resolve };
};
const posts = requests => requests.filter(([method]) => method === 'POST');

test('剩余保留时间区分整天、整小时、不足一小时、到期和无效时间', () => {
    const { formatTrashRemainingTime } = require(path.join(root, 'js/trash-helpers.js'));
    const now = Date.parse('2026-07-03T09:00:00Z');
    assert.equal(formatTrashRemainingTime('2026-07-05T09:05:00Z', now), '剩余 2 天');
    assert.equal(formatTrashRemainingTime('2026-07-03T12:30:00Z', now), '剩余 3 小时');
    assert.equal(formatTrashRemainingTime('2026-07-03T09:59:00Z', now), '剩余不足 1 小时');
    assert.equal(formatTrashRemainingTime('2026-07-03T09:00:00Z', now), '已到清理时间');
    assert.equal(formatTrashRemainingTime('invalid', now), '');
});

test('列表参数保留特殊字符，忽略空筛选并使用 1-based 默认分页', () => {
    const { buildTrashListParams } = require(path.join(root, 'js/trash-helpers.js'));
    assert.deepEqual(buildTrashListParams({ bucket: ' ', keyword: '', page: 0 }), { page: 1, size: 20 });
    assert.deepEqual(buildTrashListParams({ bucket: ' team ', keyword: ' 原图 & 7% ', page: 2, size: 50 }),
        { bucket: 'team', keyword: '原图 & 7%', page: 2, size: 50 });
});

test('冲突文案列出冲突数，并说明 ASK 没有提交整个批次', () => {
    const { describeTrashConflicts } = require(path.join(root, 'js/trash-helpers.js'));
    const conflicts = [{ id: 'one', bucketName: 'team', originalKey: '北区/report.txt' }];
    assert.match(describeTrashConflicts(conflicts), /1.*已存在.*本批尚未还原/);
    assert.equal(describeTrashConflicts([]), '');
});

test('批量动作要求全选项有权限，空选、跨页残留都不能启用', () => {
    const { getTrashSelectionState } = require(path.join(root, 'js/trash-helpers.js'));
    const entries = [item, { ...other, bucketName: 'read-only' }];
    const permission = { canRestore: () => true, canPurge: bucket => bucket === 'team' };
    assert.deepEqual(getTrashSelectionState(entries, ['one', 'two'], permission), { count: 2, canRestore: true, canPurge: false });
    assert.deepEqual(getTrashSelectionState(entries, ['one', 'one'], permission), { count: 1, canRestore: true, canPurge: true });
    assert.deepEqual(getTrashSelectionState(entries, [], permission), { count: 0, canRestore: false, canPurge: false });
    assert.deepEqual(getTrashSelectionState(entries, ['one', 'old-page'], permission), { count: 1, canRestore: false, canPurge: false });
});

test('MinIO 只请求 status，不加载或操作回收站，也不显示错误', async () => {
    const { trash, requests } = workspace({
        get: () => result({ supported: false, providerType: 'minio', itemCount: 0, totalPlainSize: 0, totalStoredSize: 0, retentionDays: 0 })
    });
    await trash.refresh();
    await trash.search();
    await trash.restore([item.id]);
    await trash.purge([item.id]);
    await trash.empty();
    assert.deepEqual(requests, [['GET', '/trash/status', undefined]]);
    assert.equal(trash.state.status.supported, false);
    assert.equal(trash.state.error, '');
});

test('筛选请求使用桶、关键词和 1-based 页码；改变筛选或页长回到第一页', async () => {
    const { trash, requests } = workspace({
        get: (url, params) => url === '/trash/status' ? result(status) : result(list([item], 75, params.page, params.size))
    });
    await trash.refresh();
    assert.deepEqual(trash.state.status, status);
    assert.deepEqual(trash.state.items, [item]);
    await trash.changePage(2);
    trash.state.bucket = 'team';
    trash.state.query = '  北区 & 2026  ';
    await trash.search();
    await trash.changePage(3);
    await trash.changeSize(50);
    assert.deepEqual(requests.filter(([, url]) => url === '/trash/list').map(([, , params]) => params), [
        { page: 1, size: 20 }, { page: 2, size: 20 }, { page: 1, size: 20, bucket: 'team', keyword: '北区 & 2026' },
        { page: 3, size: 20, bucket: 'team', keyword: '北区 & 2026' }, { page: 1, size: 50, bucket: 'team', keyword: '北区 & 2026' }
    ]);
    assert.equal(trash.state.total, 75);
});

test('跨页清除批量选择，过时列表响应不会覆盖新筛选', async () => {
    const pending = deferred();
    const { trash } = workspace({
        get: (url, params) => url === '/trash/status' ? result(status)
            : params.page === 2 ? pending.promise : result(list(params.keyword ? [other] : [item]))
    });
    await trash.refresh();
    trash.select([item]);
    assert.deepEqual(trash.state.selectedIds, ['one']);
    const oldPage = trash.changePage(2);
    assert.deepEqual(trash.state.selectedIds, []);
    trash.state.query = 'archive';
    await trash.search();
    pending.resolve(result(list([item], 27, 2)));
    await oldPage;
    assert.deepEqual(trash.state.items, [other]);
    assert.equal(trash.state.page, 1);
});

for (const policy of ['RENAME', 'OVERWRITE']) {
    test(`恢复先 ASK，遇到冲突才以 ${policy} 重试原批次`, async () => {
        const conflict = { id: item.id, bucketName: item.bucketName, originalKey: item.originalKey };
        const { trash, requests } = workspace({
            post: (url, body) => result(body.conflictPolicy === 'ASK'
                ? { restoredCount: 0, conflicts: [conflict] } : { restoredCount: 2, conflicts: [] })
        });
        await trash.refresh();
        const ids = ['one', 'two'];
        await trash.restore(ids);
        assert.deepEqual(posts(requests), [['POST', '/trash/restore', { ids: ['one', 'two'], conflictPolicy: 'ASK' }]]);
        assert.deepEqual(trash.state.conflicts, [conflict]);
        assert.equal(trash.state.feedback, '');
        ids.pop();
        await trash.resolveConflict(policy);
        assert.deepEqual(posts(requests)[1], ['POST', '/trash/restore', { ids: ['one', 'two'], conflictPolicy: policy }]);
        assert.deepEqual(trash.state.conflicts, []);
        assert.match(trash.state.feedback, /已还原.*2/);
        assert.equal(requests.filter(([, url]) => url === '/trash/status').length, 2);
    });
}

test('覆盖仍返回批内冲突时，阻止重复覆盖并允许重命名', async () => {
    const conflicts = [{ id: other.id, bucketName: item.bucketName, originalKey: item.originalKey }];
    const { trash, requests } = workspace({ post: (url, body) => result(body.conflictPolicy === 'RENAME'
        ? { restoredCount: 2, conflicts: [] } : { restoredCount: 0, conflicts }) });
    await trash.refresh();
    await trash.restore(['one', 'two']);
    await trash.resolveConflict('OVERWRITE');
    assert.equal(trash.state.overwriteBlocked, true);
    assert.deepEqual(trash.state.conflicts, conflicts);
    await trash.resolveConflict('OVERWRITE');
    assert.equal(posts(requests).length, 2);
    await trash.resolveConflict('RENAME');
    assert.equal(posts(requests)[2][2].conflictPolicy, 'RENAME');
    assert.equal(trash.state.overwriteBlocked, false);
});

test('取消恢复冲突不发送覆盖或重命名请求', async () => {
    const { trash, requests } = workspace({
        post: () => result({ restoredCount: 0, conflicts: [{ id: item.id, bucketName: item.bucketName, originalKey: item.originalKey }] })
    });
    await trash.refresh();
    await trash.restore(['one']);
    trash.cancelConflict();
    await trash.resolveConflict('OVERWRITE');
    assert.equal(posts(requests).length, 1);
    assert.deepEqual(trash.state.conflicts, []);
});

test('彻底删除须确认，已取消或未选项目均无请求', async () => {
    const { trash, requests } = workspace();
    await trash.refresh();
    const prompt = await confirmAction(trash, () => trash.purge(['one']), false);
    assert.match(prompt, /文件夹.*同一次删除.*子项/);
    assert.equal(posts(requests).length, 0);
    await trash.purge([]);
    assert.equal(posts(requests).length, 0);
    await confirmAction(trash, () => trash.purge(['one', 'two']));
    assert.deepEqual(posts(requests), [['POST', '/trash/purge', { ids: ['one', 'two'] }]]);
    assert.match(trash.state.feedback, /已彻底删除.*4/);
});

test('清空须确认，显示文件区名称但按 ID 请求，关键词不缩小范围', async () => {
    const { trash, requests } = workspace({ bucketLabel: () => '北仓 / 工程资料' });
    await trash.refresh();
    trash.state.bucket = 'team';
    trash.state.query = '北区';
    await trash.search();
    await confirmAction(trash, trash.empty, false);
    assert.deepEqual(posts(requests), []);
    const bucketPrompt = await confirmAction(trash, trash.empty);
    trash.state.bucket = '';
    await trash.search();
    const allPrompt = await confirmAction(trash, trash.empty);
    assert.match(bucketPrompt, /北仓 \/ 工程资料.*全部.*关键词/);
    assert.match(allPrompt, /所有.*可写文件区.*全部.*关键词/);
    assert.deepEqual(posts(requests), [['POST', '/trash/empty', { bucket: 'team' }], ['POST', '/trash/empty', {}]]);
    assert.match(trash.state.feedback, /已清空.*4/);
});

test('可见汇总为零不阻止请求清空有权限的桶', async () => {
    const { trash, requests } = workspace({
        get: url => result(url === '/trash/status' ? { ...status, itemCount: 0 } : list([], 0)),
        post: () => result({ purgedCount: 1 })
    });
    await trash.refresh();
    await confirmAction(trash, trash.empty);
    assert.deepEqual(posts(requests), [['POST', '/trash/empty', {}]]);
    assert.match(trash.state.feedback, /已清空.*1/);
});

test('能力已确认但列表拒绝读取时，仍可按 DELETE 权限请求清空', async () => {
    const { trash, requests } = workspace({ get: url => {
        if (url === '/trash/status') return result(status);
        throw { response: { status: 403, data: { message: '没有浏览权限' } } };
    } });
    await trash.refresh();
    assert.equal(trash.state.ready, false);
    const clearing = trash.empty();
    assert.match(trash.state.confirmation?.message || '', /有删除权限/);
    trash.finishConfirmation(true);
    await clearing;
    assert.deepEqual(posts(requests), [['POST', '/trash/empty', {}]]);
});

test('操作后最后一页消失时回退到仍存在的页', async () => {
    let purged = false;
    const { trash, requests } = workspace({
        get: (url, params) => url === '/trash/status' ? result(status)
            : result(list(purged && params.page === 2 ? [] : [item], purged ? 20 : 21, params.page)),
        post: () => { purged = true; return result({ purgedCount: 1 }); }
    });
    await trash.refresh();
    await trash.changePage(2);
    await confirmAction(trash, () => trash.purge(['one']));
    assert.deepEqual(requests.slice(-2).map(([, , params]) => params.page), [2, 1]);
    assert.equal(trash.state.page, 1);
    assert.equal(trash.state.total, 20);
    assert.deepEqual(trash.state.items, [item]);
});

test('操作失败显示服务端原因，不报告成功并解除操作锁', async () => {
    const { trash } = workspace({ post: () => { throw { response: { data: { message: '没有桶的删除权限' } } }; } });
    await trash.refresh();
    await confirmAction(trash, () => trash.purge(['one']));
    assert.match(trash.state.error, /没有桶的删除权限/);
    assert.equal(trash.state.feedback, '');
    assert.equal(trash.state.busy, false);
});

test('退出后在途操作不能重载或污染新会话', async () => {
    const pending = deferred();
    const { trash, requests } = workspace({ post: () => pending.promise });
    await trash.refresh();
    const restoring = trash.restore(['one']);
    trash.reset();
    pending.resolve(result({ restoredCount: 1, conflicts: [] }));
    await restoring;
    assert.equal(requests.filter(([, url]) => url === '/trash/status').length, 1);
    assert.equal(trash.state.status, null);
    assert.equal(trash.state.feedback, '');
});

test('刷新能力等待期间不使用旧 supported 发起列表导航', async () => {
    const pending = deferred();
    let first = true;
    const { trash, requests } = workspace({ get: (url) => {
        if (url !== '/trash/status') return result(list());
        if (first) { first = false; return result(status); }
        return pending.promise;
    } });
    await trash.refresh();
    const refreshing = trash.refresh();
    trash.state.query = '旧账号路径';
    await trash.search();
    await trash.changePage(2);
    pending.resolve(result({ ...status, supported: false, providerType: 'minio' }));
    await refreshing;
    assert.deepEqual(requests.map(([, url]) => url), ['/trash/status', '/trash/list', '/trash/status']);
    assert.equal(trash.state.status.supported, false);
    assert.deepEqual(trash.state.items, []);
});

test('退出会关闭本页待确认弹窗且不提交清空', async () => {
    const { trash, requests } = workspace();
    await trash.refresh();
    trash.state.bucket = 'private-bucket';
    await trash.search();
    const clearing = trash.empty();
    assert.match(trash.state.confirmation?.message || '', /private-bucket/);
    assert.deepEqual(posts(requests), []);
    trash.reset();
    assert.equal(trash.state.confirmation, null);
    await clearing;
    assert.deepEqual(posts(requests), []);
    assert.equal(trash.state.busy, false);
});

test('回收站接入现有工作区导航、页头和表格，并单独呈现不支持状态', () => {
    const html = fs.readFileSync(path.join(root, 'index.html'), 'utf8');
    const app = fs.readFileSync(path.join(root, 'js/app.js'), 'utf8');
    const workspaceNav = html.match(/<nav[^>]*aria-label="工作空间">([\s\S]*?)<\/nav>/)?.[1] || '';
    assert.match(workspaceNav, /<button v-for="\[menu, label, icon\] in workspaceNavigation\.primary\.filter\(\(\[menu\]\) => canAccessMenu\(menu\)\)"[\s\S]*?@click="handleMenuSelect\(menu\)"\s*>\s*<el-icon[^>]*>\s*<component :is="icon"/);
    assert.match(app, /\[\s*'trash',\s*'回收站',\s*'Delete'\s*\]/);
    assert.match(app, /trash: 'MENU_FILES'/);
    assert.match(html, /class="page-content page-content--trash"[\s\S]*?trash\.state\.status\?\.supported === false[\s\S]*?MinIO[\s\S]*?<el-table[\s\S]*?@selection-change="trash\.select"[\s\S]*?<el-pagination/);
    assert.match(html, /trash-helpers\.js[^>]*><\/script>\s*<script src="\.\/js\/app\.js/);
});
