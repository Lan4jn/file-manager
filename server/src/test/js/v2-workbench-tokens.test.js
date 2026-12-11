const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');

const tokensCss = readFileSync(resolve(__dirname, '../../main/resources/static/css/tokens.css'), 'utf8');

const palette = {
    light: {
        bg: '#f7f7f5', panel: '#ffffff', sub: '#f1f1ee', raise: '#ffffff', hover: '#ebebe7',
        line: '#e4e4df', 'line-strong': '#d3d3cc', ink: '#17181a', 'ink-2': '#45474c', 'ink-3': '#63666c',
        accent: '#1d4ed8', 'accent-soft': '#e6ecfb', enc: '#0f766e', ro: '#a15c07', err: '#c2321f', sync: '#1d63c9', ok: '#2f7a3a',
    },
    dark: {
        bg: '#0f1114', panel: '#16191e', sub: '#13161a', raise: '#1d2128', hover: '#20252d',
        line: '#262b33', 'line-strong': '#333a44', ink: '#e8eaed', 'ink-2': '#b8bdc6', 'ink-3': '#8d939d',
        accent: '#4d7cff', 'accent-soft': '#1b2540', enc: '#3cc4b3', ro: '#e3a64a', err: '#ff7a66', sync: '#6aa5ff', ok: '#6fcf7e',
    },
};

// Collect declarations in cascade order from the root theme blocks; aliases may be shared.
function themeTokens(theme) {
    const tokens = new Map();
    const css = tokensCss.replace(/\/\*[\s\S]*?\*\//g, '');
    const rootSelectors = [':root', `[data-theme="${theme}"]`, `html[data-theme="${theme}"]`];
    if (theme === 'dark') rootSelectors.push('html.dark');
    for (const [, selector, block] of css.matchAll(/([^{}]+)\{([^{}]*)\}/g)) {
        if (!selector.split(',').some((part) => rootSelectors.includes(part.trim()))) continue;
        for (const [, name, value] of block.matchAll(/--([\w-]+):\s*([^;]+);/g)) tokens.set(name, value.trim());
    }
    return tokens;
}

function color(tokens, name) {
    const visited = new Set();
    while (!visited.has(name)) {
        visited.add(name);
        const value = tokens.get(name);
        const alias = value?.match(/^var\(--([\w-]+)\)$/);
        if (!alias) return value;
        name = alias[1];
    }
    assert.fail(`颜色令牌出现循环：${[...visited].join(' → ')}`);
}

for (const [theme, expected] of Object.entries(palette)) {
    test(`${theme} 工作区继承 Carbon & Mineral 实色及语义色`, () => {
        const tokens = themeTokens(theme);
        for (const [name, value] of Object.entries(expected)) assert.equal(color(tokens, name), value, `--${name}`);
        for (const [name, canonical] of Object.entries({
            'surface-canvas': 'bg', 'surface-rail': 'sub', 'surface-panel': 'panel', 'surface-hover': 'hover',
            'text-primary': 'ink', 'text-secondary': 'ink-2', 'text-muted': 'ink-3',
            success: 'ok', warning: 'ro', danger: 'err', 'el-color-primary': 'accent',
        })) assert.equal(color(tokens, name), expected[canonical], `--${name}`);
    });
}

const cssRoot = resolve(__dirname, '../../main/resources/static');
const shellCss = readFileSync(resolve(cssRoot, 'css/workspace-shell.css'), 'utf8');
const html = readFileSync(resolve(cssRoot, 'index.html'), 'utf8');
const themeCss = readFileSync(resolve(cssRoot, 'css/workspace-theme.css'), 'utf8');
const themeRules = [...`${themeCss}\n${shellCss}`.replace(/\/\*[\s\S]*?\*\//g, '').matchAll(/([^{}]+)\{([^{}]*)\}/g)];

function ruleColor(tokens, selector, property, scope = '.workspace-app') {
    const declaration = new RegExp(`(?:^|;)\\s*${property}:\\s*([^;!]+)`);
    const prefix = scope ? `${scope} ${selector}` : selector;
    const rule = themeRules.find(([, selectors, block]) => selectors.trim().startsWith(prefix) && declaration.test(block));
    const value = rule?.[2].match(declaration)?.[1].trim();
    const token = value?.match(/(?:^|\s)var\(--([\w-]+)\)$/)?.[1];
    return token ? color(tokens, token) : value;
}

function luminance(hex) {
    assert.match(hex, /^#[\da-f]{6}$/i);
    const rgb = hex.slice(1).match(/../g).map(pair => parseInt(pair, 16) / 255);
    const [r, g, b] = rgb.map(channel => channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4);
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

function contrast(foreground, background) {
    const lights = [foreground, background].map(luminance);
    return (Math.max(...lights) + 0.05) / (Math.min(...lights) + 0.05);
}

for (const theme of Object.keys(palette)) {
    test(`${theme} 登录和公共提取码输入的边界达到 3:1`, () => {
        const tokens = themeTokens(theme);
        const panel = color(tokens, 'surface-panel');
        const loginBorder = ruleColor(tokens, '.login-card .el-input__wrapper', 'border-color');
        const shareBorder = ruleColor(tokens, '.verify input:not(', 'border-color', '.workspace-share')
            ?? ruleColor(tokens, 'input', 'border', '.workspace-share');
        for (const [field, border] of [['登录', loginBorder], ['公开提取码', shareBorder]]) {
            const ratio = contrast(border, panel);
            assert.ok(ratio >= 3, `${field}输入边界对比度 ${ratio.toFixed(2)}:1`);
        }
    });

    test(`${theme} 选中导航、选项、弱强调按钮和通知计数达到 4.5:1`, () => {
        const tokens = themeTokens(theme);
        assert.match(html, /:aria-current="currentMenu === menu \? 'page' : undefined"/);
        assert.match(html, /class="side-link zone-shortcut-button"[^>]*:aria-current="currentMenu === 'files' && currentBucket === zone\.id \? 'location' : undefined"/);
        const active = '.side-link[aria-current]';
        const activeRatio = contrast(ruleColor(tokens, active, 'color', ''), ruleColor(tokens, active, 'background', ''));
        assert.ok(activeRatio >= 4.5, `选中导航和文件区对比度 ${activeRatio.toFixed(2)}:1`);
        for (const selector of [
            '.el-select-dropdown__item.is-selected',
            '.el-button--primary.is-plain:not(',
            '.message-center-trigger__count',
        ]) {
            const ratio = contrast(ruleColor(tokens, selector, 'color'), ruleColor(tokens, selector, 'background'));
            assert.ok(ratio >= 4.5, `${selector} 对比度 ${ratio.toFixed(2)}:1`);
        }
    });
}
