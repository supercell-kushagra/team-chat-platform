import tailwindcss from '@tailwindcss/vite'
import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// In development the Vite server proxies /api, /actuator and (later) /ws to the backend, so the
// browser sees one origin, exactly like production where Caddy serves the app and proxies them.
export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      // Attachments: the browser's Host header is passed on unchanged, because the link's signature covers it.
      '/files': 'http://localhost:23900',
      '/actuator': 'http://localhost:8080',
      '/ws': { target: 'ws://localhost:8080', ws: true },
    },
  },
})
