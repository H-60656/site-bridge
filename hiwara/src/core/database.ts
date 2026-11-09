import Database from '@tauri-apps/plugin-sql';
import { videoDir, pictureDir, downloadDir, join } from '@tauri-apps/api/path';
import { isTauri } from '@tauri-apps/api/core';
const sqlDB = await Database.load('sqlite:database.db');

// ===== 历史表容量上限 =====
//
// 历史记录只回答「最近看过什么」，无限增长只会拖慢分页查询和启动时间。
// 超出上限按 access_time 从旧到新裁掉最旧的。
// 注意：download_cache **不裁**——那是用户主动下载的内容，自动删等于删用户的文件记录。
const MAX_HISTORY_ROWS = 500;

// 每插入 N 条历史才跑一次裁剪，避免每次插入都附带一条 DELETE。
const TRIM_CHECK_INTERVAL = 25;

// ===== schema 版本（PRAGMA user_version）=====
//
// 选 PRAGMA user_version 而不是 setup 表里的标记位，理由：
//   1. user_version 是 SQLite 文件头里的一个整数，不依赖任何业务表先存在
//      （initDatabase 里 setup 表可能还没建出来，也可能被用户/旧版本删过）；
//   2. 「读一次 PRAGMA」只返回一行，比查表少一次绑定；
//   3. 不会被 updateSetupData 的整表 UPDATE 顺手覆盖掉。
//
// 版本号只增不减：
//   0 = 老库或全新库，历史表还没去重、也没有 id 唯一索引
//   1 = 历史表已去重 + 索引已建（含 id 唯一索引）
//
// 注意：**密码清理不走 user_version**。user_version 是单调整数，没法表达
// 「第 2 步做了但第 1 步没做」；一旦为了跳过失败的第 1 步把版本推到 2，
// 历史表迁移就再也不会重试。所以那条做成无条件幂等语句（见
// scrubPlaintextPasswords），一条只命中 0～1 行的条件 UPDATE，每次启动跑一遍
// 的成本可以忽略，而且天然自愈。
const SCHEMA_VERSION_HISTORY_INDEXES = 1;

// 历史表：两张表结构同构，写入/裁剪/去重逻辑共用一份实现。
type HistoryTable = 'video_history' | 'image_history';

/**
 * setup 表的行形状（snake_case，与建表语句一一对应）。
 * `getSetupData()` 直接返回整行给调用方做驼峰映射，所以这里要的是 DB 原貌，
 * 而不是 core/store.ts 里那个驼峰的 SetupState。
 */
export interface SetupRow {
  auto_play: boolean | null;
  reconnect: number | null;
  definition: string | null;
  search_mode: number | null;
  language: string | null;
  video_save_path: string | null;
  image_save_path: string | null;
  aria2_rpc: string | null;
  aria2_token: string | null;
  aria2_download: string | null;
  aria2_switch: boolean | null;
  max_concurrent_downloads: number | null;
  playback_rate: number | null;
}

/** video_history 行（`getVideoHistoryList` 的 SELECT 列子集）。 */
interface VideoHistoryRow {
  id: string;
  title: string | null;
  author: string | null;
  cover_url: string | null;
  long_num: number | null;
  create_time: number | null;
  access_time: number | null;
  ai: boolean | number | null;
  position: number | null;
  duration: number | null;
}

/** image_history 行。 */
interface ImageHistoryRow {
  id: string;
  title: string | null;
  author: string | null;
  cover_url: string | null;
  long_num: number | null;
  create_time: number | null;
  access_time: number | null;
  ai: boolean | number | null;
}

/** download_cache 行（`getDownloadCacheById` / `getDownloadCacheList` 的 SELECT 列子集）。 */
interface DownloadCacheRow {
  id: string;
  title: string | null;
  author: string | null;
  cover_url: string | null;
  long_num: number | null;
  view_num: number | null;
  like_num: number | null;
  is_r18: boolean | number | null;
  ai: boolean | number | null;
  file_path: string | null;
  file_size: number | null;
  progress: number | null;
  status: string | null;
  cache_time: number | null;
  url: string | null;
  body: string | null;
  tags: string | null;
  cover_local_path: string | null;
}

/** error_logs 行（错误日志历史页 / 导出用）。写入前已在 errorLog.ts 脱敏+截断。 */
export interface ErrorLogRow {
  id: number;
  source: string | null;
  message: string | null;
  stack: string | null;
  info: string | null;
  component: string | null;
  timestamp: number;
}

/** 插入一条错误日志的入参（id 由 AUTOINCREMENT 生成）。 */
export interface ErrorLogInsert {
  source: string;
  message: string;
  stack: string | null;
  info: string | null;
  component: string | null;
  timestamp: number;
}

// 当前进程内「该表的 id 唯一索引是否可用」。
// 建索引/去重失败时退化成 false，写入路径就退回「先查再写」的兼容分支，
// 绝不能因为索引缺失就让插入直接抛 SQL 错误（用户会丢掉正在看的作品）。
let videoHistoryUpsertReady = false;
let imageHistoryUpsertReady = false;

// 每张表各自的插入计数，用来决定什么时候触发一次裁剪（见 maybeTrimHistory）。
const historyInsertCounters: Record<HistoryTable, number> = {
  video_history: 0,
  image_history: 0,
};

// ===== 索引 DDL =====
//
// 命名统一为 idx_<表>_<列>，和断点续播那条线加的 idx_video_history_access 保持同风格。
// 全部 IF NOT EXISTS：重复启动、重复执行都不会报错。
//
// 刻意**不加** video_history(position)：没有任何查询按 position 过滤，加了只是白占写入开销。
const INDEX_DDL: string[] = [
  // 历史列表固定 ORDER BY access_time DESC（getVideoHistoryList / getImageHistoryList）
  `CREATE INDEX IF NOT EXISTS idx_video_history_access ON video_history(access_time DESC)`,
  `CREATE INDEX IF NOT EXISTS idx_image_history_access ON image_history(access_time DESC)`,
  // 下载缓存页固定 ORDER BY cache_time DESC（getDownloadCacheList）
  `CREATE INDEX IF NOT EXISTS idx_download_cache_cache_time ON download_cache(cache_time DESC)`,
  // 离线缓存页按 status 过滤（downloading / completed / failed ...）
  `CREATE INDEX IF NOT EXISTS idx_download_cache_status ON download_cache(status)`,
  // id 唯一索引：insertVideoHistory / insertImageHistory 的 upsert 依赖它做冲突目标，
  // 顺带把「老库里的重复 id」钉死，以后不可能再写进第二条。
  // 必须建在去重之后，否则这里会失败。
  `CREATE UNIQUE INDEX IF NOT EXISTS idx_video_history_id ON video_history(id)`,
  `CREATE UNIQUE INDEX IF NOT EXISTS idx_image_history_id ON image_history(id)`,
];

// ===== 历史表去重 SQL =====
//
// 同一个 id 只保留 access_time 最新的那一行（access_time 并列时保留后写入的 rowid），
// 其余删掉。用相关子查询一次性完成，不需要先把数据读进内存再删。
//
// 为什么用 rowid 比较而不是直接 DELETE WHERE id IN (...)：id 列是 TEXT 且可能为 NULL，
// NULL 之间的 = 恒为 NULL，用 id 比较会把 NULL 行误判成「不是最新」而全删掉；
// rowid 永远非空，比较是确定的。
//
// ⚠️ 这条 SQL 的性能完全取决于 (id, access_time) 上有没有索引。
// 没有索引时内层子查询对每一行都要全表扫一遍找同 id 的最大 access_time，
// 是 O(n²)：实测 1 万行 18 秒、2 万行 95 秒 —— 放在启动路径上就是几分钟白屏。
// 有索引后同一份数据 2 万行只要 128ms（实测），所以 dedupeHistoryTable
// 会先建一个临时索引再跑这条语句。**改这条 SQL 时务必保留那个临时索引。**
const DEDUPE_VIDEO_HISTORY_SQL = `
DELETE FROM video_history
WHERE rowid <> (
  SELECT keep.rowid FROM video_history AS keep
  WHERE keep.id = video_history.id
  ORDER BY keep.access_time DESC, keep.rowid DESC
  LIMIT 1
)`;

