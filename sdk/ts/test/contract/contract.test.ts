import { execFile } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { describe, expect, it } from 'vitest';

/**
 * The SDK against a running API (ADR 0011, test 18). Needs FLOWYARD_URL and FLOWYARD_TOKEN, the SDK built and
 * `pnpm install` in examples/.
 */
const root = join(import.meta.dirname, '..', '..', '..', '..');
const cliPath = join(root, 'sdk', 'ts', 'dist', 'cli', 'main.js');
const url = process.env.FLOWYARD_URL ?? 'http://localhost:8080';
const run = promisify(execFile);

async function cli(args: string[], env: Record<string, string> = {}): Promise<{ code: number; out: string;
  err: string }> {
  try {
    const { stdout, stderr } = await run(process.execPath, [cliPath, ...args], { env: { ...process.env, ...env } });
    return { code: 0, out: stdout, err: stderr };
  } catch (e) {
    const failed = e as { code?: number; stdout?: string; stderr?: string };
    return { code: failed.code ?? -1, out: failed.stdout ?? '', err: failed.stderr ?? '' };
  }
}

const examples = ['etl-15', 'fanout-thumbnails', 'fanout-flaky', 'fanout-wide-200'];
const dir = mkdtempSync(join(tmpdir(), 'flowyard-contract-'));

describe('contract with a running API', () => {
  for (const name of examples) {
    it(`registers the YAML and TypeScript twins of ${name} as the JSON's version`, async () => {
      const json = await cli(['register', '--json', join(root, 'examples', `${name}.json`)]);
      expect(json.code, json.err).toBe(0);
      const version = (JSON.parse(json.out) as { version: number }).version;
      for (const twin of [join(root, 'examples', 'yaml', `${name}.flowyard.yaml`), join(root, 'examples', 'ts',
        `${name}.ts`)]) {
        const r = await cli(['register', '--json', twin]);
        expect(r.code, r.err).toBe(0);
        expect(JSON.parse(r.out)).toMatchObject({ outcome: 'unchanged', version });
        expect(r.err).not.toContain('ExperimentalWarning');
      }
    });
  }

  it('maps server-only violations to YAML lines', async () => {
    const file = join(dir, 'cycle.yaml');
    writeFileSync(file, 'name: contract-cycle\ntasks:\n  - key: a\n    handler: echo\n    dependsOn: [b]\n'
      + '  - key: b\n    handler: teleport\n    dependsOn: [a]\n');
    const r = await cli(['validate', file]);
    expect(r.code).toBe(1);
    expect(r.err).toContain(`${file}:2:1 CYCLE tasks: dependency cycle: a -> b -> a`);
    expect(r.err).toContain(`${file}:7:5 UNKNOWN_HANDLER tasks[1].handler:`);
  });

  it('exports a stored version as YAML that registers as unchanged', async () => {
    const exported = await cli(['export', 'fanout-thumbnails']);
    expect(exported.code, exported.err).toBe(0);
    const file = join(dir, 'exported.yaml');
    writeFileSync(file, exported.out);
    const r = await cli(['register', file]);
    expect(r.code, r.err).toBe(0);
    expect(r.out).toContain('fanout-thumbnails: unchanged version');
  });

  it('exits 3 with a wrong token', async () => {
    const r = await cli(['validate', join(root, 'examples', 'etl-15.json')], { FLOWYARD_TOKEN: 'wrong-token' });
    expect(r.code).toBe(3);
  });

  it('answers YAML posted to the API with a pointer to the compiler', async () => {
    const response = await fetch(new URL('/workflows', url), { method: 'POST', body: 'name: x\n', headers: {
      'Content-Type': 'application/yaml', Authorization: `Bearer ${process.env.FLOWYARD_TOKEN ?? ''}` } });
    expect(response.status).toBe(415);
    expect(await response.text()).toContain('flowyard compile');
  });
});
