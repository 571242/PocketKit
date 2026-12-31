#!/usr/bin/env node
// Run from the project root:
//   npm --prefix tools/web-a11y-selftest ci
//   node tools/web-a11y-selftest.js
//
// Automated WCAG 2.2 SC 1.3.1 (landmarks & headings) and SC 4.1.3 (ARIA live regions)
// regression gate for all four PocketKit web surfaces.

'use strict';

const fs = require('fs');
const path = require('path');
const assert = require('assert');
const { createRequire } = require('module');

const ROOT = path.resolve(__dirname, '..');
const PKG_DIR = path.join(__dirname, 'web-a11y-selftest');
const localRequire = createRequire(path.join(PKG_DIR, 'package.json'));

let JSDOM;
let axeSource;
try {
  ({ JSDOM } = localRequire('jsdom'));
  axeSource = fs.readFileSync(localRequire.resolve('axe-core/axe.min.js'), 'utf8');
} catch (err) {
  console.error(
    'Missing web-a11y-selftest dependencies. Run:\n  npm --prefix tools/web-a11y-selftest ci'
  );
  console.error(err.message);
  process.exit(1);
}

const AXE_RULES = ['landmark-one-main', 'region', 'page-has-heading-one'];

function readAsset(relPath) {
  return fs.readFileSync(path.join(ROOT, relPath), 'utf8');
}

function renderReaderTemplate(template, dark) {
  const tokens = dark
    ? {
        '{{SCHEME}}': 'dark',
        '{{BG}}': '#101B2B',
        '{{INK}}': '#E7EEFC',
        '{{MUTED}}': '#A8B8D1',
        '{{ACCENT}}': '#9BBCFF',
        '{{RULE}}': '#40516C',
        '{{CODE_BG}}': '#1B293E',
        '{{SELECTION}}': '#2C4470',
      }
    : {
        '{{SCHEME}}': 'light',
        '{{BG}}': '#F3F6FB',
        '{{INK}}': '#172D4D',
        '{{MUTED}}': '#61718A',
        '{{ACCENT}}': '#2264DC',
        '{{RULE}}': '#D7E0ED',
        '{{CODE_BG}}': '#E9EFF8',
        '{{SELECTION}}': '#BBD3FA',
      };
  let html = template;
  for (const [k, v] of Object.entries(tokens)) {
    html = html.split(k).join(v);
  }
  return html
    .split('{{TITLE}}').join('第一章')
    .split('{{FONT}}').join('17')
    .split('{{WIDTH}}').join('760')
    .split('{{BODY}}').join('<h1>第一章</h1><p>正文内容。</p>');
}

/**
 * Extracts the Video Helper shadow.innerHTML template literal from BrowserScript.java.
 */
function extractVideoHelperShadowHtml(javaSource) {
  const startMarker = 'shadow.innerHTML = `';
  const startIdx = javaSource.indexOf(startMarker);
  assert(startIdx !== -1, 'BrowserScript.java must contain Video Helper shadow.innerHTML template');
  const endMarker = '`;\\n"';
  const endIdx = javaSource.indexOf(endMarker, startIdx);
  assert(endIdx !== -1, 'BrowserScript.java shadow.innerHTML template must terminate cleanly');

  const rawBlock = javaSource.slice(startIdx + startMarker.length, endIdx);
  // Unwrap Java string concatenation lines: `" ... \n"`
  const lines = rawBlock.split('\n');
  const htmlLines = [];
  for (const line of lines) {
    const match = line.match(/"((?:\\.|[^"\\])*)"/);
    if (!match) continue;
    const unescaped = match[1]
      .replace(/\\n$/g, '')
      .replace(/\\"/g, '"')
      .replace(/\\\\/g, '\\');
    htmlLines.push(unescaped);
  }
  return htmlLines.join('\n').trim();
}