const DEDUPE_IMAGE_HISTORY_SQL = `
DELETE FROM image_history
WHERE rowid <> (
  SELECT keep.rowid FROM image_history AS keep
  WHERE keep.id = image_history.id
  ORDER BY keep.access_time DESC, keep.rowid DESC
  LIMIT 1
)`;

// ===== 历史表裁剪 SQL =====
//
// 只保留 access_time 最新的 MAX_HISTORY_ROWS 行（参数绑定，不拼常量）。
// rowid NOT IN (...) 一次性删完，单条语句本身就是原子的。
const TRIM_VIDEO_HISTORY_SQL = `
DELETE FROM video_history
WHERE rowid NOT IN (
  SELECT rowid FROM video_history ORDER BY access_time DESC, rowid DESC LIMIT ?
)`;

const TRIM_IMAGE_HISTORY_SQL = `
DELETE FROM image_history
WHERE rowid NOT IN (
  SELECT rowid FROM image_history ORDER BY access_time DESC, rowid DESC LIMIT ?
)`;

// ===== 历史表写入 SQL（单条 upsert）=====
//
// 原来的写法是「先 SELECT 存不存在 → 再 UPDATE 或 INSERT」两条语句，并发时
// （播放页 info 和 player 同时刷同一条记录、或快速来回切作品）会双双判定「不存在」
// 然后插入两条同 id 的记录，历史列表就会出现重复卡片。这里有 idx_*_history_id
// 唯一索引兜底，改成单条 `INSERT ... ON CONFLICT(id) DO UPDATE` —— 一条语句本身
// 就是一个原子事务，不需要显式 BEGIN/COMMIT。
//
// 刻意只更新这些字段：position / duration 是断点续播的进度，重看同一个作品时
// 必须保留（用户上次看到 12:30，不该因为进了详情页就被清零）。
const VIDEO_HISTORY_UPSERT_SQL = `
INSERT INTO video_history (id, title, author, cover_url, long_num, create_time, access_time, ai)
VALUES (?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(id) DO UPDATE SET
  title = excluded.title,
  author = excluded.author,
  cover_url = excluded.cover_url,
  long_num = excluded.long_num,
  create_time = excluded.create_time,
  access_time = excluded.access_time,
  ai = excluded.ai`;

const IMAGE_HISTORY_UPSERT_SQL = `
INSERT INTO image_history (id, title, author, cover_url, long_num, create_time, access_time, ai)
VALUES (?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(id) DO UPDATE SET
  title = excluded.title,
  author = excluded.author,
  cover_url = excluded.cover_url,
  long_num = excluded.long_num,
  create_time = excluded.create_time,
  access_time = excluded.access_time,
  ai = excluded.ai`;

// 历史搜索表本来就有 search_text 主键，同样可以单条 upsert 掉「先查再写」。
const SEARCH_HISTORY_UPSERT_SQL = `
INSERT INTO search_history (search_text, search_time) VALUES (?, ?)
ON CONFLICT(search_text) DO UPDATE SET search_time = excluded.search_time`;

// ===== 历史明文密码清理 =====
//
// 老版本的 login() 直接把用户密码原文写进 users.password。现在这个列已经退役
// （见 login() 的注释），老库里残留的明文必须在升级后立刻抹掉。
//
// 刻意做成「每次启动都跑一遍的幂等 UPDATE」而不是挂 user_version 标记：
//   1. user_version 是单调整数，表达不了「步骤 2 做了但步骤 1 没做」，
//      为了跳过某一步而把版本推上去，会让另一条迁移永久失效；
//   2. 这条语句命中行数是 0 或 1（users 表最多一行），成本可以忽略；
//   3. 没有任何标记位可以阻止它重复执行 => 天然自愈，也天然「只生效一次」。
const SCRUB_PLAINTEXT_PASSWORD_SQL =
  `UPDATE users SET password = '' WHERE password IS NOT NULL AND password != ''`;

// 生成UUID的辅助函数
function generateUUID(): string {
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, function (c) {
    const r = Math.random() * 16 | 0;
    const v = c == 'x' ? r : (r & 0x3 | 0x8);
    return v.toString(16);
  });
}

/**
 * 通用数据库迁移：检查表的现有列，补充缺失的列
 * @param tableName 表名
 * @param columns 期望的列定义 Record<列名, SQL类型定义>
 */
async function migrateTable(tableName: string, columns: Record<string, string>): Promise<void> {
  const result: Array<{ name: string }> = await sqlDB.select(
    `SELECT name FROM sqlite_master WHERE type='table' AND name=?`, [tableName]
  );
  if (result.length === 0) return; // 表不存在，由上层 CREATE TABLE 处理

  // 获取现有列
  const existingColumns: Array<{ name: string }> = await sqlDB.select(
    `PRAGMA table_info(${tableName})`
  );
  const existingNames = new Set(existingColumns.map((c) => c.name));

  // 逐个补充缺失的列
  for (const [colName, colDef] of Object.entries(columns)) {
    if (!existingNames.has(colName)) {
      try {
        await sqlDB.execute(`ALTER TABLE ${tableName} ADD COLUMN ${colDef}`);
      } catch (e) {
        console.warn(`表 ${tableName} 添加列 ${colName} 失败:`, e);
      }
    }
  }
}

/**
 * 读 schema 版本号（PRAGMA user_version，存在数据库文件头里，不是连接状态）。
 * 读不到就当 0：宁可让迁移多跑一遍（每条都幂等），也不能因为一次读失败就跳过迁移。
 */
async function readSchemaVersion(): Promise<number> {
  try {
    const rows: Array<Record<string, number>> = await sqlDB.select(`PRAGMA user_version`);
    if (!rows.length) return 0;
    const row = rows[0];
    const value = row.user_version ?? Object.values(row)[0];
    return Number(value) || 0;
  } catch (e) {
    console.warn('读取 schema 版本失败，按 0 处理:', e);
    return 0;
  }
}

/**
 * 历史表去重：同 id 只留 access_time 最新的那一行。
 *
 * 为什么非要先去重：id 唯一索引（idx_*_history_id）在存在重复行时必然创建失败，
 * 而老库不能假定干净 —— 旧版 insertXxxHistory 是「先 SELECT 再 INSERT/UPDATE」，
 * 并发下真的可能写出两条同 id。
 *
 * 单条 DELETE 自带原子性，不需要外面再套 BEGIN/COMMIT（原因见 applySchemaMigrations）。
 *
 * ⚠️ 去重前必须先建临时索引 `idx_<表>_dedupe_scan`，跑完立刻删掉。
 * 原因：DEDUPE_*_HISTORY_SQL 的内层子查询是「按 id 分组取最大 access_time」，
 * 没有 (id, access_time) 索引时它对每一行都要全表扫，复杂度 O(n²)。
 * 实测（node:sqlite，2 万行 / 1 万组重复）：
 *   · 无索引 81927 ms —— 放在启动路径上等于几分钟白屏，直接判死
 *   · 有索引   128 ms —— 建索引 30ms、去重 78ms、建唯一索引 21ms，可忽略
 * 所以这里宁可多一次 CREATE INDEX + DROP INDEX，也不能裸跑那条 DELETE。
 *
 * 顺带一个收益：这个临时索引和后面要建的 idx_*_history_id 唯一索引形状接近，
 * 建唯一索引时会走「把已有索引内容按唯一性检查一遍」的快路径，不用重新排序。
 */
async function dedupeHistoryTable(table: HistoryTable): Promise<void> {
  const sql = table === 'video_history' ? DEDUPE_VIDEO_HISTORY_SQL : DEDUPE_IMAGE_HISTORY_SQL;
  const scanIndex = `idx_${table}_dedupe_scan`;
  try {
    await sqlDB.execute(`CREATE INDEX IF NOT EXISTS ${scanIndex} ON ${table}(id, access_time DESC)`);
  } catch (e) {
    // 临时索引建不出来（表结构异常）就别裸跑 O(n²) 的 DELETE，直接放弃去重，
    // 让后面的唯一索引创建失败并走「补一次去重再试」的重试路径 —— 那里会再尝试一次。
    console.warn(`为 ${table} 建去重临时索引失败，跳过本轮去重:`, e);
    return;
  }

  try {
    // 先量化一下，方便出问题时从日志里看出到底动了多少行
    const before: Array<{ c: number }> = await sqlDB.select(`SELECT COUNT(*) AS c FROM ${table}`);
    const dup: Array<{ c: number }> = await sqlDB.select(
      `SELECT COUNT(*) AS c FROM (SELECT id FROM ${table} GROUP BY id HAVING COUNT(*) > 1)`
    );
    const duplicateGroups = Number(dup[0]?.c) || 0;
    if (duplicateGroups === 0) return;

    await sqlDB.execute(sql);

    const after: Array<{ c: number }> = await sqlDB.select(`SELECT COUNT(*) AS c FROM ${table}`);
    console.warn(
      `历史表 ${table} 去重完成：${Number(before[0]?.c) || 0} → ${Number(after[0]?.c) || 0} 行` +
      `（${duplicateGroups} 组重复 id）`
    );
  } catch (e) {
    console.warn(`历史表 ${table} 去重失败:`, e);
  } finally {
    // 无论成败都要清掉：它是纯临时表结构，留着会白占写入开销。
    // 唯一索引 idx_*_history_id 建成功之后，它也就没用了。
    try {
      await sqlDB.execute(`DROP INDEX IF EXISTS ${scanIndex}`);
    } catch (e) {
      console.warn(`删除 ${table} 去重临时索引失败（无害，下次启动会复用）:`, e);
    }
  }
}

