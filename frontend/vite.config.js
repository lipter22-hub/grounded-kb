import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 开发时由 Vite 提供页面，接口代理到本地后端；生产构建产物由后端静态托管（../frontend/dist）。
export default defineConfig({
  plugins: [vue()],
  server: {
    port: 5173,
    proxy: {
      '/api': { target: 'http://127.0.0.1:8080', changeOrigin: true },
      '/health': { target: 'http://127.0.0.1:8080', changeOrigin: true },
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
  },
})
