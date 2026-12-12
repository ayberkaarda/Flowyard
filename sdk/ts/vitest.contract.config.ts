import { defineConfig } from 'vitest/config';

// Contract tests need a running API: FLOWYARD_URL and FLOWYARD_TOKEN (ADR 0011, test 18).
export default defineConfig({
  test: {
    include: ['test/contract/**/*.test.ts'],
    testTimeout: 60_000,
    fileParallelism: false,
  },
});