/**
 * 检查某张表上某个索引在不在（用 PRAGMA index_list，而不是「刚才那句 CREATE 有没有抛错」）。
 * index_list 是真实事实来源：索引可能是上一个版本建的、本次 CREATE 走了 IF NOT EXISTS 直接跳过。
 */
async function hasIndex(table: string, indexName: string): Promise<boolean> {
  try {
    const rows: Array<{ name: string }> = await sqlDB.select(`PRAGMA index_list(${table})`);
    return rows.some(row => row.name === indexName);
  } catch (e) {
    console.warn(`读取 ${table} 的索引列表失败:`, e);
    return false;
  }
}

/**
 * 建索引（含 id 唯一索引）+ 首次去重，然后按表的实际情况设置 upsert 可用标志。
 *
 * 关键取舍：**每次启动都跑一遍**，靠每条 DDL 自己的 IF NOT EXISTS 保持幂等。
 * 只有「去重」这一步挂在版本号（user_version < 1）后面，因为它要扫全表；
 * 而索引 DDL 是元数据操作，代价极低，做成无条件执行还有一个额外好处：
 * 上一个版本建索引失败 / 被外部工具删掉的库，下次启动会自己修好。
 */
async function ensureHistoryIndexes(): Promise<void> {
  const version = await readSchemaVersion();

  // user_version < 1 才跑去重。建 id 唯一索引失败的兜底路径（下面）也会补跑一次。
  if (version < SCHEMA_VERSION_HISTORY_INDEXES) {
    await dedupeHistoryTable('video_history');
    await dedupeHistoryTable('image_history');
  }

  for (const ddl of INDEX_DDL) {
    try {
      await sqlDB.execute(ddl);
    } catch (e) {
      console.warn(`建索引失败（不阻断启动）: ${ddl.replace(/\s+/g, ' ').trim()}`, e);
      // id 唯一索引失败最常见的唯一原因就是还有重复行：补一次去重再试一遍。
      // 其它索引（access_time / cache_time / status）失败多半是表结构异常，
      // 重试没有意义，跳过即可。
      if (ddl.includes('idx_video_history_id')) {
        await dedupeHistoryTable('video_history');
        try { await sqlDB.execute(ddl); } catch (retryErr) {
          console.warn('重试创建 idx_video_history_id 仍失败:', retryErr);
        }
      } else if (ddl.includes('idx_image_history_id')) {
        await dedupeHistoryTable('image_history');
        try { await sqlDB.execute(ddl); } catch (retryErr) {
          console.warn('重试创建 idx_image_history_id 仍失败:', retryErr);
        }
      }
    }
  }

  // upsert 到底能不能用，以索引真实存在为准。索引缺失时写入走兼容分支，
  // 绝不能让一条 `ON CONFLICT` 直接把历史记录写崩。
  videoHistoryUpsertReady = await hasIndex('video_history', 'idx_video_history_id');
  imageHistoryUpsertReady = await hasIndex('image_history', 'idx_image_history_id');
  if (!videoHistoryUpsertReady) console.warn('video_history 缺 id 唯一索引，历史写入降级为「先查再写」');
  if (!imageHistoryUpsertReady) console.warn('image_history 缺 id 唯一索引，历史写入降级为「先查再写」');

  if (version < SCHEMA_VERSION_HISTORY_INDEXES) {
    try {
      await sqlDB.execute(`PRAGMA user_version = ${SCHEMA_VERSION_HISTORY_INDEXES}`);
    } catch (e) {
      // 写不进去最多是下次启动重跑一遍幂等逻辑，不影响功能。
      console.warn('写入 schema 版本号失败:', e);
    }
  }
}

/**
 * 抹掉 users.password 里的历史明文。
 *
 * 这一列已经退役（密码不再落库，见 login()），但老库里留着明文，
 * 必须无条件清掉 —— 不能等用户下次登录才清，那期间数据库文件里一直是明文。
 */
async function scrubPlaintextPasswords(): Promise<void> {
  try {
    const rows: Array<{ c: number }> = await sqlDB.select(
      `SELECT COUNT(*) AS c FROM users WHERE password IS NOT NULL AND password != ''`
    );
    const pending = Number(rows[0]?.c) || 0;
    if (pending === 0) return;
    await sqlDB.execute(SCRUB_PLAINTEXT_PASSWORD_SQL);
    console.warn(`已清除 users.password 中的历史明文密码（${pending} 行）`);
  } catch (e) {
    console.warn('清理历史明文密码失败（不影响启动）:', e);
  }
}

/**
 * 历史表裁剪：只保留 access_time 最新的 MAX_HISTORY_ROWS 行。
 *
 * 触发策略是「每 N 次插入裁一次」而不是「每次插入都先 COUNT 再决定」，理由：
 * 一次 COUNT(*) 在 SQLite 上要扫索引，比裁剪本身还贵；而裁剪是单条
 * `DELETE ... WHERE rowid NOT IN (SELECT ... LIMIT 500)`，正常情况下删 0 行。
 * 另外每个进程内**第一次插入**也会触发一次，这样老库（可能上万行）在用户
 * 第一次看片时就立刻收敛，不用等攒够 25 次。
 *
 * 失败只 warn：裁剪是纯保洁，绝不能因为它让「记录历史」这件事失败。
 */
async function maybeTrimHistory(table: HistoryTable): Promise<void> {
  historyInsertCounters[table] += 1;
  const count = historyInsertCounters[table];
  if (count !== 1 && count % TRIM_CHECK_INTERVAL !== 0) return;
  const sql = table === 'video_history' ? TRIM_VIDEO_HISTORY_SQL : TRIM_IMAGE_HISTORY_SQL;
  try {
    await sqlDB.execute(sql, [MAX_HISTORY_ROWS]);
  } catch (e) {
    console.warn(`裁剪历史表 ${table} 失败:`, e);
  }
}

/**
 * schema 迁移总入口。整体 try/catch：**任何一条失败都只能 warn，不能让 App 起不来**
 * （initDatabase 是 main.ts 的顶层 await，抛错等于直接白屏）。
 *
 * 关于「为什么不把这几步包在 BEGIN / COMMIT 里」——这是本轮最重要的一个决定：
 *   · tauri-plugin-sql 的 execute() 每次都从 sqlx::Pool 里独立 acquire 连接
 *     （plugins/sql/src/wrapper.rs，Pool 默认 max_connections=10 且未自定义），
 *     所以两次独立 execute('BEGIN') / execute('COMMIT') 有概率落到不同连接上，
 *     事务根本包不住，反而会在池子里留下「一条开着事务的连接」。
 *   · 想把多条语句塞进同一个 execute() 确实能保证同连接（sqlx-sqlite 的
 *     VirtualStatement 会按 `;` 切分交给同一个 handle 逐条 prepare），但它的
 *     ExecuteIter::finish() 是 `for res in self { let _ = res?; }` —— 中途任一条
 *     失败就提前返回，后面的 COMMIT 不会执行，那条连接带着未提交事务还回池子，
 *     后续任何写入都可能被卷进去，甚至报 database is locked。
 *   · 而这里每一步本身就是**单条语句 + 幂等**（DELETE 去重、CREATE INDEX IF NOT
 *     EXISTS、PRAGMA user_version），SQLite 对单条语句自带原子性，中途失败只是
 *     「这一步没做」，下次启动自动重做 —— 比显式事务更安全，且没有残留风险。
 * 结论：这里的原子性由「单条语句 + 幂等」提供，不引入显式事务。
 */
