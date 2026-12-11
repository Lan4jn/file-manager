const test = require('node:test');
const assert = require('node:assert/strict');

const {
    mergeRoleBucketPermissionRows,
    shouldShowAllBucketsHint,
    buildZonePermissionOptions
} = require('../../main/resources/static/js/role-bucket-permission-helpers.js');

test('should merge duplicate bucket rows and focus existing row', () => {
    const rows = [
        { bucketName: 'bucket-a', actions: ['DOWNLOAD'], enabled: true },
        { bucketName: 'bucket-a', actions: ['UPLOAD'], enabled: true }
    ];

    const result = mergeRoleBucketPermissionRows(rows, 1);

    assert.equal(result.merged, true);
    assert.equal(result.mergedIntoIndex, 0);
    assert.deepEqual(result.rows, [
        { bucketName: 'bucket-a', actions: ['DOWNLOAD', 'UPLOAD'], enabled: true }
    ]);
});

test('should treat all buckets row as visible-all-buckets state', () => {
    assert.equal(shouldShowAllBucketsHint('*'), true);
    assert.equal(shouldShowAllBucketsHint('bucket-a'), false);
});

test('角色权限以 zoneId 保存，用数据源和展示名称区分同名文件区', () => {
    const zones = [
        { zoneId: 'z1', name: 'old1', displayName: '档案', datasourceName: '北仓' },
        { zoneId: 'z2', name: 'old2', displayName: '档案', datasourceName: '南仓' }
    ];
    assert.deepEqual(buildZonePermissionOptions(zones, item => item.zoneId, item => item.displayName), [
        { value: '*', label: '所有文件区' },
        { value: 'z1', label: '北仓 / 档案' },
        { value: 'z2', label: '南仓 / 档案' }
    ]);
});
