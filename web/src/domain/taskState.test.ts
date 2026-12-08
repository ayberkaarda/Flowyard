import { describe, expect, it } from 'vitest';
import { TASK_STATES, TASK_STATE_META, isTaskState } from './taskState';
import tokensCss from '../styles/tokens.css?raw';

function tokenValue(name: string): string {
  const match = new RegExp(`${name}:\\s*(#[0-9a-fA-F]{6})`).exec(tokensCss);
  if (!match?.[1]) throw new Error(`Token ${name} is not a hex colour in tokens.css`);
  return match[1];
}

function luminance(hex: string): number {
  const channels = [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16) / 255);
  const [r = 0, g = 0, b = 0] = channels.map((c) =>
    c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4,
  );
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

function contrast(a: string, b: string): number {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x) as [number, number];
  return (hi + 0.05) / (lo + 0.05);
}

describe('task state palette', () => {
  it('covers exactly the engine states', () => {
    expect(Object.keys(TASK_STATE_META).sort()).toEqual([...TASK_STATES].sort());
  });

  it('gives every state its own colour', () => {
    const colours = TASK_STATES.map((s) => tokenValue(TASK_STATE_META[s].token).toLowerCase());
    expect(new Set(colours).size).toBe(TASK_STATES.length);
  });

  it.each(TASK_STATES)('%s meets WCAG AA text contrast on node and panel surfaces', (state) => {
    const fg = tokenValue(TASK_STATE_META[state].token);
    for (const surface of ['--surface-1', '--surface-2']) {
      expect(contrast(fg, tokenValue(surface))).toBeGreaterThanOrEqual(4.5);
    }
  });

  it('recognises valid state strings only', () => {
    expect(isTaskState('RUNNING')).toBe(true);
    expect(isTaskState('running')).toBe(false);
    expect(isTaskState(42)).toBe(false);
  });
});
