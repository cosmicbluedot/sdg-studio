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
      include: ['src/api/**/*.ts', 'src/hooks/**/*.ts', 'src/utils/**/*.ts'],
      exclude: ['src/generated/**', 'src/test/**', '**/*.test.*', '**/*.d.ts'],
      reporter: ['text', 'json-summary'],
      thresholds: {
        lines: 90,
        branches: 80,
        functions: 90,
      },
    },
  },
});
