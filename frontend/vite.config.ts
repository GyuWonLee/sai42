import tailwindcss from '@tailwindcss/vite'
import react from '@vitejs/plugin-react'
import { defineConfig, loadEnv } from 'vite'
import { viteSingleFile } from 'vite-plugin-singlefile'

// https://vite.dev/config/
// 공유용 빌드(--mode share, npm run build:share)만 JS·CSS·글꼴을 HTML 한 파일에 넣는다 (더블클릭으로 열리게)
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '')
  return {
  plugins: [react(), tailwindcss(), ...(mode === 'share' ? [viteSingleFile()] : [])],
  build: {
    rolldownOptions: {
      output: {
        // The deployed static server serves .mjs as octet-stream. Keep the
        // module bytes intact and publish the PDF worker with a JS MIME suffix.
        assetFileNames: asset => asset.names.some(name => name.endsWith('.mjs'))
          ? 'assets/[name]-[hash].js'
          : 'assets/[name]-[hash][extname]',
      },
    },
  },
  server: {
    // /api로 시작하는 요청은 백엔드 서버로 넘긴다
    proxy: {
      '/api': { target: env.SAI42_API_PROXY_TARGET || 'http://localhost:8080', changeOrigin: true },
    },
  },
  }
})
