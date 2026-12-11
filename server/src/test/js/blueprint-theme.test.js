const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');
const { runInNewContext } = require('node:vm');

const staticRoot = resolve(__dirname, '../../main/resources/static');
const pages = {
    'index.html': readFileSync(resolve(staticRoot, 'index.html'), 'utf8'),
    'share.html': readFileSync(resolve(staticRoot, 'share.html'), 'utf8'),
};

for (const [page, markup] of Object.entries(pages)) {
    test(`${page} loads the build162 theme assets without legacy blueprint assets`, () => {
        const styles = [...markup.matchAll(/<link\b(?=[^>]*\srel=(["'])stylesheet\1)[^>]*\shref=(["'])([^"']+)\2/g)]
            .map((match) => match[3]);
        const tokensIndex = styles.indexOf('./css/tokens.css?v=build162');
        const themeIndex = styles.indexOf('./css/workspace-theme.css?v=build162');
        assert.ok(tokensIndex >= 0, 'tokens.css at build162 must be loaded');
        assert.ok(themeIndex > tokensIndex, 'workspace-theme.css at build162 must load after tokens.css');
        assert.match(markup, /<script\b[^>]*\ssrc=(["'])\.\/js\/theme-helpers\.js\?v=build162\1/);
        assert.doesNotMatch(markup, /ground\.svg|workspace-blueprint\.css|\?v=build151\b/);
    });

    test(`${page} uses build162 SVG and ICO favicons`, () => {
        assert.match(markup, /<link rel="icon" type="image\/svg\+xml" href="\.\/favicon\.svg\?v=build162">\s*<link rel="alternate icon" type="image\/x-icon" href="\.\/favicon\.ico\?v=build162">/);
    });
}

test('both pages set first-paint backgrounds inline and index.html hides the app until Vue mounts', () => {
    const indexMarkup = pages['index.html'];
    assert.ok(indexMarkup.includes('<div id="app" v-cloak>'));
    assert.match(indexMarkup, /<style>[^<]*\[v-cloak\]\s*\{\s*display:\s*none\s*!important\s*;?\s*\}/);

    for (const [page, markup] of Object.entries(pages)) {
        assert.match(markup, /<meta name="theme-color" content="#f7f7f5">/, `${page} must default its theme-color to the light canvas`);
        assert.match(markup, /<style>[^<]*html\[data-theme="light"\],\s*html\[data-theme="light"\] body\s*\{\s*background-color:\s*#f7f7f5\s*;?\s*\}/, `${page} must set the light first-paint background inline`);
        assert.match(markup, /<style>[^<]*html\[data-theme="dark"\],\s*html\[data-theme="dark"\] body\s*\{\s*background-color:\s*#0f1114\s*;?\s*\}/, `${page} must set the dark first-paint background inline`);
    }
});

for (const [page, markup] of Object.entries(pages)) {
    test(`${page} applies the stored canvas and browser chrome before loading external assets`, () => {
        const bootstrap = markup.match(/<script>([\s\S]*?)<\/script>/)?.[1];
        assert.ok(bootstrap);
        const disallowed = Symbol('storage access denied');
        for (const [stored, theme, canvas] of [
            ['dark', 'dark', '#0f1114'], [null, 'light', '#f7f7f5'], [disallowed, 'light', '#f7f7f5'],
        ]) {
            const root = { dataset: {}, style: {}, classList: new Set() };
            root.classList.toggle = (name, enabled) => enabled ? root.classList.add(name) : root.classList.delete(name);
            const meta = new Map();
            runInNewContext(bootstrap, {
                get localStorage() {
                    if (stored === disallowed) throw new Error('Storage access denied');
                    return { getItem: (key) => key === 'fm-theme' ? stored : null };
                },
                document: {
                    documentElement: root,
                    querySelector: (selector) => selector === 'meta[name="theme-color"]'
                        ? { setAttribute: (name, value) => meta.set(name, value) }
                        : null,
                },
            });
            assert.equal(root.dataset.theme, theme);
            assert.equal(root.style.colorScheme, theme);
            assert.equal(root.classList.has('dark'), theme === 'dark');
            assert.equal(meta.get('content'), canvas);
        }
    });
}

test('the public verification panel has a visible heading, an associated field label and a theme toggle', () => {
    const markup = pages['share.html'];
    assert.match(markup, /id="verifyBlock"[^>]+aria-labelledby="verifyHeading"[\s\S]*?<h2 id="verifyHeading">验证提取码<\/h2>/);
    assert.match(markup, /<label for="password">提取码<\/label>/);
    assert.match(markup, /\sid="shareThemeToggle"/);
});
