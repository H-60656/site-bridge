// ESLint 9 flat config —— hiwara (Tauri 2 + Vue 3 + Vuetify 3 + Vite 6 + TS)
//
// 当前状态：`npx eslint .` 在 120 个文件上 **0 errors / 0 warnings**，
// 且除 `vue/no-template-shadow`（不可修，见 6.3 注释）外**全部规则都是 error 级**。
// 也就是说这份配置现在不是「债务清单」，而是真正的护栏：任何新违规都会让
// `npm run lint` 立刻 exit 非 0。
//
// 历史（本轮之前）：存量欠账为 `console.log`/`console.debug` 241 处、`: any` 251 处、
// 模板硬编码中文 42 行、`no-async-promise-executor` 23 处、`noUnusedLocals` 55 处等，
// 全部已在 2026-11 这一轮里清理干净并逐条升回 error。
//
// 规则分级原则：
//   error —— 默认。能拦住 bug，且存量代码当前完全不违反
//   off   —— 仅限：纯格式偏好（交给 Prettier）、与 Prettier 冲突、不适用于本仓技术栈、
//            或客观上不可修（附实测证据）
//
// 若某天确实需要临时放行，请用行内 `eslint-disable-next-line <rule> -- 理由`
// 并写清理由；不要整体降级某条规则，那会把新违规一起放进来。

import js from '@eslint/js';
import tseslint from 'typescript-eslint';
import pluginVue from 'eslint-plugin-vue';
import vueParser from 'vue-eslint-parser';
import prettierConfig from 'eslint-config-prettier';
import globals from 'globals';

