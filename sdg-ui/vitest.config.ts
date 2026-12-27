import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    include: ['src/test/**/*.test.{ts,tsx}'],
    css: false,
    testTimeout: 30_000,
    coverage: {
      provider: 'v8',
      include: ['src/**/*.{ts,tsx}'],
      exclude: [
        'src/generated/**',
        'src/test/**',
        'src/main.tsx',
        'src/wasm/duckdbWorkerClient.ts',
        '**/*.test.*',
        '**/*.d.ts',
      ],
      reporter: ['text', 'json-summary'],
      thresholds: {
        // Honest full-UI regression floor across all of src/ (components + logic)
        lines: 82,
        branches: 70,
        functions: 70,
        statements: 80,
        // Strict per-glob coverage gates for logic layers
        'src/api/**/*.ts': {
          lines: 90,
          branches: 80,
          functions: 90,
        },
        'src/hooks/**/*.ts': {
          lines: 90,
          branches: 80,
          functions: 90,
        },
        'src/utils/**/*.ts': {
          lines: 90,
          branches: 80,
          functions: 90,
        },
        'src/wasm/**/*.ts': {
          lines: 90,
          branches: 80,
          functions: 90,
        },
      },
    },
  },
});
