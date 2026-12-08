import { describe, expect, it } from 'vitest';
import tokensCss from '../styles/tokens.css?raw';
import { DISPLAY_STATES, DISPLAY_STATE_META, TASK_STATES, displayStateOf } from './taskState';

// The dark block is the rule that starts a line; the file header also mentions the selector.
const [lightCss = '', darkCss = ''] = tokensCss.split(/^\[data-theme='dark'\] \{/m);

function token(css: string, name: string): string {
  const match = new RegExp(`${name}:\\s*(#[0-9a-fA-F]{6})\\b`).exec(css);
  if (!match?.[1]) throw new Error(`Token ${name} is not a hex colour`);
  return match[1];
}

function luminance(hex: string): number {
  const [r = 0, g = 0, b = 0] = [1, 3, 5]
    .map((i) => parseInt(hex.slice(i, i + 2), 16) / 255)
    .map((c) => (c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4));
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

function contrast(a: string, b: string): number {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x) as [number, number];
  return (hi + 0.05) / (lo + 0.05);
}

const STATE_TOKENS = ['succeeded', 'running', 'ready', 'retry', 'pending', 'dead', 'upstream', 'cancelled'] as const;
const themes = [
  ['light', lightCss],
  ['dark', darkCss],
] as const;

describe('display states', () => {
  it('has a label and a non-colour cue for every state', () => {
    for (const state of DISPLAY_STATES) {
      expect(DISPLAY_STATE_META[state].label).not.toBe('');
      expect(DISPLAY_STATE_META[state].cue).not.toBe('');
    }
  });

  it('maps every engine state', () => {
    for (const state of TASK_STATES) expect(DISPLAY_STATES).toContain(displayStateOf({ state, attempt: 0 }));
  });

  it('shows a backed-off retry as retrying until it is available again', () => {
    const now = Date.parse('2026-12-08T14:00:00Z');
    const task = { state: 'READY' as const, attempt: 1, availableAt: '2026-12-08T14:00:05Z' };
    expect(displayStateOf(task, now)).toBe('retry');
    expect(displayStateOf(task, now + 6000)).toBe('ready');
    expect(displayStateOf({ ...task, attempt: 0 }, now)).toBe('ready');
  });
});

describe.each(themes)('%s palette', (_theme, css) => {
  it.each(['--fy-ink', '--fy-ink-2', '--fy-ink-3'])('%s reads at AA on canvas and surface', (name) => {
    for (const surface of ['--fy-bg', '--fy-surface']) {
      expect(contrast(token(css, name), token(css, surface))).toBeGreaterThanOrEqual(4.5);
    }
  });

  it.each(STATE_TOKENS)('%s chip text reads at AA on its tint', (state) => {
    expect(contrast(token(css, `--fy-st-${state}-ink`), token(css, `--fy-st-${state}-soft`))).toBeGreaterThanOrEqual(4.5);
  });

  it('gives every filled state its own colour', () => {
    const filled = STATE_TOKENS.filter((s) => s !== 'pending').map((s) => token(css, `--fy-st-${s}`).toLowerCase());
    expect(new Set(filled).size).toBe(filled.length);
  });

  it('keeps the accent readable as link text', () => {
    expect(contrast(token(css, '--fy-accent'), token(css, '--fy-surface'))).toBeGreaterThanOrEqual(4.5);
  });
});
