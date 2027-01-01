import { defineConfig } from 'vitest/config'
import react from '@vitejs/plugin-react'

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/trading': { target: 'ws://127.0.0.1:8080', ws: true, changeOrigin: false },
      '/api': {
        target: 'http://127.0.0.1:8080',
        changeOrigin: false,
      }
    }
  },
  test: {
    globals: true,
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.ts'],
    include: ['src/**/*.{test,spec}.{ts,tsx}'],
    coverage: {
      provider: 'v8',
      reporter: ['text', 'html'],
      include: ['src/components/**/*.tsx', 'src/services/**/*.ts', 'src/store/**/*.ts'],
    },
  },
})
