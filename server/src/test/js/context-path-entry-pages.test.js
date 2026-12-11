const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const staticRoot = path.join(__dirname, '../../main/resources/static');
const pages = ['index.html', 'share.html', 'test.html'];

test('entry pages should not use host-root asset paths', () => {
    for (const file of pages) {
        const content = fs.readFileSync(path.join(staticRoot, file), 'utf8');
        assert.doesNotMatch(content, /(?:href|src)=["']\/(?:css|js|vendor|favicon)/);
        assert.doesNotMatch(content, /window\.location\.href\s*=\s*["']\/(?!\/)/);
    }
});