async function runAxeOnHtml(html, options = {}) {
  const dom = new JSDOM(html, {
    url: options.url || 'http://localhost/',
    pretendToBeVisual: true,
    runScripts: 'outside-only',
  });
  const { window } = dom;
  const { document } = window;

  if (options.dark && document.body) {
    document.body.classList.add('dark');
  }
  if (typeof options.beforeAxe === 'function') {
    options.beforeAxe(window, document);
  }

  // JSDOM omits elementFromPoint/elementsFromPoint, which axe-core's page-level rules call.
  if (typeof document.elementFromPoint !== 'function') {
    document.elementFromPoint = () => null;
  }
  if (typeof document.elementsFromPoint !== 'function') {
    document.elementsFromPoint = () => [];
  }

  // Inject axe-core into the JSDOM window
  window.eval(axeSource);
  const results = await window.axe.run(document, {
    runOnly: { type: 'rule', values: AXE_RULES },
  });

  return { dom, window, document, results };
}

function assertZeroViolations(label, results) {
  if (results.incomplete.length > 0) {
    const summary = results.incomplete
      .map((v) => `${v.id}: ${v.error ? v.error.message : v.help}`)
      .join('\n  ');
    assert.fail(`${label} has incomplete axe-core rules (runtime error?):\n  ${summary}`);
  }
  if (results.violations.length > 0) {
    const summary = results.violations
      .map((v) => `${v.id}: ${v.help} (${v.nodes.map((n) => n.target.join(' ')).join(', ')})`)
      .join('\n  ');
    assert.fail(`${label} has axe-core violations:\n  ${summary}`);
  }
  const passedIds = new Set(results.passes.map((p) => p.id));
  for (const ruleId of AXE_RULES) {
    assert(passedIds.has(ruleId), `${label}: expected axe-core rule "${ruleId}" to pass`);
  }
}

function assertLiveRegion(docOrRoot, selector, expectedRole, expectedLive, label) {
  const el = docOrRoot.querySelector(selector);
  assert(el, `${label}: missing element ${selector}`);
  assert.strictEqual(
    el.getAttribute('role'),
    expectedRole,
    `${label}: ${selector} must have role="${expectedRole}"`
  );
  if (expectedLive) {
    assert.strictEqual(
      el.getAttribute('aria-live'),
      expectedLive,
      `${label}: ${selector} must have aria-live="${expectedLive}"`
    );
  }
}

async function checkLanShare() {
  const html = readAsset('app/src/main/assets/lanshare/index.html');
  for (const dark of [false, true]) {
    const modeLabel = `lanshare/index.html (${dark ? 'dark' : 'light'})`;
    const { document, results, dom } = await runAxeOnHtml(html, { dark });
    assertZeroViolations(modeLabel, results);
    assert.strictEqual(document.querySelectorAll('main').length, 1, `${modeLabel}: must have exactly one <main>`);
    assert.strictEqual(document.querySelectorAll('h1').length, 1, `${modeLabel}: must have one <h1>`);

    assertLiveRegion(document, '#link-pill', 'status', 'polite', modeLabel);
    assertLiveRegion(document, '#upload-status', 'status', 'polite', modeLabel);
    assertLiveRegion(document, '#file-status', 'status', 'polite', modeLabel);
    assertLiveRegion(document, '#text-status', 'status', 'polite', modeLabel);
    assertLiveRegion(document, '#alert-region', 'alert', 'assertive', modeLabel);

    const main = document.querySelector('main');
    assert(main.contains(document.querySelector('#alert-region')), `${modeLabel}: #alert-region must be inside <main>`);
    assert.strictEqual(main.querySelectorAll('section.card').length, 3, `${modeLabel}: all 3 card sections must be inside <main>`);
    assert(main.contains(document.querySelector('p.note')), `${modeLabel}: warning note must be inside <main>`);
    dom.window.close();
  }

  // Verify polling deduplication in lanshare script
  const dom = new JSDOM(html, {
    url: 'http://127.0.0.1:8080/',
    pretendToBeVisual: true,
    runScripts: 'dangerously',
    beforeParse(win) {
      win.setInterval = () => 1;
      win.scrollTo = () => {};
      win.fetch = () =>
        Promise.resolve({
          ok: true,
          json: () => Promise.resolve({ files: [], messages: [] }),
        });
    },
  });
  await new Promise((r) => setTimeout(r, 20));
  const pill = dom.window.document.getElementById('link-pill');
  assert.strictEqual(pill.textContent, '已连接', 'lanshare: initial poll sets connected state');

  let pillWrites = 0;
  const origDesc = Object.getOwnPropertyDescriptor(dom.window.Node.prototype, 'textContent');
  Object.defineProperty(pill, 'textContent', {
    get() {
      return origDesc.get.call(this);
    },
    set(val) {
      pillWrites++;
      origDesc.set.call(this, val);
    },
    configurable: true,
  });

  // Trigger manual refresh with identical response; pill textContent must not be rewritten
  dom.window.document.getElementById('refresh').click();
  await new Promise((r) => setTimeout(r, 20));
  assert.strictEqual(pillWrites, 0, 'lanshare: unchanged polling response must not rewrite #link-pill textContent');
  dom.window.close();
}

