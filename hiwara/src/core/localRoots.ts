/**
 * 把「本地转发服务允许读取的根目录」下发给 Rust（`set_local_roots`）。
 *
 * 背景：播放器拿离线文件走的是 `http://127.0.0.1:<port>/local?path=...`，
 * 也就是 `src-tauri/src/stream_proxy.rs` 里那个本地 HTTP 服务。它在
 * `serve_local` 里会把请求路径 canonicalize 之后，校验是否落在某个白名单根
 * 目录之下 —— 没有这道校验，这个端口就等于「随便读本机任何视频/图片文件」。
 *
 * 但白名单只存在于 Rust 的内存里，而「视频存哪儿、插画存哪儿」这两个值只存在
 * 于前端的 SQLite（`setup` 表的 `video_save_path` / `image_save_path`）。所以
 * 必须由前端在启动后、以及用户改设置之后主动下发。**前端不调这个命令，Rust
 * 侧就一直停在「白名单为空 → 只校验扩展名」的降级态**（见
 * `check_within_roots` 的注释），安全边界等于不存在。
 *
 * 为什么用 store 上的 `watch` 而不是在 `store.ts` 的 `saveToDatabase` 里挂钩：
 * ① 路径的写入点不止一个 —— `updateSetting`、`updateSetup`、`resetToDefault`
 * 最终都改 store 状态，`loadSetupFromDatabase` 还会从库里回填；盯着状态能一次
 * 覆盖全部写入点，将来新增的写入点也不用回来补。
 * ② 反向依赖更干净：本模块 import `store.ts`，`store.ts` 不需要知道本模块存在
 * （若在 `store.ts` 里直接调这里，会形成 store ↔ localRoots 循环 import）。
 * ③ 「用户改」与「启动回填」本来就会被下面那份缓存合并成一次调用，不需要在
 * 代码上区分两个入口（详见 `lastSent`）。
 *
 * 幂等与守则：
 * - 内容相同就不发（`lastSent` 比对）；两个路径都为空则整段跳过。
 * - 任何失败只留一行 `console.warn`，绝不向上抛 —— 这个模块绝不影响启动。
 */
import { watch } from 'vue';
import { setupStore } from './store';

/**
 * 上一次成功下发的根目录（顺序固定：先视频、再图片）。
 *
 * `null` 表示「本次运行还从没下发过」—— 与「下发过空数组」区分开，因为空数组
 * 我们根本不会发（见 `syncLocalRoots`）。这份缓存是进程内的：重启后重新比对、
 * 重新下发一次，正好能兜住「上次 Rust 丢弃了某个还不存在的目录」那种情况。
 */
let lastSent: string[] | null = null;

/** 安装标记，保证 `installLocalRootsSync` 幂等（重复调用只装一份 watch）。 */
let installed = false;

/**
 * 当前应该下发的根目录。空串、纯空白、重复项都在这里丢掉。
 *
 * 只做 trim，不做规范化：canonicalize 在 Rust 侧做（跨平台路径规则以 Rust
 * 为准，Windows 上还会统一成 `\\?\` 前缀形式，前端重复实现只会对不上）。
 */
function currentRoots(): string[] {
  const store = setupStore();
  const roots: string[] = [];
  for (const raw of [store.videoSavePath, store.imageSavePath]) {
    const path = (raw ?? '').trim();
    if (path.length > 0 && !roots.includes(path)) roots.push(path);
  }
  return roots;
}

/**
 * 把当前 store 里的两个存储目录下发给 Rust。
 *
 * 内容没变就跳过；两个都空也跳过。**永不抛出**：失败只在控制台留一行警告，
 * 调用方不需要再包一层 catch。
 */
export async function syncLocalRoots(): Promise<void> {
  // 外层 try 是「不产生未处理 rejection」的保险：本函数的调用方全都写成
  // `void syncLocalRoots()`（不能 await，否则首屏要等一个 IPC），所以这里必须
  // 保证返回值一定会 resolve —— 任何漏网的异常都会变成一条控制台里的
  // Unhandled Promise Rejection，那比不下发还吵。
  try {
    const roots = currentRoots();

    // 两个都没配：保持 Rust 侧的降级放行，不要用一个空数组去「动」白名单。
    if (roots.length === 0) return;

    if (
      lastSent !== null &&
      lastSent.length === roots.length &&
      lastSent.every((path, index) => path === roots[index])
    ) {
      return;
    }

    // 先记账再发：启动下发和 watch 回调可能在同一拍里各触发一次，缓存放前面
    // 才能保证只真的 invoke 一次。
    lastSent = roots;

    try {
      // 与 `core/api/local.ts` 一致：按需引入，避免模块顶层就摸 Tauri 运行时。
      const { invoke } = await import('@tauri-apps/api/core');
      await invoke('set_local_roots', { roots });
    } catch (error) {
      // 撤掉记账，让下一次变更（或下次启动）还有机会重试。
      lastSent = null;
      console.warn('[local] 下发本地白名单根目录失败，离线播放退回只校验扩展名的降级态', error);
    }
  } catch (error) {
    // 理论上到不了（store 在 `app.use(pinia)` 之后才可能被访问），兜底而已。
    console.warn('[local] 读取存储路径失败，跳过白名单下发', error);
  }
}

/**
 * 装上「存储路径变化 → 重新下发」的监听，并立刻下发一次。
 *
 * 必须在 `initializeAllStores()` 之后调用：那时 `videoSavePath` /
 * `imageSavePath` 才是库里的真实值，而不是默认空串。即使真被谁抢在前面调了，
 * watch 也会在数据回填（`''` → 真实路径）时补发一次 —— 只是那一次会白跑一遍
 * 比对而已。
 *
 * 重复调用安全。刻意**不返回 Promise**：调用方没法用错成 `await` 而把首屏
 * 卡在一个 IPC 上；真正的工作由 `syncLocalRoots` 自己吞掉所有异常。
 */
export function installLocalRootsSync(): void {
  if (installed) return;

  try {
    const store = setupStore();

    // 用 getter 数组而不是取一次快照：Vue 逐项比较，值没变就不会回调。
    watch(
      [() => store.videoSavePath, () => store.imageSavePath],
      () => {
        void syncLocalRoots();
      },
    );
  } catch (error) {
    // 装不上监听不至于让 App 打不开；启动那次下发仍然照做。
    console.warn('[local] 安装存储路径监听失败', error);
  }

  installed = true;
  void syncLocalRoots();
}
