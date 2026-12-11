// Runs the page's card renderer outside a browser: a malformed answer must not stop adjacent cards.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
const html = readFileSync(new URL('./index.html', import.meta.url), 'utf8');
const js = html.slice(html.indexOf('const esc='), html.indexOf('function rows(){'));
const { card } = new Function(js + '; return { card };')();
const good = { meaning: 'm', targets: { en: [{ phrase: 'p', closeness: 'exact', note: 'n', example: 'e' }] }, false_friends: ['x'] };
const row = c => ({ runs: { k: { card: c, score: 3, note: '' } } });
test('a well-formed answer renders its variants', () => {
  assert.match(card(row(good), 'k', 'L'), /<b>p<\/b>/);
});
test('malformed fields are skipped, not thrown', () => {
  for (const bad of [{ false_friends: 'oops' }, { targets: { en: 'oops' } }, { targets: { en: [null, 3] } }, { targets: [] }, 'string answer']) {
    assert.doesNotThrow(() => card(row(bad), 'k', 'L'));
  }
});
test('adjacent cards still render around a malformed one', () => {
  const out = [good, { false_friends: 'oops', targets: { en: 'x' } }, good].map(c => card(row(c), 'k', 'L'));
  assert.match(out[0], /<b>p<\/b>/); assert.match(out[2], /<b>p<\/b>/);
});
