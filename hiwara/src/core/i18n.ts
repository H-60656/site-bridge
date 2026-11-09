import { createI18n } from 'vue-i18n';
import { setupStore } from './store';

// ---------------------------------------------------------------------------
// 语言包加载策略（体积优化）
//
// 原来 24 个 locale JSON 全部静态 import 内联进 i18n 的 messages，608 KB raw /
// 150 KB brotli 全部落到主 chunk 里，首屏必须解析完才可能渲染。
//
// 现在：
//   • en / zh-Hans / zh-Hant 三个继续 eager 静态引入 —— 它们是 fallbackLocale 与
//     主力语言，必须同步可用，否则首屏会短暂显示英文 key 或空白。
//   • 其余 21 种改成 lazy：`import.meta.glob` 生成按需 chunk，切到该语言时才加载，
//     加载完再 setLocaleMessage。
//
// 关键约束：fallbackLocale 永远是 'en'，且 en 一定已经注册 —— 所以任何时刻
// 未加载语言都不会渲染出裸 key，最差只是短暂显示英文。
// ---------------------------------------------------------------------------

// 导入语言文件（使用 BCP 47 语言标签）—— 仅主力三语言保持 eager
import zhHans from '../locale/zh-Hans.json';
import zhHant from '../locale/zh-Hant.json';
import en from '../locale/en.json';

/** 首屏必须同步可用的语言 */
const eagerMessages = {
  'en': en,
  'zh-Hans': zhHans,
  'zh-Hant': zhHant,
};

/**
 * 其余语言改成按需加载。用排除模式把三个 eager 语言踢掉，
 * 避免它们在 dist 里既内联进主 chunk、又多生成一份重复的 lazy chunk。
 */
const lazyLoaders = import.meta.glob([
  '../locale/*.json',
  '!../locale/en.json',
  '!../locale/zh-Hans.json',
  '!../locale/zh-Hant.json',
]) as Record<string, () => Promise<{ default: Record<string, unknown> }>>;

/** 从 glob key（'../locale/ja.json'）取出 locale 名（'ja'） */
function localeNameFromPath(path: string): string {
  const file = path.split('/').pop() || '';
  return file.replace(/\.json$/, '');
}

/** 所有支持的 locale 名（eager + lazy 汇总） */
const SUPPORTED_LOCALES = new Set<string>([
  ...Object.keys(eagerMessages),
  ...Object.keys(lazyLoaders).map(localeNameFromPath),
]);

/** 已经 setLocaleMessage 过的语言 */
const loadedLocales = new Set<string>(Object.keys(eagerMessages));

/** 定义支持的语言类型（BCP 47 标准） */
export type SupportedLocale = 'auto' | 'en' | 'zh-Hans' | 'zh-Hant' | 'ja' | 'ko' | 'fr' | 'es' | 'pt' | 'de' | 'it' | 'ru' | 'uk' | 'th' | 'vi' | 'km' | 'hi' | 'ar' | 'he' | 'bo' | 'ug' | 'kk-Cyrl' | 'kk-Arab' | 'mn-Cyrl' | 'mn-Mong';
type ResolvedLocale = 'en' | 'zh-Hans' | 'zh-Hant' | 'ja' | 'ko' | 'fr' | 'es' | 'pt' | 'de' | 'it' | 'ru' | 'uk' | 'th' | 'vi' | 'km' | 'hi' | 'ar' | 'he' | 'bo' | 'ug' | 'kk-Cyrl' | 'kk-Arab' | 'mn-Cyrl' | 'mn-Mong';

// 全局 i18n 实例引用（由 createI18nInstance 创建后保存，供 setLanguage / initI18nLanguage 使用）
let i18nInstance: ReturnType<typeof createI18nInstance> | null = null;

// 检测浏览器语言并转换为 BCP 47 标签
function detectBrowserLanguage(): ResolvedLocale {
  const browserLang = navigator.language;

  // 匹配简体中文 (zh-CN, zh-SG, zh)
  if (browserLang === 'zh' || browserLang.startsWith('zh-CN') || browserLang.startsWith('zh-SG')) {
    return 'zh-Hans';
  }
  // 匹配繁体中文 (zh-TW, zh-HK, zh-MO)
  if (browserLang.startsWith('zh-TW') || browserLang.startsWith('zh-HK') || browserLang.startsWith('zh-MO')) {
    return 'zh-Hant';
  }
  // 匹配日语
  if (browserLang.startsWith('ja')) {
    return 'ja';
  }
  // 匹配韩语
  if (browserLang.startsWith('ko')) {
    return 'ko';
  }
  // 匹配法语
  if (browserLang.startsWith('fr')) {
    return 'fr';
  }
  // 匹配西班牙语
  if (browserLang.startsWith('es')) {
    return 'es';
  }
  // 匹配葡萄牙语
  if (browserLang.startsWith('pt')) {
    return 'pt';
  }
  // 匹配德语
  if (browserLang.startsWith('de')) {
    return 'de';
  }
  // 匹配意大利语
  if (browserLang.startsWith('it')) {
    return 'it';
  }
  // 匹配俄语
  if (browserLang.startsWith('ru')) {
    return 'ru';
  }
  // 匹配乌克兰语
  if (browserLang.startsWith('uk')) {
    return 'uk';
  }
  // 匹配泰语
  if (browserLang.startsWith('th')) {
    return 'th';
  }
  // 匹配越南语
  if (browserLang.startsWith('vi')) {
    return 'vi';
  }
  // 匹配高棉语
  if (browserLang.startsWith('km')) {
    return 'km';
  }
  // 匹配印地语
  if (browserLang.startsWith('hi')) {
    return 'hi';
  }
  // 匹配阿拉伯语
  if (browserLang.startsWith('ar')) {
    return 'ar';
  }
  // 匹配希伯来语
  if (browserLang.startsWith('he')) {
    return 'he';
  }
  // 匹配藏文
  if (browserLang.startsWith('bo')) {
    return 'bo';
  }
  // 匹配维吾尔语
  if (browserLang.startsWith('ug')) {
    return 'ug';
  }
  // 匹配哈萨克语阿拉伯字母（须在 kk 之前检测，避免 kk-Arab 被误匹配为 kk）
  if (browserLang.startsWith('kk-Arab')) {
    return 'kk-Arab';
  }
  // 匹配哈萨克语（西里尔字母）
  if (browserLang.startsWith('kk-Cyrl')) {
    return 'kk-Cyrl';
  }
  // 匹配蒙古语（西里尔字母）
  if (browserLang.startsWith('mn-Cyrl')) {
    return 'mn-Cyrl';
  }
  // 匹配蒙古语（传统蒙文，须在 mn 之前检测）
  if (browserLang.startsWith('mn-Mong')) {
    return 'mn-Mong';
  }
  // 匹配蒙古语（通用标签回退到西里尔）
  if (browserLang.startsWith('mn')) {
    return 'mn-Cyrl';
  }
  // 默认返回英语
  return 'en';
}

