import vue from "@vitejs/plugin-vue";
import { fileURLToPath, URL } from "node:url";
import { defineConfig } from "vitest/config";

// 组件测试配置（BL-FE-04）：vue 插件处理 .vue + happy-dom 环境 + @ alias。
// 运行：npx vitest run（或 npm run test——package.json 已指向直接 vitest）。
// 注意：与 vite-plus 主配置（vite.config.ts）分离——catalog: 协议无法在
// 独立 vitest.config 中引用，故此处内联 vue 插件与 alias。
export default defineConfig({
  plugins: [vue()],
  test: {
    environment: "happy-dom",
    include: ["src/**/*.spec.ts"],
  },
  resolve: {
    alias: {
      "@": fileURLToPath(new URL("./src", import.meta.url)),
    },
  },
});
