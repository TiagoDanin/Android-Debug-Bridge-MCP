import assert from 'node:assert/strict';
import { test } from 'node:test';
import ui from '../dist/core/ui.js';
import xmlParser from '../dist/utils/xmlParser.js';

const DATE_ID = 'com.google.android.apps.nexuslauncher:id/date';
const tree = await xmlParser.parseUIAutomatorXML(
  `<hierarchy rotation="0"><node text="Tue, Dec 22" resource-id="${DATE_ID}" class="android.widget.TextView" package="p" content-desc="" clickable="true" enabled="true" bounds="[0,0][100,50]"></node></hierarchy>`
);
const count = (query) => ui.findElements(tree, query).length;

test('free text ignores the package inside a resource-id', () => {
  assert.equal(count({ query: 'Apps' }), 0);
  assert.equal(count({ query: 'date' }), 1);
});

test('a full id still matches, as free text or as resourceId', () => {
  assert.equal(count({ query: DATE_ID }), 1);
  assert.equal(count({ resourceId: DATE_ID }), 1);
  assert.equal(count({ resourceId: 'nexuslauncher' }), 1);
});
