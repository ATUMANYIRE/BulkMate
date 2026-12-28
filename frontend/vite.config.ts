import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// Same-origin in the browser: /api is proxied to the backend. Port 3000 matches the backend's PUBLIC_BASE_URL and CORS defaults,
// so e-mail links (/verify-email, /reset-password) land here.
const target = process.env.API_PROXY_TARGET ?? 'http://localhost:8080';
export default defineConfig({
  plugins: [react()],
  server: { port: 3000, strictPort: true, proxy: { '/api': target } },
  preview: { port: 3000, strictPort: true, proxy: { '/api': target } },
});
