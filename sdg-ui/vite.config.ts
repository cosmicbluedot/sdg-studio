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
    rollupOptions: {
      output: {
        manualChunks(id) {
          const normalized = id.replace(/\\/g, '/');
          const marker = '/node_modules/';
          const idx = normalized.lastIndexOf(marker);
          if (idx === -1) return undefined;
          const pkgPath = normalized.slice(idx + marker.length);
          const pkg = pkgPath.startsWith('@')
            ? pkgPath.split('/').slice(0, 2).join('/')
            : pkgPath.split('/')[0];
          if (pkg === 'react' || pkg === 'react-dom' || pkg === 'scheduler') {
            return 'vendor-react';
          }
          if (pkg === '@tanstack/react-query' || pkg === '@tanstack/query-core') {
            return 'vendor-query';
          }
          if (pkg === 'codemirror' || pkg.startsWith('@codemirror/') || pkg.startsWith('@lezer/')) {
            return 'vendor-codemirror';
          }
          if (pkg === '@xyflow/react' || pkg === '@xyflow/system' || pkg.startsWith('d3-')) {
            return 'vendor-xyflow';
          }
          if (pkg === '@mantine/dropzone' || pkg === 'react-dropzone' || pkg === 'file-selector' || pkg === 'attr-accept') {
            return 'vendor-dropzone';
          }
          if (pkg.startsWith('@mantine/') || pkg.startsWith('@floating-ui/')) {
            return 'vendor-mantine';
          }
          if (pkg === 'lucide-react') {
            return 'vendor-icons';
          }
          if (pkg.startsWith('@fontsource-variable/')) {
            return 'vendor-fonts';
          }
          return undefined;
        },
      },
    },
  },
});
