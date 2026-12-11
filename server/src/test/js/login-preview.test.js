const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { createHash } = require('node:crypto');
const root = resolve(__dirname, '../../main/resources/static');
function og(html, key) {
    const m = html.match(new RegExp('<meta property="og:' + key + '" content="([^"]+)">'));
    assert.ok(m, '缺少 og:' + key);
    return m[1];
}
test('新版双栏登录不发布旧单栏预览，公开分享仍保留经过校验的本地预览资产', () => {
    const { preview } = JSON.parse(readFileSync(resolve(root, 'vendor/taste/provenance.json'), 'utf8'));
    assert.notEqual(preview.file, 'login-preview.png', '需要新的缓存地址');
    const url = './vendor/taste/' + preview.file;
    const bytes = readFileSync(resolve(root, url));
    assert.equal(bytes.subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
    assert.equal(createHash('sha256').update(bytes).digest('hex'), preview.sha256);
    const html = readFileSync(resolve(root, 'share.html'), 'utf8');
    assert.equal(og(html, 'image'), url);
    assert.equal(Number(og(html, 'image:width')), bytes.readUInt32BE(16));
    assert.equal(Number(og(html, 'image:height')), bytes.readUInt32BE(20));
    assert.equal(og(html, 'image:alt'), '文件管理器单栏账号登录页');
    const workspace = readFileSync(resolve(root, 'index.html'), 'utf8');
    assert.match(workspace, /og:title" content="文件管理系统"/);
    assert.ok(!workspace.includes(url));
});