async function checkMockLocation() {
  const html = readAsset('app/src/main/assets/mock_location.html');
  for (const mode of ['fixed', 'footprint']) {
    for (const dark of [false, true]) {
      const label = `mock_location.html (${mode}, ${dark ? 'dark' : 'light'})`;
      const { document, results, dom } = await runAxeOnHtml(html, {
        url: `http://localhost/mock_location.html?mode=${mode}${dark ? '&dark=1' : ''}`,
        dark,
        beforeAxe(win, doc) {
          doc.body.classList.add(mode);
        },
      });
      assertZeroViolations(label, results);
      assert.strictEqual(document.querySelectorAll('main').length, 1, `${label}: must have exactly one <main>`);
      assert.strictEqual(document.getElementById('app').tagName, 'MAIN', `${label}: #app must be <main>`);
      const h1 = document.querySelector('h1');
      assert(h1 && h1.textContent.trim().length > 0, `${label}: must have non-empty <h1>`);

      assertLiveRegion(document, '#banner', 'alert', 'assertive', label);
      assertLiveRegion(document, '#status', 'status', 'polite', label);
      assertLiveRegion(document, '#mapstatus', 'status', 'polite', label);
      assertLiveRegion(document, '#results', 'status', 'polite', label);
      dom.window.close();
    }
  }

  // Verify #stext write deduplication on repeated identical status updates
  const dom = new JSDOM(html, {
    url: 'http://localhost/mock_location.html?mode=footprint',
    pretendToBeVisual: true,
    runScripts: 'dangerously',
    beforeParse(win) {
      win.setInterval = () => 1;
      win.setTimeout = () => 1;
      win.clearTimeout = () => {};
      win.requestAnimationFrame = () => 1;
      win.ToolboxMock = {
        toGcj02: (v) => v,
        toWgs84: (v) => v,
        status: () => JSON.stringify({ state: 'running', lat: 31.22, lng: 121.44, total: 100, travelled: 20, multiplier: 1 }),
        permitted: () => true,
        locationEnabled: () => true,
        developerOptionsEnabled: () => true,
      };
    },
  });
  const doc = dom.window.document;
  assert(
    doc.querySelector('h1').textContent.includes('足迹'),
    'mock_location.html: visually hidden <h1> should reflect footprint mode'
  );
  const stext = doc.getElementById('stext');
  let stextWrites = 0;
  const origDesc = Object.getOwnPropertyDescriptor(dom.window.Node.prototype, 'textContent');
  Object.defineProperty(stext, 'textContent', {
    get() {
      return origDesc.get.call(this);
    },
    set(val) {
      stextWrites++;
      origDesc.set.call(this, val);
    },
    configurable: true,
  });

  const sameStatus = JSON.stringify({ state: 'running', lat: 31.22, lng: 121.44, total: 100, travelled: 20, multiplier: 1 });
  dom.window.MockUI.onStatus(sameStatus);
  assert.strictEqual(stextWrites, 0, 'mock_location.html: identical status poll must not rewrite #stext');

  const changedStatus = JSON.stringify({ state: 'running', lat: 31.23, lng: 121.45, total: 100, travelled: 35, multiplier: 1 });
  dom.window.MockUI.onStatus(changedStatus);
  assert.strictEqual(stextWrites, 1, 'mock_location.html: changed status must update #stext once');
  dom.window.close();
}

async function checkReader() {
  const template = readAsset('app/src/main/assets/reader/reader.html');
  assert(template.includes("script-src 'none'"), "reader.html: must preserve strict script-src 'none' CSP");
  assert(!template.includes('<script'), 'reader.html: must not contain any <script> tags');

  for (const dark of [false, true]) {
    const label = `reader/reader.html (${dark ? 'dark' : 'light'})`;
    const rendered = renderReaderTemplate(template, dark);
    const { document, results, dom } = await runAxeOnHtml(rendered, { dark });
    assertZeroViolations(label, results);
    assert.strictEqual(document.querySelectorAll('main').length, 1, `${label}: must have exactly one <main>`);
    assert(document.querySelector('main.doc'), `${label}: <main class="doc"> must wrap body`);
    dom.window.close();
  }
}

