import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
import path from "path";
import fs from "fs";
import { fileURLToPath } from "url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));

const host = process.env.TAURI_DEV_HOST;

// 从 package.json 读取版本号
const pkg = JSON.parse(fs.readFileSync(path.resolve(__dirname, 'package.json'), 'utf-8'));
const appVersion = pkg.version;

// 获取构建时间
const buildTime = new Date().toLocaleString('zh-CN', {
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit'
}).replace(/\//g, '-');

// https://vite.dev/config/
export default defineConfig(async () => ({
  plugins: [vue()],
  resolve: {
    alias: {
      "@": path.resolve(__dirname, "src"),
    },
  },
  css: {
    preprocessorOptions: {
      scss: {
        additionalData: `@use "@/assets/mixins" as *;\n`,
      },
    },
  },
  build: {
    // 将构建目标设置为最新标准，允许使用顶层 await 等现代语法
    target: 'esnext',
    rollupOptions: {
      output: {
        // ------------------------------------------------------------------
        // 手工分包（体积优化）
        //
        // 原来所有东西都堆进一个 index-*.js（改前 5.80 MB），一个 chunk 意味着
        // 首屏必须整包下载+解析完才能跑第一行业务代码，而且任何一处改动都会让
        // 浏览器缓存整包失效。
        //
        // 拆成四类：
        //   vue-vendor    —— vue / router / pinia（业务代码全依赖，必须首屏）
        //   vuetify       —— UI 框架本体（体量大，但很少变，缓存命中率高）
        //   i18n-vendor   —— vue-i18n（含首屏三语言包）
        //   vendor        —— 其余 node_modules
        // 用函数形式而不是对象形式，是为了避免「同一模块被多个 chunk 命中」时
        // rollup 的 chunk 归属不确定（对象形式按模块 id 前缀匹配，容易误伤）。
        // ------------------------------------------------------------------
        manualChunks(id) {
          if (!id.includes('node_modules')) return;
          // 统一正斜杠，Windows 下 id 也是 / 分隔的，这里只是保险
          const path = id.replace(/\\/g, '/');

          if (path.includes('/vuetify/')) return 'vuetify';
          if (path.includes('/vue-i18n/') || path.includes('/@intlify/')) return 'i18n-vendor';
          if (
            path.includes('/@vue/') ||
            path.includes('/vue/') ||
            path.includes('/vue-router/') ||
            path.includes('/pinia/')
          ) {
            return 'vue-vendor';
          }
          return 'vendor';
        },
      },
    },
  },
  // Vite options tailored for Tauri development and only applied in `tauri dev` or `tauri build`
  //
  // 1. prevent Vite from obscuring rust errors
  clearScreen: false,
  // 2. tauri expects a fixed port, fail if that port is not available
  server: {
    port: 1420,
    strictPort: true,
    host: host || false,
    hmr: host
      ? {
        protocol: "ws",
        host,
        port: 1421,
      }
      : undefined,
    watch: {
      // 3. tell Vite to ignore watching `src-tauri`
      ignored: [
        "**/src-tauri/**",
        "**/tauri-plugin-*/**"
      ],
    },
  },
  define: {
    __BUILD_TIME__: JSON.stringify(buildTime),
    __APP_VERSION__: JSON.stringify(appVersion)
  }
}));
