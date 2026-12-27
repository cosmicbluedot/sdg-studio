import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': {
        target: 'http://localhost:8080',
        changeOrigin: true,
      },
      '/actuator': {
        target: 'http://localhost:8080',
        changeOrigin: true,
      },
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    chunkSizeWarningLimit: 350,
    rolldownOptions: {
      output: {
        codeSplitting: {
          groups: [
            {
              name: 'vendor-react',
              priority: 40,
              test: /\/node_modules\/(react|react-dom|scheduler)\//,
            },
            {
              name: 'vendor-query',
              priority: 35,
              test: /\/node_modules\/@tanstack\/(react-query|query-core)\//,
            },
            {
              name: 'vendor-icons',
              priority: 30,
              test: /\/node_modules\/lucide-react\//,
            },
            {
              name: 'vendor-fonts',
              priority: 30,
              test: /\/node_modules\/@fontsource-variable\//,
            },
            {
              name: 'vendor-mantine',
              priority: 25,
              test: /\/node_modules\/(@mantine\/(?!dropzone\/)|@floating-ui\/)/,
            },
            {
              name: 'vendor-dropzone',
              priority: 10,
              test: /\/node_modules\/(@mantine\/dropzone|react-dropzone|file-selector|attr-accept)\//,
            },
            {
              name: 'vendor-codemirror',
              priority: 10,
              test: /\/node_modules\/(codemirror|@codemirror\/|@lezer\/)/,
            },
            {
              name: 'vendor-xyflow',
              priority: 10,
              test: /\/node_modules\/(@xyflow\/(react|system)|d3-)/,
            },
            {
              name: 'vendor-duckdb',
              priority: 10,
              test: /\/node_modules\/(@duckdb\/|apache-arrow\/)/,
            },
          ],
        },
      },
    },
  },
});