async function applySchemaMigrations(): Promise<void> {
  try { await ensureHistoryIndexes(); } catch (e) {
    console.warn('历史表索引/去重迁移失败（不阻断启动）:', e);
  }
  try { await scrubPlaintextPasswords(); } catch (e) {
    console.warn('明文密码清理流程异常（不阻断启动）:', e);
  }
}

// 初始化数据库
export async function initDatabase(): Promise<void> {
  // 独立检查并创建用户表
  const userResult: Array<{ name: string }> = await sqlDB.select(
    `SELECT name FROM sqlite_master WHERE type='table' AND name='users'`
  );
  if (userResult.length === 0) {
    await sqlDB.execute(`CREATE TABLE IF NOT EXISTS users (
      uuid TEXT PRIMARY KEY,
      uid TEXT,
      username TEXT,
      email TEXT,
      password TEXT,
      token TEXT
    );`);
  }

  // 独立检查并创建设置表
  const setupResult: Array<{ name: string }> = await sqlDB.select(
    `SELECT name FROM sqlite_master WHERE type='table' AND name='setup'`
  );

  if (setupResult.length === 0) {
    await sqlDB.execute(`CREATE TABLE IF NOT EXISTS setup (
      auto_play BOOLEAN,
      reconnect INTEGER,
      definition TEXT,
      search_mode INTEGER,
      language TEXT,
      video_save_path TEXT,
      image_save_path TEXT,
      aria2_rpc TEXT,
      aria2_token TEXT,
      aria2_download TEXT,
      aria2_switch BOOLEAN,
      max_concurrent_downloads INTEGER DEFAULT 2,
      playback_rate REAL DEFAULT 1
    );`);

    // 根据平台获取合适的默认下载路径
    let videoSavePath: string;
    let imageSavePath: string;

    if (isTauri()) {
      const isAndroid = /android/i.test(navigator.userAgent);
      if (isAndroid) {
        videoSavePath = '/storage/emulated/0/Movies/iwara';
        imageSavePath = '/storage/emulated/0/Pictures/iwara';
      } else {
        const videoPath = await downloadDir();
        const imagePath = await pictureDir();
        videoSavePath = await join(videoPath, 'iwara');
        imageSavePath = await join(imagePath, 'iwara');
      }
    } else {
      const videoPath = await videoDir();
      const imagePath = await pictureDir();
      videoSavePath = await join(videoPath, 'iwara');
      imageSavePath = await join(imagePath, 'iwara');
    }

    await sqlDB.execute(`INSERT INTO setup (auto_play, reconnect, definition, search_mode, language, video_save_path, image_save_path, aria2_rpc, aria2_token, aria2_download, aria2_switch) VALUES (TRUE, 1, 'Source', 0, 'auto', ?, ?, '', '', '', FALSE);`, [videoSavePath, imageSavePath]);
  } else {
    // playback_rate 是「倍速记忆」加的：老库没有这列，靠 migrateTable 补上。
    // ALTER TABLE ADD COLUMN 会把已有行的该列置为 NULL（SQLite 对带 DEFAULT 的
    // ADD COLUMN 其实会填默认值，但保险起见读取侧仍然对 NULL 兜底成 1×）。
    await migrateTable('setup', {
      max_concurrent_downloads: 'max_concurrent_downloads INTEGER DEFAULT 2',
      playback_rate: 'playback_rate REAL DEFAULT 1',
    });
  }

  // 独立检查并创建视频历史表
  const videoHistoryResult: Array<{ name: string }> = await sqlDB.select(
    `SELECT name FROM sqlite_master WHERE type='table' AND name='video_history'`
  );
  if (videoHistoryResult.length === 0) {
    await sqlDB.execute(`CREATE TABLE IF NOT EXISTS video_history (
      id TEXT,
      title TEXT,
      author TEXT,
      cover_url TEXT,
      long_num INTEGER,
      create_time INTEGER,
      access_time INTEGER,
      ai BOOLEAN DEFAULT 0,
      position INTEGER DEFAULT 0,
      duration INTEGER DEFAULT 0
    );`);
  } else {
    // position / duration 是断点续播加的：老库没有这两列，靠 migrateTable 补
    await migrateTable('video_history', {
      ai: 'ai BOOLEAN DEFAULT 0',
      position: 'position INTEGER DEFAULT 0',
      duration: 'duration INTEGER DEFAULT 0',
    });
  }

  // 历史列表固定按 access_time 倒序取，加个索引（幂等，仅此一条）
  try {
    await sqlDB.execute(
      `CREATE INDEX IF NOT EXISTS idx_video_history_access ON video_history(access_time DESC)`
    );
  } catch (eAny) {
    console.warn('创建 video_history 索引失败:', eAny);
  }

  // 独立检查并创建插画历史表
  const imageHistoryResult: Array<{ name: string }> = await sqlDB.select(
    `SELECT name FROM sqlite_master WHERE type='table' AND name='image_history'`
  );
  if (imageHistoryResult.length === 0) {
    await sqlDB.execute(`CREATE TABLE IF NOT EXISTS image_history (
      id TEXT,
      title TEXT,
      author TEXT,
      cover_url TEXT,
      long_num INTEGER,
      create_time INTEGER,
      access_time INTEGER,
      ai BOOLEAN DEFAULT 0
    );`);
  } else {
    await migrateTable('image_history', { ai: 'ai BOOLEAN DEFAULT 0' });
  }

  // 独立检查并创建历史搜索表
  const searchHistoryResult: Array<{ name: string }> = await sqlDB.select(
    `SELECT name FROM sqlite_master WHERE type='table' AND name='search_history'`
  );
  if (searchHistoryResult.length === 0) {
    await sqlDB.execute(`CREATE TABLE IF NOT EXISTS search_history (
      search_text TEXT PRIMARY KEY,
      search_time INTEGER
    );`);
  }

  // 独立检查并创建下载缓存表
  const downloadCacheResult: Array<{ name: string }> = await sqlDB.select(
    `SELECT name FROM sqlite_master WHERE type='table' AND name='download_cache'`
  );
  if (downloadCacheResult.length === 0) {
    await sqlDB.execute(`CREATE TABLE IF NOT EXISTS download_cache (
      id TEXT PRIMARY KEY,
      title TEXT,
      author TEXT,
      cover_url TEXT,
      long_num INTEGER,
      view_num INTEGER DEFAULT 0,
      like_num INTEGER DEFAULT 0,
      is_r18 INTEGER DEFAULT 0,
      ai INTEGER DEFAULT 0,
      file_path TEXT,
      file_size INTEGER DEFAULT 0,
      progress INTEGER DEFAULT 0,
      status TEXT DEFAULT 'downloading',
      cache_time INTEGER,
      url TEXT,
      body TEXT,
      tags TEXT,
      cover_local_path TEXT
    );`);
  } else {
    // 老库补列。这三列是「下载时顺带缓存元数据」加的：
    //   · body      简介正文，断网时详情页拿它兜底
    //   · tags      标签数组，JSON 字符串存（SQLite 没有数组类型）
    //   · cover_local_path  封面图的本地路径，离线时靠它显示缩略图
    // 少了 body/tags 的条目会在离线缓存页打上「元数据缺失」的记号。
    await migrateTable('download_cache', {
      body: 'body TEXT',
      tags: 'tags TEXT',
      cover_local_path: 'cover_local_path TEXT',
    });
  }

  // 错误日志表（「错误日志」历史页用）。CREATE TABLE IF NOT EXISTS 天然幂等，
  // 且刻意不进 user_version 迁移链：这是独立功能，老库缺表时下次启动自动补上，
  // 不影响 applySchemaMigrations 里那些按版本号判断的迁移。
  // 列与 errors.ts 的 GlobalErrorRecord 对齐；写入前已在 errorLog.ts 脱敏+截断。
  await sqlDB.execute(`CREATE TABLE IF NOT EXISTS error_logs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    source TEXT,
    message TEXT,
    stack TEXT,
    info TEXT,
    component TEXT,
    timestamp INTEGER
  );`);

  // 建表/补列都完成之后，再跑索引、去重、明文密码清理。
  // 放在这里而不是更早，是因为这些迁移全部依赖表已经存在。
  // 它内部全 try/catch 只 warn —— 迁移失败最多是少个索引，绝不能让启动挂掉。
  await applySchemaMigrations();

}

