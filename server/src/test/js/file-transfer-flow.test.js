const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const staticRoot = path.join(__dirname, '../../main/resources/static');
const readStatic = name => fs.readFileSync(path.join(staticRoot, name), 'utf8');

test('should wire file single download through transfer session in app js', () => {
    const appJs = readStatic('js/app.js');

    assert.match(appJs, /transferUiHelpers/);
    assert.match(appJs, /resolveDownloadSessionUrl/);
    assert.match(appJs, /scene:\s*'FILE'/);
    assert.match(appJs, /api\.post\(transferUiHelpers\.resolveDownloadSessionUrl/);
    assert.match(appJs, /transferUiHelpers\.runSingleFileDownload/);
});

test('should not duplicate api prefix for file transfer session request', () => {
    const appJs = readStatic('js/app.js');

    assert.match(appJs, /const api = axios\.create\(\{\s*baseURL: contextPathHelpers\.joinContextPath\(appContextPath, '\/api'\)/s);
    assert.match(appJs, /resolveDownloadSessionUrl:\s*\(\)\s*=>\s*'\/transfer\/download\/session'/);
    assert.doesNotMatch(appJs, /resolveDownloadSessionUrl:\s*\(\)\s*=>\s*'\/api\/transfer\/download\/session'/);
});

test('should load transfer ui helpers before app js in index html', () => {
    const html = readStatic('index.html');

    assert.match(html, /<script src="\.\/js\/transfer-ui-helpers\.js\?v=build162"><\/script>/);
    assert.ok(html.indexOf('<script src="./js/app.js?') > html.indexOf('<script src="./js/transfer-ui-helpers.js?'), '登录工作区应先加载传输组件');
});

async function runChunkedFailure({ session, refreshedSession, downloadedBytes = 0, error }) {
    const vm = require('node:vm');
    const noop = () => {};
    const actions = [];
    const messages = [];
    const window = {
        location: { origin: 'https://files.example', pathname: '/' },
        localStorage: { getItem: (key) => key === 'token' ? 'active-token' : null },
        showSaveFilePicker: async () => ({})
    };
    const context = vm.createContext({ window, URL, AbortController });
    vm.runInContext(readStatic('js/vue.global.js'), context);
    vm.runInContext(readStatic('js/file-zone-helpers.js'), context);
    window.FileManagerDownloads = {
        shouldUseChunkedDownload: () => true,
        supportsStreamToDisk: () => true,
        createChunkedDownloader: ({ refreshUrl }) => ({
            start: async () => {
                if (refreshedSession) await refreshUrl();
                throw error;
            },
            getState: () => ({ status: 'failed', downloadedBytes, progress: downloadedBytes / 4 }),
            cancel: () => actions.push(['cancel'])
        })
    };
    let setup;
    let nextSession = session;
    context.Vue.createApp = (component) => {
        setup = component.setup;
        return { component: noop, use: noop, mount: noop };
    };
    context.Vue.onMounted = noop;
    context.Vue.onUnmounted = noop;
    Object.assign(context, {
        axios: { create: () => ({
            interceptors: { request: { use: noop }, response: { use: noop } },
            post: async () => {
                const data = nextSession;
                nextSession = refreshedSession;
                return { data };
            }
        }) },
        document: {
            body: { appendChild: noop },
            createElement: () => ({ click() { actions.push(['native', this.href]); }, remove: noop })
        },
        createClientCertificateHelpers: () => ({}),
        StandardCertUi: { component: {} },
        ElementPlusIconsVue: {},
        ElementPlus: { ElMessage: { warning: noop, success: (message) => messages.push(message), error: (message) => messages.push(message) } }
    });
    vm.runInContext(readStatic('js/app.js'), context);
    const app = setup();
    app.currentBucket.value = 'assets';
    await app.downloadFile({ fileName: 'archive.bin', objectName: 'media/archive.bin', size: 400 });
    return { task: app.downloadTasks.value[0], diagnostics: Array.from(app.clientDiagnosticsLogs.value), actions, messages };
}

const directUrl = 'https://objects.example/archive.bin';
const fallbackUrl = '/api/transfer/download/stream/ticket';
const rangeError = () => Object.assign(new Error('Range request returned HTTP 200'), { code: 'RANGE_NOT_SUPPORTED' });

function assertChunkedDiagnostic(diagnostics, expected) {
    const errors = diagnostics.filter(({ event }) => event === 'chunked-download-error');
    assert.equal(errors.length, 1, '应记录一条分块下载失败诊断');
    assert.equal(errors[0].level, 'error');
    assert.deepEqual(JSON.parse(errors[0].detail), expected);
}

test('Range 不受支持时用刷新后的原地址降级，先取消下载器再打开浏览器', async () => {
    const { task, diagnostics, actions, messages } = await runChunkedFailure({
        session: { mode: 'DIRECT', downloadUrl: directUrl },
        refreshedSession: { mode: 'PROXY', downloadUrl: fallbackUrl },
        error: rangeError()
    });
    assert.deepEqual(actions, [['cancel'], ['native', fallbackUrl]]);
    assert.equal(task.status, 'delegated');
    assert.match(messages[0], /已切换浏览器下载/);
    assert.ok(diagnostics.some(({ event }) => event === 'download-fallback'));
    assertChunkedDiagnostic(diagnostics, {
        fileName: 'archive.bin', bucket: 'assets', objectName: 'media/archive.bin', mode: 'PROXY',
        downloadedBytes: 0, totalBytes: 400, code: 'RANGE_NOT_SUPPORTED', message: 'Range request returned HTTP 200'
    });
});

test('有写盘进度时 Range 失败不降级，保留进度并诊断', async () => {
    const { task, diagnostics, actions } = await runChunkedFailure({
        session: { mode: 'DIRECT', downloadUrl: directUrl, fallbackUrl },
        downloadedBytes: 100,
        error: rangeError()
    });
    assert.deepEqual(actions, []);
    assert.equal(task.status, 'failed');
    assert.equal(task.downloadedBytes, 100);
    assert.equal(task.progress, 25);
    assert.ok(!diagnostics.some(({ event }) => event === 'download-fallback'));
    assertChunkedDiagnostic(diagnostics, {
        fileName: 'archive.bin', bucket: 'assets', objectName: 'media/archive.bin', mode: 'DIRECT',
        downloadedBytes: 100, totalBytes: 400, code: 'RANGE_NOT_SUPPORTED', message: 'Range request returned HTTP 200'
    });
});

test('普通错误保留不同备用地址的原生下载降级', async () => {
    const { task, diagnostics, actions } = await runChunkedFailure({
        session: { downloadUrl: directUrl, fallbackUrl },
        error: new Error('direct download failed')
    });
    assert.deepEqual(actions, [['cancel'], ['native', fallbackUrl]]);
    assert.equal(task.status, 'delegated');
    assertChunkedDiagnostic(diagnostics, {
        fileName: 'archive.bin', bucket: 'assets', objectName: 'media/archive.bin', mode: '',
        downloadedBytes: 0, totalBytes: 400, code: '', message: 'direct download failed'
    });
});

test('分块下载收到取消错误时记录诊断但不降级', async () => {
    const { task, diagnostics, actions, messages } = await runChunkedFailure({
        session: { mode: 'DIRECT', downloadUrl: directUrl, fallbackUrl },
        error: Object.assign(new Error('download aborted'), { name: 'AbortError' })
    });
    assert.deepEqual(actions, []);
    assert.deepEqual(messages, []);
    assert.equal(task.status, 'cancelled');
    assertChunkedDiagnostic(diagnostics, {
        fileName: 'archive.bin', bucket: 'assets', objectName: 'media/archive.bin', mode: 'DIRECT',
        downloadedBytes: 0, totalBytes: 400, code: '', message: 'download aborted'
    });
});
