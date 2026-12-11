const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const staticRoot = path.join(__dirname, '../../main/resources/static');
const readStatic = name => fs.readFileSync(path.join(staticRoot, name), 'utf8');

test('bucket overview retains restricted refresh, polling, and entry controls', () => {
    const html = readStatic('index.html');
    const appJs = readStatic('js/app.js');
    const page = html.match(/<!-- 文件区管理 -->[\s\S]*?(?=<!-- File Manager -->)/)[0];

    assert.match(page, /<el-button\s+v-if="hasApiPermission\('API_BUCKET_MANAGE'\)"[^>]*@click="refreshBucketStats">[\s\S]*?刷新统计\s*<\/el-button>/);
    assert.match(appJs, /\/file\/buckets\/stats\/refresh/);
    assert.match(appJs, /\/file\/buckets\/stats\/status/);
    assert.match(page, /row\.statsStatus === 'NOT_CALCULATED'/);
    assert.match(page, /:disabled="!canEnterFileZone\(row\) \|\| !canAccessMenu\('files'\) \|\| !hasBucketPermission\(zoneId\(row\), 'LIST_FILE'\)"[^>]*@click="selectBucket\(row\)"/);
});

test('bucket overview pairs four KPI cards with status, source and name filters above a compact statistics table', () => {
    const html = readStatic('index.html');
    const page = html.match(/<!-- 文件区管理 -->[\s\S]*?(?=<!-- File Manager -->)/)[0];

    assert.equal((page.match(/class="workspace-overview__kpi"/g) || []).length, 4);
    assert.match(page, /aria-pressed[^>]*zoneAccessFilter/);
    assert.match(page, /v-model="zoneDatasourceFilter"/);
    assert.match(page, /v-model="zoneSearchQuery"[^>]*aria-label="搜索文件区"/);
    assert.match(page, /class="bucket-stats-card"[\s\S]*?<el-table[^>]*:data="filteredZones"/);
});

test('workbench pairs four KPI cards with recent history, favorites and real reminder actions', () => {
    const html = readStatic('index.html');
    const page = html.match(/<div v-if="currentMenu === 'workbench' && currentMenuAccessible"[\s\S]*?(?=<!-- 文件区管理 -->)/)[0];

    assert.equal((page.match(/class="workspace-overview__kpi"/g) || []).length, 4);
    assert.match(page, /@click="handleMenuSelect\('buckets'\)"/);
    assert.match(page, /workbenchOverview\.recentDirectories[\s\S]*?@click="openWorkbenchDirectory\(item\)"/);
    assert.match(page, /workbenchOverview\.favoriteDirectories[\s\S]*?@click(?:\.stop)?="removeFavoriteDirectory\(item\)"/);
    assert.match(page, /workbenchOverview\.shareReminders[\s\S]*?@click="openWorkbenchShareReminder\(item\)"/);
});