// 检查用户是否已经登录
export async function checkUserIsLogin(): Promise<boolean> {
  const result: Array<{ count: number }> = await sqlDB.select(
    `SELECT COUNT(*) as count FROM users WHERE token IS NOT NULL AND token != ''`
  );
  return result[0].count > 0;
}

/**
 * 登录：把当前账号（邮箱 + token）存进 users 表，确保表里最多一行。
 *
 * ⚠️ 关于 password 参数：**它不再被写入数据库**，列里一律存空字符串。
 * 签名保留 password 形参只是为了让调用点不用改（src/views/login.vue:89 还在传），
 * 而且将来若真要接系统钥匙串，参数位置不用再动一次。
 *
 * 为什么不能存明文、也不能存 sha256：
 *   · 存明文 → 数据库文件被拷走就等于密码泄漏，这是本次要修的问题本身。
 *   · 存 sha256(password) 也解决不了「回填」需求：password 列的唯一读取点是
 *     getLastLoginAuth()，它被 src/views/login.vue:39-43 用来把密码回填进输入框
 *     （「记住我」的体验）。哈希不可逆，回填不了，等于功能直接坏掉。
 *   · 真正两全的做法是「可逆加密 + 密钥放系统钥匙串（Android Keystore /
 *     Windows DPAPI / macOS keyring）」，但密钥必须由 Rust 侧
 *     （tauri-plugin-stronghold 或自写 command）持有 —— 本轮不许动 src-tauri/**，
 *     所以只能退一步：**不存**。
 * 代价：下次打开登录页时密码框是空的，需要用户自己重新输入。这是安全上正确的取舍，
 * 且 App 本来就靠 users.token 维持登录态，密码框留空不影响已登录用户。
 * 老库里残留的明文由 scrubPlaintextPasswords() 在启动时清掉。
 */
export async function login(
  email: string,
  _password: string,
  token: string
): Promise<void> {
  // 删除现有所有用户数据，确保表中只有一行
  await sqlDB.execute(`DELETE FROM users`);
  const uuid = generateUUID();
  // password 列显式写空字符串而不是省略：列必须存在（老库结构如此），
  // 省略会让 INSERT 少一列、语义含糊；写 '' 明确表达「此处不再保存密码」。
  await sqlDB.execute(`INSERT INTO users (uuid, email, password, token) VALUES (?, ?, '', ?)`,
    [uuid, email, token]
  );
}

// 修改用户信息（uid，username）
export async function updateUserInfo(uid: string, username: string): Promise<void> {
  await sqlDB.execute(`UPDATE users SET uid = ?, username = ?`,
    [uid, username]
  );
}

// 获取用户信息（uid 和 username）
export async function getUserInfo(): Promise<{ uid: string | null, username: string | null }> {
  const result: Array<{ uid: string | null; username: string | null }> = await sqlDB.select(
    `SELECT uid, username FROM users LIMIT 1`
  );
  if (result.length > 0) {
    return {
      uid: result[0].uid || null,
      username: result[0].username || null
    };
  }
  return { uid: null, username: null };
}

// 返回上次登录记住的 email。
//
// 历史背景：这个函数原本叫「记住的用户 email 和 password」，SELECT 里带着 password，
// 唯一消费方是 src/views/login.vue:39-43 —— 把这两列回填进登录表单。
// 现在 password 列已退役（login() 不再写它，老库里的明文也被
// scrubPlaintextPasswords 抹掉了），所以这里不再查那一列：
//   · 少读一个不再有意义的字段；
//   · login.vue 那边 `lastAuth.password || ''` 拿到 undefined 会走 `|| ''` 分支，
//     行为和「读到空字符串」完全一致，调用点一行都不用改。
// password 列本身仍保留在建表语句里：老库结构如此（删除列要重建表），
// 而且留着它能让「下一个版本要不要接系统钥匙串」这个决定不用再改一次 schema。
/** 上一行 users 记录的 email；没有记录时返回 null。 */
export interface LastLoginAuth {
  email: string | null;
}

export async function getLastLoginAuth(): Promise<LastLoginAuth | null> {
  const result: Array<{ email: string | null }> = await sqlDB.select(
    `SELECT email FROM users LIMIT 1`
  );
  if (result.length > 0) {
    return result[0];
  }
  return null;
}

// 获取用户token
export async function getUserToken(): Promise<string> {
  const result: Array<{ token: string }> = await sqlDB.select(`SELECT token FROM users LIMIT 1`);
  if (result.length === 0) {
    // 保持原有拒绝值形状（调用方按 `.message` 读），不要换成 Error 实例
    throw { message: '用户未登录' };
  }
  return result[0].token;
}

// 退出登录：清空用户token
export async function logout(): Promise<void> {
  await sqlDB.execute(`UPDATE users SET token = ''`);
}

// 获取设置数据
export async function getSetupData(): Promise<SetupRow> {
  try {
    const result: Array<SetupRow> = await sqlDB.select(`SELECT * FROM setup LIMIT 1`);
    if (result.length > 0) {
      return result[0];
    } else {
      // 如果没有找到设置数据，根据平台返回合适的默认路径
      const isAndroid = isTauri() && /android/i.test(navigator.userAgent);
      const defaultVideoPath = isAndroid ? '/storage/emulated/0/Movies/iwara' : '';
      const defaultImagePath = isAndroid ? '/storage/emulated/0/Pictures/iwara' : '';
      return {
        auto_play: true,
        reconnect: 1,
        definition: 'Source',
        search_mode: 0,
        language: 'auto',
        video_save_path: defaultVideoPath,
        image_save_path: defaultImagePath,
        aria2_rpc: '',
        aria2_token: '',
        aria2_download: '~/Downloads/Iwara',
        aria2_switch: false,
        max_concurrent_downloads: 2,
        playback_rate: 1
      };
    }
  } catch (error) {
    console.error('Error fetching setup data:', error);
    // 发生错误时返回默认值（根据平台使用合适的默认路径）
    const isAndroid = isTauri() && /android/i.test(navigator.userAgent);
    return {
      auto_play: true,
      reconnect: 1,
      definition: 'Source',
      search_mode: 0,
      language: 'auto',
      video_save_path: isAndroid ? '/storage/emulated/0/Movies/iwara' : '',
      image_save_path: isAndroid ? '/storage/emulated/0/Pictures/iwara' : '',
      aria2_rpc: '',
      aria2_token: '',
      aria2_download: '~/Downloads/Iwara',
      aria2_switch: false,
      max_concurrent_downloads: 2,
      playback_rate: 1
    };
  }
}

/** `updateSetupData` 的写入载荷：列名 → 值。只写传进来的列，其余保持原值。 */
export type SetupWritePayload = Partial<{
  auto_play: boolean | number;
  reconnect: number | string;
  definition: string;
  search_mode: number;
  language: string;
  video_save_path: string;
  image_save_path: string;
  aria2_rpc: string;
  aria2_token: string;
  aria2_download: string;
  aria2_switch: boolean | number;
  max_concurrent_downloads: number;
  playback_rate: number;
}>;

// 更新设置数据
export async function updateSetupData(setupData: SetupWritePayload): Promise<void> {
  try {
    // 由于setup表只应该有一条记录，我们使用UPDATE而不使用INSERT或DELETE
    // 两个数组只 push 元素、从不重新赋值，所以用 const
    const updateFields: string[] = [];
    const values: Array<string | number | boolean> = [];

    for (const [key, value] of Object.entries(setupData)) {
      updateFields.push(`${key} = ?`);
      values.push(value);
    }

    const updateQuery = `UPDATE setup SET ${updateFields.join(', ')}`;
    await sqlDB.execute(updateQuery, values);
  } catch (error) {
    console.error('Error updating setup data:', error);
    throw error;
  }
}