async function checkVideoHelperShadowDom() {
  const javaSource = readAsset('app/src/main/java/cn/xianhua/pocketkit/browser/BrowserScript.java');
  const shadowHtml = extractVideoHelperShadowHtml(javaSource);

  // Verify deduplication guard in BrowserScript.java
  assert(
    javaSource.includes('stat.textContent !== nextStat'),
    'BrowserScript.java: state.updateUI must deduplicate stat.textContent updates'
  );

  for (const expanded of [false, true]) {
    const label = `BrowserScript Video Helper Shadow DOM (${expanded ? 'expanded' : 'collapsed'})`;
    const hostPage = '<!DOCTYPE html><html lang="zh-CN"><head><title>Host</title></head><body><main><h1>Host Page</h1><p>Video host</p></main></body></html>';
    const { document, results, dom } = await runAxeOnHtml(hostPage, {
      beforeAxe(win, doc) {
        const host = doc.createElement('div');
        host.id = 'pk-vh-host';
        const shadow = host.attachShadow({ mode: 'open' });
        shadow.innerHTML = shadowHtml;
        if (expanded) {
          shadow.getElementById('pill').style.display = 'none';
          shadow.getElementById('panel').style.display = 'block';
          shadow.getElementById('stat').textContent = '视频 1 · 实际 1.5x · 续播 0 · 抖动 0';
        }
        doc.body.appendChild(host);
      },
    });

    assertZeroViolations(label, results);
    assert.strictEqual(document.querySelectorAll('main').length, 1, `${label}: host page must still have only one <main>`);

    const shadow = document.getElementById('pk-vh-host').shadowRoot;
    assert.strictEqual(shadow.querySelectorAll('main').length, 0, `${label}: Shadow DOM must not introduce a second <main>`);

    const landmark = shadow.querySelector('aside[aria-label], [role="region"][aria-label], [role="complementary"][aria-label]');
    assert(landmark, `${label}: Shadow DOM must wrap controls in a named landmark (<aside aria-label="..."> or role="region")`);
    assert(landmark.contains(shadow.getElementById('pill')), `${label}: #pill must be inside named landmark`);
    assert(landmark.contains(shadow.getElementById('panel')), `${label}: #panel must be inside named landmark`);

    assertLiveRegion(shadow, '#stat', 'status', 'polite', label);
    dom.window.close();
  }
}

async function checkNegativeGuards() {
  // Verify axe-core gate actually fails if <main> is removed from lanshare
  const brokenLan = readAsset('app/src/main/assets/lanshare/index.html')
    .replace('<main>', '<div>')
    .replace('</main>', '</div>');
  const lanRes = await runAxeOnHtml(brokenLan);
  assert(
    lanRes.results.violations.some((v) => v.id === 'landmark-one-main'),
    'Negative check: removing <main> must trigger landmark-one-main violation'
  );
  lanRes.dom.window.close();

  // Verify axe-core gate actually fails if <h1> is removed from mock_location
  const brokenMock = readAsset('app/src/main/assets/mock_location.html').replace(
    /<h1[^>]*>[\s\S]*?<\/h1>/,
    ''
  );
  const mockRes = await runAxeOnHtml(brokenMock);
  assert(
    mockRes.results.violations.some((v) => v.id === 'page-has-heading-one'),
    'Negative check: removing <h1> must trigger page-has-heading-one violation'
  );
  mockRes.dom.window.close();
}

async function main() {
  await checkLanShare();
  await checkMockLocation();
  await checkReader();
  await checkVideoHelperShadowDom();
  await checkNegativeGuards();
  console.log(
    'PASS: axe-core landmarks, headings, ARIA live regions, and status write deduplication verified across lanshare, mock_location, reader, and Video Helper Shadow DOM'
  );
}

main().catch((err) => {
  console.error('FAIL:', err && err.stack ? err.stack : err);
  process.exit(1);
});
