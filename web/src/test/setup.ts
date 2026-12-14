import '@testing-library/jest-dom/vitest';
import { cleanup, configure } from '@testing-library/react';
import { afterEach } from 'vitest';

// findBy and waitFor give up after 1 s by default. On a busy machine that is less than loading the run page on first use
// (it is a lazy import) or a debounce with the renders around it take, and the test fails without a defect. A wait
// still ends as soon as its condition holds, so the limit costs nothing; testTimeout in vite.config.ts is above it.
configure({ asyncUtilTimeout: 5_000 });

afterEach(() => {
  cleanup();
});