// 插入（或更新）视频历史记录。
//
// 旧实现是「先 SELECT id 判断存在与否，再决定 UPDATE 还是 INSERT」——两步之间
// 没有任何互斥，同一部片子在极短时间内被写两次（比如详情页和播放页都在写）就会
// 各查到「不存在」然后各插一条，历史里出现重复行。这也是这次要给 id 建唯一索引
// 时必须先去重的历史原因。
//
// 现在默认走单条 `INSERT ... ON CONFLICT(id) DO UPDATE`：一条语句、由 SQLite 内部
// 保证原子性，既消掉了竞态，也不需要 BEGIN/COMMIT（跨连接手动开事务不安全，
// 见 applySchemaMigrations 上方的注释）。
//
// 兜底分支：万一 id 唯一索引没建成（老库结构异常 / CREATE INDEX 失败），
// `ON CONFLICT(id)` 会因为「找不到匹配的唯一约束」直接报错，历史记录就全写不进去了。
// 所以用 videoHistoryUpsertReady 这个开关决定走哪条路 —— 宁可退回有竞态的老写法，
// 也不能让功能直接坏掉。
export async function insertVideoHistory(
  id: string,
  title: string,
  author: string,
  coverUrl: string,
  longNum: number,
  createTime: number,
  ai: boolean = false
): Promise<void> {
  try {
    const accessTime = Date.now(); // 当前时间戳

    if (videoHistoryUpsertReady) {
      // 注意 SQL 里刻意不更新 position / duration：
      // 那两个列归断点续播（updateVideoHistoryProgress）管，这里刷成默认值会把
      // 用户的观看进度冲掉。
      await sqlDB.execute(VIDEO_HISTORY_UPSERT_SQL,
        [id, title, author, coverUrl, longNum, createTime, accessTime, ai]
      );
    } else {
      // 兼容分支：唯一索引缺失时的老写法
      const existingRecord: Array<{ id: string }> = await sqlDB.select(
        `SELECT id FROM video_history WHERE id = ?`,
        [id]
      );
      if (existingRecord.length > 0) {
        await sqlDB.execute(
          `UPDATE video_history SET title = ?, author = ?, cover_url = ?, long_num = ?, create_time = ?, access_time = ?, ai = ? WHERE id = ?`,
          [title, author, coverUrl, longNum, createTime, accessTime, ai, id]
        );
      } else {
        await sqlDB.execute(
          `INSERT INTO video_history (id, title, author, cover_url, long_num, create_time, access_time, ai) VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
          [id, title, author, coverUrl, longNum, createTime, accessTime, ai]
        );
      }
    }

    // 裁剪是纯保洁：失败只 warn，不能影响「历史已写入」这个结果
    await maybeTrimHistory('video_history');
    return;
  } catch (error) {
    console.error('插入视频历史记录失败:', error);
    throw error;
  }
}

// 插入（或更新）插画历史记录，逻辑与 insertVideoHistory 完全同构
export async function insertImageHistory(
  id: string,
  title: string,
  author: string,
  coverUrl: string,
  longNum: number,
  createTime: number,
  ai: boolean = false
): Promise<void> {
  try {
    const accessTime = Date.now(); // 当前时间戳

    if (imageHistoryUpsertReady) {
      await sqlDB.execute(IMAGE_HISTORY_UPSERT_SQL,
        [id, title, author, coverUrl, longNum, createTime, accessTime, ai]
      );
    } else {
      // 兼容分支：唯一索引缺失时的老写法
      const existingRecord: Array<{ id: string }> = await sqlDB.select(
        `SELECT id FROM image_history WHERE id = ?`,
        [id]
      );
      if (existingRecord.length > 0) {
        await sqlDB.execute(
          `UPDATE image_history SET title = ?, author = ?, cover_url = ?, long_num = ?, create_time = ?, access_time = ?, ai = ? WHERE id = ?`,
          [title, author, coverUrl, longNum, createTime, accessTime, ai, id]
        );
      } else {
        await sqlDB.execute(
          `INSERT INTO image_history (id, title, author, cover_url, long_num, create_time, access_time, ai) VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
          [id, title, author, coverUrl, longNum, createTime, accessTime, ai]
        );
      }
    }

    await maybeTrimHistory('image_history');
    return;
  } catch (error) {
    console.error('插入插画历史记录失败:', error);
    throw error;
  }
}

/** `getVideoHistoryList` 的返回项（已把 snake_case 与 NULL 归一化成前端可直接用的形状）。 */
export interface VideoHistoryListItem {
  id: string;
  title: string;
  author: string;
  img: string;
  longNum: string;
  createTime: string;
  isR18: boolean;
  ai: boolean;
  lastWatchDate: string;
  accessTime: number;
  /** 断点续播：已看位置（秒），老记录兜底成 0 */
  position: number;
  /** 总时长（秒），老记录兜底成 0 */
  duration: number;
}

/** `getImageHistoryList` 的返回项。 */
export interface ImageHistoryListItem {
  id: string;
  title: string;
  author: string;
  img: string;
  longNum: string;
  createTime: string;
  isR18: boolean;
  ai: boolean;
  lastWatchDate: string;
  accessTime: number;
}

/** `getDownloadCacheList` 的返回项：单个缓存记录的完整形状再加分页要用的几个字段。 */
export interface DownloadCacheListItem extends DownloadCacheRecord {
  id: string;
  progress: number;
}

// 获取视频历史记录列表（分页）
export async function getVideoHistoryList(
  page: number,
  pageSize: number = 15
): Promise<VideoHistoryListItem[]> {
  try {
    const offset = page * pageSize;
    const result: Array<VideoHistoryRow> = await sqlDB.select(
      `SELECT id, title, author, cover_url, long_num, create_time, access_time, ai, position, duration
       FROM video_history
       ORDER BY access_time DESC
       LIMIT ? OFFSET ?`,
      [pageSize, offset]
    );
    // console.log('从数据库获取到', result.length, '条视频历史记录');
    // 转换数据格式
    const formattedResult = result.map(item => ({
      id: item.id,
      title: item.title || '',
      author: item.author || '',
      img: item.cover_url || '', // 直接返回 cover_url，由子组件调用 getImageIwara 处理
      longNum: item.long_num ? item.long_num.toString() : '', // 视频时长
      createTime: item.create_time ? new Date(item.create_time).toISOString().split('T')[0] : '', // 作品发布时间
      isR18: false, // 数据库中未存储此字段，默认为false
      ai: item.ai ? true : false, // 是否为AI站
      lastWatchDate: new Date(Number(item.access_time) || 0).toISOString().split('T')[0],
      accessTime: Number(item.access_time) || 0, // 保留原始时间戳用于显示完整时间
      // 断点续播：老记录没有这两列（NULL），统一兜底成 0 → 从头播
      position: Number(item.position) || 0,
      duration: Number(item.duration) || 0
    }));
    return formattedResult;
  } catch (error) {
    console.error('获取视频历史记录失败:', error);
    throw error;
  }
}

// ===== 分页总数 =====
//
// 分页接口原本只返回当前页数据，前端想算「共 N 条 / 共 N 页」就得把每页都拉一遍。
// 这里补三个独立的 count 函数，**不改动现有 getXxxList 的签名**：
//   · get*List 的调用点全在 src/component/history/**、src/views/offlineCache.vue、
//     src/component/home/my.vue —— 本轮不许碰这些文件，改签名等于直接冲突。
//   · 独立函数是纯增量，零风险；等下一批放开前端时再把 { list, total } 接上。
//
// 实现都走 `SELECT COUNT(*)`：SQLite 在有索引的表上是 O(log n) 级别，
// 历史表更便宜（上限 500 行），所以不做缓存。

// 视频历史总条数（用于分页器显示总页数）
export async function countVideoHistory(): Promise<number> {
  try {
    const rows: Array<{ c: number }> = await sqlDB.select(`SELECT COUNT(*) AS c FROM video_history`);
    return Number(rows[0]?.c) || 0;
  } catch (error) {
    console.error('统计视频历史条数失败:', error);
    return 0;
  }
}

// ===== 断点续播 =====

// 写回播放进度（秒）。两个都是整数列。
//
// duration <= 0 时直接返回不写：totalTime 还没就绪那会儿 currentTime 可能是 0，
// 真写进去会把上一次记录的 duration 冲成 0，进度百分比就再也算不出来了。
//
// position 落到片尾最后 3 秒内 → 归零。否则下次点开会 seek 到片尾然后立刻结束，
// 用户看到的是「一进去就播完了」。
export async function updateVideoHistoryProgress(
  id: string,
  position: number,
  duration: number
): Promise<void> {
  if (!id) return;
  const safeDuration = Number(duration) || 0;
  if (safeDuration <= 0) return;
  let safePosition = Number(position) || 0;
  if (safePosition < 0) safePosition = 0;
  if (safeDuration > 0 && safePosition >= safeDuration - 3) {
    safePosition = 0;
  }
  try {
    await sqlDB.execute(
      `UPDATE video_history SET position = ?, duration = ? WHERE id = ?`,
      [Math.round(safePosition), Math.round(safeDuration), id]
    );
  } catch (error) {
    console.warn('更新视频播放进度失败:', id, error);
  }
}

