import assert from 'node:assert/strict';
import { test } from 'node:test';
import uiDiff from '../dist/core/uiDiff.js';
import xmlParser from '../dist/utils/xmlParser.js';

const node = ({ text = '', cls = 'TextView', id = '', y = 0, checked = false }) =>
  `<node text="${text}" resource-id="${id}" class="android.widget.${cls}" package="p" content-desc="" checked="${checked}" clickable="false" enabled="true" bounds="[0,${y}][100,${y + 50}]"></node>`;

const diff = async (before, after) => {
  const [a, b] = await Promise.all(
    [before, after].map((nodes) =>
      xmlParser.parseUIAutomatorXML(`<hierarchy rotation="0">${nodes.map(node).join('')}</hierarchy>`)
    )
  );
  return uiDiff.diffUI(a, b);
};

test('an identical screen is one line', async () => {
  const screen = [{ text: 'Home' }, { text: 'Home', y: 60 }];
  assert.equal(await diff(screen, screen), 'UI unchanged (2 elements)\n');
});

test('reports new, gone, moved and toggled elements only', async () => {
  const wifi = { text: 'Wi-Fi', cls: 'Switch' };
  const output = await diff(
    [{ text: 'Title' }, { text: 'Old' }, { text: 'Row', y: 100 }, wifi],
    [{ text: 'Title' }, { text: 'Row', y: 200 }, { ...wifi, checked: true }, { text: 'New' }]
  );

  assert.deepEqual(output.trim().split('\n').slice(1), [
    '~ text "Row" at (50, 225)',
    '~ switch "Wi-Fi" [ON] at (50, 25)',
    '+ text "New" at (50, 25)',
    '- text "Old"',
  ]);
});

test('typing changes an input instead of replacing it', async () => {
  const field = { cls: 'EditText', id: 'email' };
  const output = await diff([field], [{ ...field, text: 'a@b.c' }]);
  assert.deepEqual(output.trim().split('\n').slice(1), ['~ input "a@b.c" id=email at (50, 25)']);
});
