import { describe, expect, it } from 'vitest';
import { workerConnection, workerConnectionLabel, workerCredential } from './worker';

describe('the colon rule', () => {
  it('reads a colon as the worker API and none as the database', () => {
    expect(workerConnection('compose:go-1')).toBe('worker-api');
    expect(workerConnection('worker-1')).toBe('database');
    expect(workerConnection('a:b:c')).toBe('worker-api');
    expect(workerConnection('')).toBe('database');
  });

  it('names the credential before the first colon', () => {
    expect(workerCredential('compose:go-1')).toBe('compose');
    expect(workerCredential('a:b:c')).toBe('a');
    expect(workerCredential('worker-1')).toBeNull();
    expect(workerCredential(':x')).toBeNull();
  });

  it('labels the two kinds', () => {
    expect(workerConnectionLabel('compose:go-1')).toBe('Remote');
    expect(workerConnectionLabel('worker-1')).toBe('Java');
  });
});
