const test = require('node:test');
const assert = require('node:assert/strict');

const zones = [
    { zoneId: 'local-design', displayName: 'Design 素材', datasourceId: 'local', datasourceName: '本地磁盘', datasourceType: 'FS', readOnly: false, statsStatus: 'SUCCESS', objectCount: 8, totalSize: 3072, statsUpdatedAt: '2026-06-02T13:00:00' },
    { zoneId: 'local-release', displayName: 'Release', datasourceId: 'local', datasourceName: '本地磁盘', datasourceType: 'FS', readOnly: true, statsStatus: 'SUCCESS', objectCount: 4, totalSize: 1024, statsUpdatedAt: '2026-06-03T13:00:00' },
    { zoneId: 'agent-design', displayName: 'Design 归档', datasourceId: 'remote', datasourceName: '归档 Agent', datasourceType: 'REMOTE_AGENT', readOnly: true, statsStatus: 'FAILED', objectCount: 99, totalSize: 65536, statsUpdatedAt: '2026-06-04T13:00:00' },
    { zoneId: 'legacy', displayName: '旧文件区', datasourceId: '', readOnly: false, statsStatus: 'NOT_CALCULATED', objectCount: 0, totalSize: 0 }
];

test('file zone access, source and case-insensitive name search compose without changing the input list', () => {
    const { filterZones } = require('../../main/resources/static/js/workspace-overview.js');
    const names = selected => selected.map(zone => zone.zoneId);

    assert.deepEqual(names(filterZones(zones, { status: 'writable', datasourceId: 'local', query: '  DESIGN  ' })), ['local-design']);
    assert.deepEqual(names(filterZones(zones, { status: 'readonly', datasourceId: null, query: 'design' })), ['agent-design']);
    assert.deepEqual(names(filterZones(zones, { status: 'all', datasourceId: '', query: '' })), ['legacy']);
    assert.deepEqual(names(zones), ['local-design', 'local-release', 'agent-design', 'legacy']);
});

test('zone KPIs sum only successful statistics and report incomplete coverage', () => {
    const { summarizeZones } = require('../../main/resources/static/js/workspace-overview.js');

    assert.deepEqual(summarizeZones(zones), {
        matchedCount: 4, writableCount: 2, knownCount: 2,
        fileCount: 12, totalSize: 4096, latestStatsAt: '2026-06-03T13:00:00'
    });
});

test('no successful snapshot is not reported as zero files, but an empty result is', () => {
    const { summarizeZones } = require('../../main/resources/static/js/workspace-overview.js');
    const unknown = summarizeZones([zones[2], zones[3], { objectCount: 9, totalSize: 100, statsStatus: 'RUNNING' }]);
    const empty = summarizeZones([]);
    const knownZero = summarizeZones([{ statsStatus: 'SUCCESS', objectCount: 0, totalSize: 0 }]);

    assert.deepEqual([unknown.fileCount, unknown.totalSize, unknown.latestStatsAt], [null, null, null]);
    assert.deepEqual([empty.fileCount, empty.totalSize], [0, 0]);
    assert.deepEqual([knownZero.fileCount, knownZero.totalSize], [0, 0]);
});

test('workbench trusts server-selected shares and does not guess the timezone of a backend timestamp', () => {
    const { projectWorkbenchShares } = require('../../main/resources/static/js/workspace-overview.js');
    const date = Date.parse('2026-06-10T12:00:00Z');
    const shares = [
        { id: 1, fileName: '服务器时区的有效分享', expireTime: '2026-06-10T04:00:00' },
        { id: 2, fileName: '短期计划', createTime: '2026-06-10T10:00:00', expireTime: '2026-06-11T08:00:00Z', password: 'should-not-appear' },
        { id: 3, fileName: '撤销内容', expireTime: '2026-06-11T08:00:00Z', cancelled: true },
        { id: 4, fileName: '长期项目', expireTime: '2026-07-11T08:00:00+08:00' },
        { id: 5, fileName: '隐藏内容', expireTime: '2026-07-11T08:00:00Z', hiddenByCreator: true },
        { id: 6, fileName: '明确过期', expireTime: '2026-07-11T08:00:00Z', expired: true }
    ];

    const visible = projectWorkbenchShares(shares, true, date);
    assert.deepEqual(visible.map(({ id, expiringSoon }) => [id, expiringSoon]), [[1, false], [2, true], [4, false]]);
    assert.equal(visible[0].expireTime, '2026-06-10T04:00:00');
    assert.equal(visible[1].fileName, '短期计划');
    assert.equal(visible[1].createTime, '2026-06-10T10:00:00');
    assert.equal(visible[1].expireTime, '2026-06-11T08:00:00Z');
    assert.ok(!('password' in visible[1]));
    assert.deepEqual(projectWorkbenchShares(shares, false, date), []);
});
