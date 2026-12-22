import assert from 'node:assert/strict';
import { test } from 'node:test';
import flow from '../dist/core/flow.js';

const { lostText, parseFlow } = flow;

test('notices dropped keys, but accepts masks, passwords and capitals', () => {
  assert.equal(lostText('wifi', 'Search', 'Search'), true);
  assert.equal(lostText('wifi', 'Search', 'i'), true);
  assert.equal(lostText('wifi', 'Search', 'Wifi'), false);
  assert.equal(lostText('11987654321', '', '(11) 98765-4321'), false);
  assert.equal(lostText('secret', 'Password', '••••••'), false);
  assert.equal(lostText('wifi', 'wifi', 'wifi'), false);
  assert.equal(lostText('wifi', '', undefined), false);
});

test('splits on ">" and line breaks, with or without quotes', () => {
  assert.deepEqual(parseFlow('open com.app > tap "Sign in"\n  type \'a b\' > clear\r\nwait Don\'t panic > key ENTER'), [
    { action: 'open', argument: 'com.app' },
    { action: 'tap', argument: 'Sign in' },
    { action: 'type', argument: 'a b' },
    { action: 'clear', argument: '' },
    { action: 'wait', argument: "Don't panic" },
    { action: 'key', argument: 'ENTER' },
  ]);
});

test('quotes protect separators and escapes', () => {
  assert.deepEqual(parseFlow('tap "A > B" > type "say \\"hi\\""'), [
    { action: 'tap', argument: 'A > B' },
    { action: 'type', argument: 'say "hi"' },
  ]);
});

test('rejects a bad script before running anything', () => {
  for (const script of [
    '',
    'jump up',
    'toString x',
    'tap',
    'tap "open quote',
    'tap "a" b',
    'clear all',
    'scroll sideways',
    'sleep soon',
    'tap A > oops',
  ]) {
    assert.throws(() => parseFlow(script), /flow/, script);
  }
});
