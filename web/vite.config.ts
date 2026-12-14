import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';

// In development the dashboard talks to the API through the same /api prefix
// that nginx uses in production; the prefix is stripped before forwarding.
const apiTarget = process.env.FLOWYARD_API_URL ?? 'http://localhost:8080';

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: apiTarget,
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/api/, ''),
      },
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    // Room for more than one wait of src/test/setup.ts on a busy machine.
    testTimeout: 20_000,
    // Playwright specs in e2e/ run against a live stack with `pnpm e2e`, not here.
    include: ['src/**/*.test.{ts,tsx}'],
    // Raw CSS is read by the palette contrast test.
    css: { include: [/tokens\.css/] },
  },
});
