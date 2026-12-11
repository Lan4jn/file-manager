const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const configRoot = path.resolve(__dirname, '../../../../config');

function readConfig(name) {
    return fs.readFileSync(path.join(configRoot, name), 'utf8');
}

test('should define shared download timeout settings in application.yml', () => {
    const yaml = readConfig('application.yml');

    assert.match(yaml, /server:\s*[\s\S]*connection-timeout:/);
    assert.match(yaml, /minio:\s*[\s\S]*http:\s*[\s\S]*connect-timeout-ms:/);
    assert.match(yaml, /minio:\s*[\s\S]*http:\s*[\s\S]*read-timeout-ms:/);
    assert.match(yaml, /minio:\s*[\s\S]*http:\s*[\s\S]*write-timeout-ms:/);
});

test('should define environment overrides for download timeout settings', () => {
    const devYaml = readConfig('application-dev.yml');
    const prodYaml = readConfig('application-prod.yml');

    assert.match(devYaml, /minio:\s*[\s\S]*http:\s*[\s\S]*connect-timeout-ms:/);
    assert.match(prodYaml, /minio:\s*[\s\S]*http:\s*[\s\S]*connect-timeout-ms:/);
});