// 获取当前语言
function getCurrentLocale(): ResolvedLocale {
  const storeLanguage = setupStore().language;

  // 如果设置为 auto,则检测浏览器语言
  if (storeLanguage === 'auto') {
    return detectBrowserLanguage();
  }

  // 否则使用设置的语言,如果不在支持列表中则返回默认值
  // 回退值与 fallbackLocale 保持一致（en）
  return (SUPPORTED_LOCALES.has(storeLanguage) ? storeLanguage : 'en') as ResolvedLocale;
}

/**
 * 确保某个语言的 messages 已经注册进 i18n 实例（lazy 语言会在这里按需加载）。
 *
 * 返回值表示该语言此刻是否可用（eager 语言恒为 true；未知语言返回 false）。
 * 加载失败不会抛出 —— 上层继续用 fallbackLocale('en') 兜底即可，
 * 不至于把一个 UI 语言切换失败放大成白屏。
 */
export async function ensureLocaleLoaded(locale: string): Promise<boolean> {
  if (loadedLocales.has(locale)) return true;

  const loader = lazyLoaders[`../locale/${locale}.json`];
  if (!loader) return false;

  try {
    const mod = await loader();
    if (!i18nInstance) {
      // 实例还没建（理论上不会发生），先记下状态，等 createI18nInstance 时一起塞进去
      return false;
    }
    // setLocaleMessage 的参数是 vue-i18n 的 LocaleMessageValue 条件类型，
    // json 模块的 Record<string, unknown> 与它对不上；语言包内容本身就是任意嵌套树。
    i18nInstance.global.setLocaleMessage(locale, mod.default ?? mod);
    loadedLocales.add(locale);
    return true;
  } catch (error) {
    console.warn(`[i18n] 加载语言包失败: ${locale}`, error);
    return false;
  }
}

// 创建 i18n 实例的工厂函数
export function createI18nInstance() {
  const initialLocale = getCurrentLocale();

  const i18n = createI18n({
    legacy: false, // 使用 Composition API 模式
    locale: initialLocale, // 初始语言
    fallbackLocale: 'en', // 回退语言
    // 首屏同步可用的语言包（其余按需注入）。
    // 显式标成 Record<string, any>：否则 vue-i18n 会把 locale 的类型收窄成
    // 'en' | 'zh-Hans' | 'zh-Hant'（即 eagerMessages 的键），后面懒加载语言
    // 赋值 global.locale.value 时 TS 会报 TS2322。
    // 换成 Record<string, ...> 会连锁报 TS2345（setLocaleMessage 的
    // RemoveIndexSignature 不兼容）、TS2769（createI18n 无匹配重载）、
    // TS2551（global.locale.value 变成 string 上的属性），三者都实测过，
    // 所以这里只能放开；收窄的收益也仅剩「messages 的形状」，无实际保护价值。
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    messages: { ...eagerMessages } as Record<string, any>,
  });

  // 保存实例引用，供 setLanguage / initI18nLanguage 使用
  i18nInstance = i18n;

  return i18n;
}

// 导出语言切换函数
export async function setLanguage(locale: SupportedLocale): Promise<void> {
  if (!i18nInstance) return;

  // 如果设置为 auto,则检测浏览器语言
  let resolvedLocale: ResolvedLocale;
  if (locale === 'auto') {
    resolvedLocale = detectBrowserLanguage();
  } else {
    resolvedLocale = (SUPPORTED_LOCALES.has(locale) ? locale : 'en') as ResolvedLocale;
  }

  // 先把语言包准备好再切 locale：这样切换过程中界面停留在旧语言，
  // 而不是先切过去、再等 chunk 落地的那一瞬间闪一段英文。
  await ensureLocaleLoaded(resolvedLocale);

  // 更新 i18n 实例的语言
  i18nInstance.global.locale.value = resolvedLocale;
}

// 导出初始化函数(用于在应用启动时根据 store 设置语言)
// 注意：现在是 async —— 首次挂载前必须 await，否则用户设的非主力语言
// 会先以英文渲染一帧。main.ts 里已经 await。
export async function initI18nLanguage(): Promise<void> {
  if (!i18nInstance) return;
  const currentLocale = getCurrentLocale();
  await ensureLocaleLoaded(currentLocale);
  i18nInstance.global.locale.value = currentLocale;
}
