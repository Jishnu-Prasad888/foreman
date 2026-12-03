import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// `npm run dev` proxies the API to a local controller (DBO_CONTROLLER, default :8420).
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: { '/api': process.env.DBO_CONTROLLER ?? 'http://127.0.0.1:8420' },
  },
  build: { outDir: 'dist', emptyOutDir: true, chunkSizeWarningLimit: 800 },
})
