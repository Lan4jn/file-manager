const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const staticRoot = path.join(__dirname, '../../main/resources/static');
const readStatic = name => fs.readFileSync(path.join(staticRoot, name), 'utf8');
const index = readStatic('index.html');
const app = readStatic('js/app.js');

test('业务工作台不再公开数据源管理入口、弹窗或静态资源', () => {
    assert.doesNotMatch(index, /index="datasources"|currentMenu === 'datasources'|新增数据源|编辑数据源|扫描与纳管文件区/);
    assert.doesNotMatch(index, /datasource-helpers\.js|datasource\.css/);
    for (const asset of ['js/datasource-helpers.js', 'css/datasource.css']) {
        assert.equal(fs.existsSync(path.join(staticRoot, asset)), false, `${asset} 不应由业务端提供`);
    }
});

test('文件区管理只提供浏览、数据源筛选和刷新统计', () => {
    const page = index.match(/<!-- 文件区管理 -->[\s\S]*?(?=<!-- File Manager -->)/)?.[0] || '';
    assert.match(page, /数据源配置与文件区增删已收敛至服务主机配套管理客户端 \/ Agent 控制台/);
    assert.match(page, /<el-select[^>]+v-model="zoneDatasourceFilter"/);
    assert.match(page, /:data="filteredZones"/);
    assert.match(page, /@click="refreshBucketStats"/);
    assert.match(page, /@click="selectBucket\(row\)"/);
    assert.doesNotMatch(index, /新建文件区|解除纳管文件区|@click="(?:openBucketDialog|deleteBucket\(row\))"|label="物理名称"/);
});

test('业务前端不调用已移出的存储管理接口', () => {
    assert.doesNotMatch(app, /\/admin\/datasources|\/file\/(?:zone-datasources|buckets\/datasources)|\/scan-zones|\/import-zones|\/admin\/minio-key|api\.(?:post|delete)\(['"]\/file\/buckets['"]/);
    assert.match(app, /api\.get\('\/file\/buckets'/);
    assert.match(app, /api\.post\('\/file\/buckets\/stats\/refresh'/);
});
