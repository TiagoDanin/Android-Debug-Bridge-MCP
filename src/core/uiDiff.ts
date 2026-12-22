import { ProcessedUIData, UIElement, inlineLabel } from '../utils/xmlParser.js';

/** The elements `formatUI` prints, in document order; bare containers are left out. */
function shown(tree: ProcessedUIData): UIElement[] {
  const listed = new Set([
    ...tree.texts,
    ...tree.buttons,
    ...tree.inputs,
    ...tree.switches,
    ...tree.scrollables,
  ]);

  return tree.all.filter((element) => listed.has(element));
}

/** What makes it the same element. An input's text is its value, not its identity. */
function identity(element: UIElement): string {
  return JSON.stringify([
    element.type,
    element.className,
    element.resourceId,
    element.contentDesc,
    element.type === 'input' ? '' : element.text,
  ]);
}

function describe(element: UIElement): string {
  const label = inlineLabel(element.text || element.contentDesc);
  const flags = [
    ['switch', 'checkbox', 'radio'].includes(element.type) ? (element.checked ? 'ON' : 'OFF') : '',
    element.selected ? 'selected' : '',
    element.enabled ? '' : 'disabled',
  ].filter(Boolean);

  return [
    `${element.type} "${label}"`,
    element.resourceId ? `id=${element.resourceId}` : '',
    flags.length ? `[${flags.join(', ')}]` : '',
  ]
    .filter(Boolean)
    .join(' ');
}

const located = (element: UIElement): string =>
  `${describe(element)} at (${element.center.x}, ${element.center.y})`;

const state = (element: UIElement): string =>
  `${located(element)} ${element.size.width}x${element.size.height}`;

/**
 * What changed between two screens, one line per element: `+` appeared,
 * `-` is gone, `~` moved or changed state (shown as it is now).
 */
export function diffUI(before: ProcessedUIData, after: ProcessedUIData): string {
  const previous = new Map<string, UIElement[]>();

  for (const element of shown(before)) {
    const key = identity(element);
    previous.set(key, [...(previous.get(key) ?? []), element]);
  }

  const current = shown(after);
  const lines: string[] = [];

  for (const element of current) {
    const match = previous.get(identity(element))?.shift();

    if (!match) lines.push(`+ ${located(element)}`);
    else if (state(match) !== state(element)) lines.push(`~ ${located(element)}`);
  }

  for (const element of [...previous.values()].flat()) {
    lines.push(`- ${describe(element)}`);
  }

  if (lines.length === 0) return `UI unchanged (${current.length} elements)\n`;

  return `UI CHANGES since the last snapshot (+ new, - gone, ~ moved or changed; everything else is the same, ${current.length} elements in total):\n${lines.join('\n')}\n`;
}