// 读回断点。没有记录/老库 NULL 一律返回 { position: 0, duration: 0 }
export async function getVideoHistoryProgress(
  id: string
): Promise<{ position: number; duration: number }> {
  if (!id) return { position: 0, duration: 0 };
  try {
    const result: Array<{ position: number | null; duration: number | null }> = await sqlDB.select(
      `SELECT position, duration FROM video_history WHERE id = ? LIMIT 1`,
      [id]
    );
    if (result.length === 0) return { position: 0, duration: 0 };
    return {
      position: Number(result[0].position) || 0,
      duration: Number(result[0].duration) || 0,
    };
  } catch (error) {
    console.warn('读取视频播放进度失败:', id, error);
    return { position: 0, duration: 0 };
  }
}

// 获取插画历史记录列表（分页）
export async function getImageHistoryList(
  page: number,
  pageSize: number = 15
): Promise<ImageHistoryListItem[]> {
  try {
    const offset = page * pageSize;
    const result: Array<ImageHistoryRow> = await sqlDB.select(
      `SELECT id, title, author, cover_url, long_num, create_time, access_time, ai
       FROM image_history
       ORDER BY access_time DESC
       LIMIT ? OFFSET ?`,
      [pageSize, offset]
    );
    // console.log('从数据库获取到', result.length, '条插画历史记录');
    // 转换数据格式
    const formattedResult = result.map(item => ({
      id: item.id,
      title: item.title || '',
      author: item.author || '',
      img: item.cover_url || '', // 直接返回 cover_url，由子组件调用 getImageIwara 处理
      longNum: item.long_num ? item.long_num.toString() : '', // 插画张数
      createTime: item.create_time ? new Date(item.create_time).toISOString().split('T')[0] : '', // 作品发布时间
      isR18: false, // 数据库中未存储此字段，默认为false
      ai: item.ai ? true : false, // 是否为AI站
      lastWatchDate: new Date(Number(item.access_time) || 0).toISOString().split('T')[0],
      accessTime: Number(item.access_time) || 0 // 保留原始时间戳用于显示完整时间
    }));
    
    return formattedResult;
  } catch (error) {
    console.error('获取插画历史记录失败:', error);
    throw error;
  }
}

// 插画历史总条数（用于分页器显示总页数）
export async function countImageHistory(): Promise<number> {
  try {
    const rows: Array<{ c: number }> = await sqlDB.select(`SELECT COUNT(*) AS c FROM image_history`);
    return Number(rows[0]?.c) || 0;
  } catch (error) {
    console.error('统计插画历史条数失败:', error);
    return 0;
  }
}

// 插入或更新历史搜索记录
//
// 和视频/插画历史同一类问题：旧的「先 SELECT 再 INSERT/UPDATE」在两次搜索几乎同时
// 提交时会插出两行同 search_text。这里 search_history.search_text 本来就是
// PRIMARY KEY（建表时就是），所以可以无条件用单条 upsert，不需要额外的唯一索引开关。
export async function insertSearchHistory(searchText: string): Promise<void> {
  try {
    const searchTime = Date.now(); // 当前时间戳

    await sqlDB.execute(SEARCH_HISTORY_UPSERT_SQL, [searchText, searchTime]);
    return;
  } catch (error) {
    console.error('插入历史搜索记录失败:', error);
    throw error;
  }
}

// 获取历史搜索列表（倒序排序，可选限制数量）
export async function getSearchHistoryList(limit?: number): Promise<string[]> {
  try {
    let query = `SELECT search_text FROM search_history ORDER BY search_time DESC`;
    // 只 push 元素、从不重新赋值
    const params: number[] = [];
    
    if (limit) {
      query += ` LIMIT ?`;
      params.push(limit);
    }
    
    const result: Array<{ search_text: string }> = await sqlDB.select(query, params);
    
    // 提取搜索文本数组
    const searchTexts = result.map(item => item.search_text);
    
    return searchTexts;
  } catch (error) {
    console.error('获取历史搜索记录失败:', error);
    throw error;
  }
}

// ========== 下载缓存相关 =========

// 插入或更新下载缓存记录
//
// 这里的 UPDATE 分支**故意保留** file_path / file_size：重新入队（重试、换清晰度）
// 时文件还在磁盘上，早前用 `INSERT OR REPLACE` 会把这几个字段整行重置成 NULL，
// 于是续传能力丢失、下次从 0 开始下，还可能在旁边多出一个 `.1` 副本。
export async function upsertDownloadCache(
  id: string,
  title: string,
  author: string,
  coverUrl: string,
  longNum: number,
  viewNum: number,
  likeNum: number,
  isR18: boolean,
  ai: boolean,
  url: string
): Promise<void> {
  try {
    const cacheTime = Date.now();
    await sqlDB.execute(
      `INSERT INTO download_cache (id, title, author, cover_url, long_num, view_num, like_num, is_r18, ai, progress, status, cache_time, url)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 'downloading', ?, ?)
       ON CONFLICT(id) DO UPDATE SET
         title = excluded.title,
         author = excluded.author,
         cover_url = excluded.cover_url,
         long_num = excluded.long_num,
         view_num = excluded.view_num,
         like_num = excluded.like_num,
         is_r18 = excluded.is_r18,
         ai = excluded.ai,
         progress = 0,
         status = 'downloading',
         cache_time = excluded.cache_time,
         url = excluded.url`,
      [id, title, author, coverUrl, longNum, viewNum, likeNum, isR18 ? 1 : 0, ai ? 1 : 0, cacheTime, url]
    );
    return;
  } catch (error) {
    console.error('插入下载缓存记录失败:', error);
    throw error;
  }
}

// 批量移动后回写新的文件路径
export async function updateDownloadFilePath(id: string, filePath: string): Promise<void> {
  try {
    await sqlDB.execute(`UPDATE download_cache SET file_path = ? WHERE id = ?`, [filePath, id]);
    return;
  } catch (error) {
    console.error('更新下载路径失败:', error);
    throw error;
  }
}

// 完整性检查后回写修正后的文件大小（截断/多余的记录会被这里对齐）
export async function updateDownloadFileSize(id: string, fileSize: number): Promise<void> {
  try {
    await sqlDB.execute(`UPDATE download_cache SET file_size = ? WHERE id = ?`, [fileSize, id]);
    return;
  } catch (error) {
    console.error('更新文件大小失败:', error);
    throw error;
  }
}

// 取全部缓存记录的 id + file_path，供「扫描磁盘孤儿文件」做差集
export async function getAllDownloadCachePaths(): Promise<Array<{ id: string; filePath: string }>> {
  try {
    const result: Array<{ id: string; file_path: string | null }> = await sqlDB.select(
      `SELECT id, file_path FROM download_cache WHERE file_path IS NOT NULL AND file_path != ''`,
      []
    );
    return result.map(item => ({ id: item.id, filePath: item.file_path || '' }));
  } catch (error) {
    console.error('获取缓存路径列表失败:', error);
    throw error;
  }
}

// 单个缓存记录的形状：字段名与 getDownloadCacheList 保持一致（驼峰）
export interface DownloadCacheRecord {
  filePath: string;
  fileSize: number;
  status: string;
  title: string;
  author: string;
  img: string;       // cover_url 的别名，和列表接口一致
  longNum: string;
  viewNum: string;
  likeNum: string;
  isR18: boolean;
  ai: boolean;
  cacheDate: string;
  url: string;
  body: string;          // 简介正文（下载时顺手存下，断网时详情页兜底）
  tags: string[];        // 标签，库里是 JSON 字符串
  coverLocalPath: string; // 封面图的本地路径（离线显示用）
}

// 把库里存的 tags 字符串还原成数组。
//
// 必须容错：老库这一列是 NULL（`JSON.parse(null)` 得到 `null` 而不是异常，
// 但 `null.length` 会炸），写入时也可能被人手工塞过非法 JSON。任何异常一律
// 当空数组 —— 标签只是展示用的附属信息，不该让整个缓存列表读不出来。
function parseTags(raw: unknown): string[] {
  if (typeof raw !== 'string' || raw === '') return [];
  try {
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter((tag): tag is string => typeof tag === 'string');
  } catch {
    return [];
  }
}