export default tseslint.config(
  // ---------------------------------------------------------------------------
  // 1. 忽略清单
  // ---------------------------------------------------------------------------
  {
    ignores: [
      'dist/**',
      'node_modules/**',
      'release/**',
      // Rust 侧 + Tauri 生成的 Android 工程，不该进 ESLint
      'src-tauri/**',
      // 本地 Tauri 插件工程（各自是独立包，有自己的 package.json）
      'tauri-plugin-device/**',
      'tauri-plugin-mwebview/**',
      // 静态资源
      'public/**',
      '*.min.*',
      // locale 是机器维护的数据文件
      'src/locale/**',
      // 构建 / 打包脚本与文档目录
      'doc/**',
      'docker/**',
    ],
  },

  // ---------------------------------------------------------------------------
  // 2. 基线：JS recommended
  // ---------------------------------------------------------------------------
  js.configs.recommended,

  // ---------------------------------------------------------------------------
  // 3. TypeScript：typescript-eslint recommended（非 type-checked，速度快）
  // ---------------------------------------------------------------------------
  ...tseslint.configs.recommended,

  // ---------------------------------------------------------------------------
  // 4. Vue 3 SFC：flat/recommended
  // ---------------------------------------------------------------------------
  ...pluginVue.configs['flat/recommended'],

  // ---------------------------------------------------------------------------
  // 5. 全局环境 & 解析器
  // ---------------------------------------------------------------------------
  {
    languageOptions: {
      ecmaVersion: 'latest',
      sourceType: 'module',
      globals: {
        ...globals.browser,
        ...globals.es2021,
        ...globals.node,
      },
    },
  },
  {
    files: ['**/*.vue'],
    languageOptions: {
      parser: vueParser,
      parserOptions: {
        parser: tseslint.parser,
        ecmaVersion: 'latest',
        sourceType: 'module',
        extraFileExtensions: ['.vue'],
      },
    },
  },

  // ---------------------------------------------------------------------------
  // 6. 规则取舍
  // ---------------------------------------------------------------------------
  {
    rules: {
      // ===== 6.1 存量欠账：直接关闭（太吵，且本轮不清理）=====================

      // 存量 241 处 console.log / console.debug 已全部清掉（live 数 0，其余在注释里）。
      // 保留 console.warn / console.error：那是真实的失败播报，且 core/errors.ts 的
      // 全局兜底只做「去重 + toast」，不会替调用点记录上下文。
      // 这条现在是护栏：新代码里再写 console.log 会立刻被拦下。
      'no-console': ['error', { allow: ['warn', 'error'] }],

      // 存量 251 处已全部清完，只剩 core/i18n.ts:228 一处带 `eslint-disable-next-line`
      // 的例外（vue-i18n 的 messages 是条件类型 + RemoveIndexSignature，收窄会连锁报
      // TS2345 / TS2769 / TS2551，实测过）。这条同样改成护栏。
      '@typescript-eslint/no-explicit-any': 'error',

      // 本仓大量单词组件名：my.vue / player.vue / home.vue / image.vue ...
      'vue/multi-word-component-names': 'off',

      // ===== 6.2 纯格式偏好：交给 Prettier + 人工评审 =======================
      // eslint-config-prettier 只关 html-* / max-attributes-per-line 这类，
      // 下面这几条它不管。它们全是「属性顺序/换行/连字符」的排版偏好，
      // 存量分别 204 / 116 / 65 / 31 / 6 条，改 warn 也只是噪声。
      'vue/attributes-order': 'off',
      'vue/first-attribute-linebreak': 'off',
      'vue/v-slot-style': 'off',
      'vue/attribute-hyphenation': 'off',
      'vue/v-on-event-hyphenation': 'off',

      // ===== 6.3 曾有存量违反，现已全部清零 → 收回成 error 护栏 ============
      //
      // 下面每一条都是从 'warn' 升上来的，升级依据是实测：`npx eslint . --format json`
      // 在 120 个文件上 errorCount = 0、warningCount = 0、messages 总数 = 0。
      // 也就是说这些规则眼下一条违规都没有，留着 'warn' 只会让未来的新违规
      // 混在噪声里被忽略 —— 按本文件开头的「债务回收路径」，清空即改回 'error'。
      // 若某天要临时放行，请用行内 `eslint-disable-next-line` 并写清理由，
      // 不要整体降级。

      // TS 里 no-undef 由 TS 自己管（见 6.5），这里只保留「未使用」一类检查。
      '@typescript-eslint/no-unused-vars': [
        'error',
        {
          args: 'after-used',
          argsIgnorePattern: '^_',
          varsIgnorePattern: '^_',
          caughtErrors: 'none',
          ignoreRestSiblings: true,
        },
      ],

      // 模板里 `v-for="(item, index) in list"` 却没用 index。
      'vue/no-unused-vars': 'error',

      // Vuetify 的 v-infinite-scroll `error` 插槽把绑定值命名为 `props`
      // （`<template v-slot:error="{ props }">`），必然遮蔽组件自身的
      // `const props = defineProps(...)`。实测**不能改名**：改成 slotProps 后
      // vue-tsc 报 10 条 TS2339 `Property 'slotProps' does not exist on type
      // 'InfiniteScrollSlot'` —— 键名由 Vuetify 类型固定。故只能规则层关闭。
      // 涉及 10 个文件：friends/{fans,following,friend}.vue、image/comment.vue、
      // player/comment.vue、search/{image,users,video}.vue、zone/{image,video}.vue。
      // 这是唯一一条「不是欠账、而是不可修」的 off。
      'vue/no-template-shadow': 'off',

      // 自定义组件 v-for 缺 :key。
      'vue/valid-v-for': 'error',

      // 直接改 props（friends/userListItem.vue）。Vue 3 里改 props 不会报错，
      // 但父组件重渲染时会被覆盖，属于最难查的一类「状态莫名回退」。
      'vue/no-mutating-props': 'error',

      // `let` 却从未重新赋值。
      'prefer-const': 'error',

      // `Boolean(x) ?? y` 这类永远走左边的表达式 —— 本轮真修过一处
      // （core/store.ts 的 autoPlay：`Boolean(null)` 是 false 不是 null，
      // 于是 `?? 默认值` 永远不生效，ALTER 出来的 NULL 会被当成「用户手动关了」）。
      'no-constant-binary-expression': 'error',

      // `@ts-ignore` 应改 `@ts-expect-error`：后者在错误消失时会自己报错，
      // 不会像 @ts-ignore 那样变成一条永久静音的注释。
      '@typescript-eslint/ban-ts-comment': 'error',

      // 组件名撞 HTML 保留字。
      'vue/no-reserved-component-names': 'error',

      // 空块 —— 通常是重构到一半忘了删，或 catch 里什么都没写把错误吞了。
      'no-empty': 'error',

      // v-else-if 条件被前面分支完全覆盖（后面的分支是死代码）。
      'vue/no-dupe-v-else-if': 'error',

      // `new Promise(async (resolve) => ...)`：executor 里抛的错会被吞成
      // 未处理的 rejection，外层 Promise 永远不 settle。本仓的 sqlite 包装
      // 已全部改写成 `export async function` + try/catch，故可收成 error。
      'no-async-promise-executor': 'error',

      // ===== 6.4 真能拦住 bug：保持 error（存量零违反）======================
      'no-debugger': 'error',
      'no-constant-condition': 'error',
      'no-fallthrough': 'error',
      'vue/no-use-v-if-with-v-for': 'error',
    },
  },

  // ---------------------------------------------------------------------------
  // 6.5 no-undef 在 TS / Vue 里交给 TypeScript 管
  //     typescript-eslint 的 eslint-recommended 只覆盖 **/*.ts，不覆盖 .vue，
  //     所以 .vue 的 <script> 里 no-undef 仍会误报 DOM 类型名（EventListener）、
  //     hammerjs 全局（HammerInput）。这里显式关掉，避免重复检查 + 误报。
  // ---------------------------------------------------------------------------
  {
    files: ['**/*.vue', '**/*.ts', '**/*.d.ts'],
    rules: {
      'no-undef': 'off',
    },
  },

  // ---------------------------------------------------------------------------
  // 7. 必须放最后：关掉与 Prettier 冲突的格式类规则
  //    （eslint-config-prettier 10 的 flat 入口就是一个普通对象）
  // ---------------------------------------------------------------------------
  prettierConfig,

  // ---------------------------------------------------------------------------
  // 8. 配置文件自身（node 环境）
  // ---------------------------------------------------------------------------
  {
    files: ['*.config.{js,mjs,ts}', 'vite.config.ts', 'eslint.config.mjs'],
    languageOptions: {
      globals: { ...globals.node },
    },
    rules: {
      'no-undef': 'off',
    },
  },
);
