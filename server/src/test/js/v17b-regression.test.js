const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const moduleRoot = path.resolve(__dirname, '..', '..', '..');
const indexHtml = fs.readFileSync(path.join(moduleRoot, 'src/main/resources/static/index.html'), 'utf8');
const pomXml = fs.readFileSync(path.join(moduleRoot, '../pom.xml'), 'utf8');

test('should keep only the new message center implementation in index.html', () => {
    const legacyMessageCenterMatches = indexHtml.match(/<div class="message-center" v-if="isLoggedIn">/g) || [];
    const newMessageCenterMatches = indexHtml.match(/<div v-if="isLoggedIn" class="message-center-shell">/g) || [];
    const legacyForwardDialogMatches = indexHtml.match(/title="转发分享消息"/g) || [];
    const newForwardDialogMatches = indexHtml.match(/title="转发分享"/g) || [];

    assert.equal(legacyMessageCenterMatches.length, 0);
    assert.equal(newMessageCenterMatches.length, 1);
    assert.equal(legacyForwardDialogMatches.length, 0);
    assert.equal(newForwardDialogMatches.length, 1);
});

test('should set current release to 2.0-beta-build162 and document the build', () => {
    const version = pomXml.match(/<artifactId>file-manager<\/artifactId>\s*<version>([^<]+)<\/version>/)?.[1];
    assert.equal(version, '2.0-beta-build162');

    const versionNote = fs.readFileSync(path.join(moduleRoot, 'src/main/resources/version-notes/v2.0-beta.md'), 'utf8');
    assert.match(versionNote, /^# v2\.0-beta 版本更新内容\r?\n\r?\n## build162\r?\n/);
});

test('should retain the v2.0-beta build161 through build155 history', () => {
    const versionNote = fs.readFileSync(path.join(moduleRoot, 'src/main/resources/version-notes/v2.0-beta.md'), 'utf8');
    assert.match(versionNote, /^## build161\r?$/m);
    assert.match(versionNote, /^## build160\r?$/m);
    assert.match(versionNote, /^## build159\r?$/m);
    assert.match(versionNote, /^## build158\r?$/m);
    assert.match(versionNote, /^## build157\r?$/m);
    assert.match(versionNote, /^## build156\r?$/m);
    assert.match(versionNote, /^## build155\r?$/m);
});

test('should retain the v2.0 release history', () => {
    const versionNote = fs.readFileSync(path.join(moduleRoot, 'src/main/resources/version-notes/v2.0.md'), 'utf8');
    assert.match(versionNote, /^## build154\r?$/m);
});

test('should retain the v1.9 release history', () => {
    const versionNote = fs.readFileSync(path.join(moduleRoot, 'src/main/resources/version-notes/v1.9.md'), 'utf8');
    assert.match(versionNote, /^# v1\.9 版本更新内容\r?\n\r?\n## build153\r?\n/);
    assert.match(versionNote, /^## build152\r?$/m);
    assert.match(versionNote, /^## build151\r?$/m);
    assert.match(versionNote, /^## build150\r?$/m);
    assert.match(versionNote, /^## build149\r?$/m);
    assert.match(versionNote, /^## build148\r?$/m);
    assert.match(versionNote, /## build147/);
    assert.match(versionNote, /## build146/);
    assert.match(versionNote, /## build145/);
    assert.match(versionNote, /## build144/);
    assert.match(versionNote, /## build143/);
    assert.match(versionNote, /## build142/);
    assert.match(versionNote, /## build141/);
    assert.match(versionNote, /## build140/);
});