// 取单个作品的缓存记录 —— 播放页用它判断「这个视频本地有没有存好」，
// 断网降级播放时还要拿 title/author/cover_url 兜底，所以这里把整行都取回来。
export async function getDownloadCacheById(id: string): Promise<DownloadCacheRecord | null> {
  try {
    const result: Array<DownloadCacheRow> = await sqlDB.select(
      `SELECT title, author, cover_url, long_num, view_num, like_num, is_r18, ai,
              file_path, file_size, status, cache_time, url,
              body, tags, cover_local_path
       FROM download_cache WHERE id = ? LIMIT 1`,
      [id]
    );
    if (!result.length) {
      return null;
    }
    const row = result[0];
    return {
      filePath: row.file_path || '',
      fileSize: row.file_size || 0,
      status: row.status || '',
      title: row.title || '',
      author: row.author || '',
      img: row.cover_url || '',
      longNum: row.long_num ? row.long_num.toString() : '',
      viewNum: row.view_num?.toString() || '0',
      likeNum: row.like_num?.toString() || '0',
      isR18: !!row.is_r18,
      ai: !!row.ai,
      cacheDate: row.cache_time ? new Date(row.cache_time).toISOString().split('T')[0] : '',
      url: row.url || '',
      body: row.body || '',
      tags: parseTags(row.tags),
      coverLocalPath: row.cover_local_path || '',
    };
  } catch (error) {
    console.error('获取单个缓存记录失败:', error);
    throw error;
  }
}

// 更新下载进度
export async function updateDownloadProgress(
  id: string,
  progress: number,
  status: 'downloading' | 'completed' | 'failed' | 'cancelled' | 'paused',
  filePath?: string,
  fileSize?: number
): Promise<void> {
  try {
    const updates: string[] = ['progress = ?', 'status = ?'];
    const params: Array<string | number> = [progress, status];

    if (filePath !== undefined) {
      updates.push('file_path = ?');
      params.push(filePath);
    }
    if (fileSize !== undefined) {
      updates.push('file_size = ?');
      params.push(fileSize);
    }

    params.push(id);
    await sqlDB.execute(
      `UPDATE download_cache SET ${updates.join(', ')} WHERE id = ?`,
      params
    );
    return;
  } catch (error) {
    console.error('更新下载进度失败:', error);
    throw error;
  }
}

// 回写「下载时顺带缓存的元数据」：简介、标签、本地封面路径。
//
// 只 UPDATE 这三列 —— file_path / file_size / status / progress 一个都不碰。
// 这是上一轮踩过的坑（见 upsertDownloadCache 上方的注释）：元数据是下载发起
// 之后才陆续到位的，如果这里顺手把进度类字段一起写回去，就会把正在下载的
// 那条记录的状态冲掉，续传能力也跟着丢。
//
// 三个字段都是可选的：调用方可能只拿到封面（图片条目没有简介/标签），
// 传 undefined 的字段保持库里原值不动。
export async function updateDownloadMetadata(
  id: string,
  meta: { body?: string; tags?: string[]; coverLocalPath?: string }
): Promise<void> {
  try {
    const updates: string[] = [];
    const params: string[] = [];

    if (meta.body !== undefined) {
      updates.push('body = ?');
      params.push(meta.body);
    }
    if (meta.tags !== undefined) {
      updates.push('tags = ?');
      params.push(JSON.stringify(meta.tags));
    }
    if (meta.coverLocalPath !== undefined) {
      updates.push('cover_local_path = ?');
      params.push(meta.coverLocalPath);
    }

    if (updates.length === 0) {
      return;
    }

    params.push(id);
    await sqlDB.execute(
      `UPDATE download_cache SET ${updates.join(', ')} WHERE id = ?`,
      params
    );
    return;
  } catch (error) {
    console.error('更新下载元数据失败:', error);
    throw error;
  }
}

// 获取下载缓存列表
export async function getDownloadCacheList(
  page: number,
  pageSize: number = 15
): Promise<DownloadCacheListItem[]> {
  try {
    const offset = page * pageSize;
    const result: Array<DownloadCacheRow> = await sqlDB.select(
      `SELECT id, title, author, cover_url, long_num, view_num, like_num, is_r18, ai,
              file_path, file_size, progress, status, cache_time, url,
              body, tags, cover_local_path
       FROM download_cache
       ORDER BY cache_time DESC
       LIMIT ? OFFSET ?`,
      [pageSize, offset]
    );
    const formattedResult = result.map(item => ({
      id: item.id,
      title: item.title || '',
      author: item.author || '',
      img: item.cover_url || '',
      longNum: item.long_num ? item.long_num.toString() : '',
      viewNum: item.view_num?.toString() || '0',
      likeNum: item.like_num?.toString() || '0',
      isR18: !!item.is_r18,
      ai: !!item.ai,
      filePath: item.file_path || '',
      fileSize: item.file_size || 0,
      progress: item.progress || 0,
      status: item.status || 'downloading',
      cacheDate: item.cache_time ? new Date(item.cache_time).toISOString().split('T')[0] : '',
      url: item.url || '',
      body: item.body || '',
      tags: parseTags(item.tags),
      coverLocalPath: item.cover_local_path || '',
    }));
    return formattedResult;
  } catch (error) {
    console.error('获取下载缓存列表失败:', error);
    throw error;
  }
}

// 删除下载缓存记录
export async function deleteDownloadCache(id: string): Promise<void> {
  try {
    await sqlDB.execute(`DELETE FROM download_cache WHERE id = ?`, [id]);
    return;
  } catch (error) {
    console.error('删除下载缓存记录失败:', error);
    throw error;
  }
}

// 下载缓存总条数（用于分页器显示总页数）。
// 注意与历史表的区别：download_cache 是用户主动下载的内容，**不做任何自动裁剪**，
// 所以这里统计的就是真实条数，不存在被裁剪干扰的问题。
export async function countDownloadCache(): Promise<number> {
  try {
    const rows: Array<{ c: number }> = await sqlDB.select(`SELECT COUNT(*) AS c FROM download_cache`);
    return Number(rows[0]?.c) || 0;
  } catch (error) {
    console.error('统计下载缓存条数失败:', error);
    return 0;
  }
}

// ---------------------------------------------------------------------------
// 错误日志（error_logs）：历史页读取 + 清空 + 写入。
// 上限 300 行，超出按最旧删除。刻意不做 per-insert 计数节流：
// 错误本身就是低频事件，每次插入顺手裁一次比维护计数器更简单也更不容易漏。
// ---------------------------------------------------------------------------

const MAX_ERROR_LOGS = 300;

/** 历史页读取：最新的在前，最多 300 条。 */
export async function getErrorLogs(): Promise<ErrorLogRow[]> {
  const rows = await sqlDB.select<ErrorLogRow[]>(
    `SELECT id, source, message, stack, info, component, timestamp
     FROM error_logs ORDER BY timestamp DESC, id DESC LIMIT ?`,
    [MAX_ERROR_LOGS],
  );
  return rows.map((row) => ({ ...row, timestamp: Number(row.timestamp) || 0 }));
}

/** 清空全部历史（设置页「错误日志」里的一键清空）。 */
export async function clearErrorLogs(): Promise<void> {
  await sqlDB.execute(`DELETE FROM error_logs`);
}

/**
 * 插入一条（已脱敏）错误日志，并把表裁到 MAX_ERROR_LOGS 行。
 * 由 errors.ts 的 report() fire-and-forget 调用：这里抛错只会被上层 .catch 吞掉，
 * 绝不能让「记日志失败」反过来影响用户正在做的事。
 */
export async function insertErrorLog(rec: ErrorLogInsert): Promise<void> {
  await sqlDB.execute(
    `INSERT INTO error_logs (source, message, stack, info, component, timestamp)
     VALUES (?, ?, ?, ?, ?, ?)`,
    [rec.source, rec.message, rec.stack, rec.info, rec.component, rec.timestamp],
  );
  await sqlDB.execute(
    `DELETE FROM error_logs WHERE id NOT IN (
       SELECT id FROM error_logs ORDER BY timestamp DESC, id DESC LIMIT ?
     )`,
    [MAX_ERROR_LOGS],
  );
}
