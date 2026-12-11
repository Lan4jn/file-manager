(function (root, factory) {
    const helpers = factory();
    if (typeof module === 'object' && module.exports) module.exports = helpers;
    else root.FileManagerTrash = helpers;
}(typeof window !== 'undefined' ? window : globalThis, function () {
    function formatTrashRemainingTime(expireAt, now) {
        if (expireAt == null) return '';
        const remaining = new Date(expireAt).getTime() - now;
        if (!Number.isFinite(remaining)) return '';
        if (remaining <= 0) return '已到清理时间';
        const hours = Math.floor(remaining / 3600000);
        if (hours >= 24) return `剩余 ${Math.floor(hours / 24)} 天`;
        return hours ? `剩余 ${hours} 小时` : '剩余不足 1 小时';
    }

    function buildTrashListParams({ page, size, bucket = '', keyword = '' } = {}) {
        const params = {
            page: Number.isInteger(page) && page > 0 ? page : 1,
            size: Number.isInteger(size) && size > 0 ? size : 20
        };
        if (bucket.trim()) params.bucket = bucket.trim();
        if (keyword.trim()) params.keyword = keyword.trim();
        return params;
    }

    function describeTrashConflicts(conflicts, overwriteBlocked = false) {
        if (!conflicts.length) return '';
        if (overwriteBlocked) return '不能覆盖同一批次内的其他待还原项目。本批尚未还原，请选择重命名还原或取消。';
        return `以下 ${conflicts.length} 个路径已存在。本批尚未还原，请选择如何处理冲突。`;
    }

    function getTrashSelectionState(items, ids, { canRestore, canPurge }) {
        const selected = new Set(ids);
        const rows = items.filter(item => selected.has(item.id));
        const valid = rows.length > 0 && rows.length === selected.size;
        return {
            count: rows.length,
            canRestore: valid && rows.every(row => canRestore(row.bucketName)),
            canPurge: valid && rows.every(row => canPurge(row.bucketName))
        };
    }

    const initialState = () => ({
        status: null, items: [], total: 0, page: 1, size: 20,
        bucket: '', query: '', appliedBucket: '', selectedIds: [], conflicts: [], overwriteBlocked: false, confirmation: null,
        statusLoading: false, loading: false, ready: false, busy: false, error: '', feedback: ''
    });

    function createTrashWorkspace({ api, reactive = value => value, bucketLabel = bucket => bucket }) {
        const state = reactive(initialState());
        let appliedQuery = '';
        let pendingRestore = [];
        let resolveConfirmation;
        let request = 0;
        let session = 0;

        function reset() {
            session++;
            request++;
            finishConfirmation(false);
            appliedQuery = '';
            pendingRestore = [];
            Object.assign(state, initialState());
        }

        function askForConfirmation(message, title) {
            state.confirmation = { message, title };
            return new Promise(resolve => { resolveConfirmation = resolve; });
        }

        function finishConfirmation(accepted) {
            const resolve = resolveConfirmation;
            resolveConfirmation = undefined;
            state.confirmation = null;
            resolve?.(accepted);
        }

        function errorText(error, message) {
            const reason = error?.response?.data?.message || error?.message;
            return reason ? `${message}：${reason}` : message;
        }

        async function load(includeStatus) {
            if (!includeStatus && state.status?.supported !== true) return;
            const version = ++request;
            const params = buildTrashListParams({ page: state.page, size: state.size, bucket: state.appliedBucket, keyword: appliedQuery });
            state.loading = true;
            state.statusLoading = includeStatus;
            state.ready = false;
            state.error = '';
            state.selectedIds = [];
            state.items = [];
            try {
                if (includeStatus) {
                    const result = await api.get('/trash/status');
                    if (version !== request) return;
                    state.status = result.data;
                    state.statusLoading = false;
                    if (!state.status.supported) {
                        state.total = 0;
                        return;
                    }
                }
                const { data } = await api.get('/trash/list', { params });
                if (version !== request) return;
                const lastPage = Math.max(1, data.pages);
                if (params.page > lastPage) {
                    state.page = lastPage;
                    return await load(false);
                }
                state.items = data.items;
                state.total = data.total;
                state.ready = true;
            } catch (error) {
                if (version !== request) return;
                state.total = 0;
                if (state.statusLoading) state.status = null;
                state.error = errorText(error, '加载回收站失败');
            } finally {
                if (version === request) {
                    state.loading = false;
                    state.statusLoading = false;
                }
            }
        }

        const canNavigate = () => !state.statusLoading && !state.busy && state.conflicts.length === 0;
        const canOperate = () => state.ready && !state.loading && !state.busy;

        function refresh() {
            if (canNavigate()) return load(true);
        }

        function search() {
            if (!canNavigate()) return;
            state.appliedBucket = (state.bucket || '').trim();
            appliedQuery = state.query.trim();
            state.page = 1;
            state.feedback = '';
            return load(false);
        }

        function changePage(page) {
            if (!canNavigate() || page === state.page || page < 1) return;
            state.page = page;
            return load(false);
        }

        function changeSize(size) {
            if (!canNavigate() || size === state.size) return;
            state.size = size;
            state.page = 1;
            return load(false);
        }

        function select(rows) {
            if (!state.loading) state.selectedIds = rows.map(row => row.id);
        }

        function cancelConflict() {
            pendingRestore = [];
            state.conflicts = [];
            state.overwriteBlocked = false;
        }

        async function execute(action, body, label, prompt) {
            const currentSession = session;
            state.busy = true;
            state.error = '';
            state.feedback = '';
            try {
                if (prompt && !(await askForConfirmation(prompt, label))) return;
                if (currentSession !== session) return;
                const { data } = await api.post(`/trash/${action}`, body);
                if (currentSession !== session) return;
                if (action === 'restore' && data.conflicts.length) {
                    pendingRestore = body.ids;
                    state.overwriteBlocked = body.conflictPolicy === 'OVERWRITE';
                    state.conflicts = data.conflicts;
                    return;
                }
                const count = action === 'restore' ? data.restoredCount : data.purgedCount;
                state.feedback = `已${label} ${count} 项`;
                await load(true);
            } catch (error) {
                if (currentSession === session && error !== 'cancel' && error !== 'close') {
                    state.error = errorText(error, `${label}失败`);
                }
            } finally {
                if (currentSession === session) state.busy = false;
            }
        }

        function restore(ids) {
            if (canOperate() && !state.conflicts.length && ids.length) {
                return execute('restore', { ids: [...ids], conflictPolicy: 'ASK' }, '还原');
            }
        }

        function resolveConflict(policy) {
            if (!canOperate() || !pendingRestore.length || !['RENAME', 'OVERWRITE'].includes(policy)) return;
            if (policy === 'OVERWRITE' && state.overwriteBlocked) return;
            const ids = pendingRestore;
            cancelConflict();
            return execute('restore', { ids, conflictPolicy: policy }, '还原');
        }

        function purge(ids) {
            if (canOperate() && !state.conflicts.length && ids.length) {
                return execute('purge', { ids: [...ids] }, '彻底删除',
                    `确定彻底删除所选 ${ids.length} 项？若包含文件夹，同一次删除且仍在回收站内的子项也会被删除。此操作无法撤销。`);
            }
        }

        function empty() {
            if (state.status?.supported !== true || state.loading || state.busy || state.conflicts.length) return;
            const bucket = state.appliedBucket;
            const scope = bucket ? `文件区「${bucketLabel(bucket)}」中的全部回收站项目` : '所有有删除权限的可写文件区中的全部可清空项目';
            return execute('empty', bucket ? { bucket } : {}, '清空',
                `确定清空${scope}？此操作不受搜索关键词影响，且无法撤销。`);
        }

        return { state, reset, refresh, search, changePage, changeSize, select, restore, resolveConflict, cancelConflict, purge, empty, finishConfirmation };
    }

    return { formatTrashRemainingTime, buildTrashListParams, describeTrashConflicts, getTrashSelectionState, createTrashWorkspace };
}));
