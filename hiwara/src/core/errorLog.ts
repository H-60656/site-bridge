/**
 * 错误日志的「脱敏 + 落库 + 导出文本」。
 *
 * 这里只放纯函数 + 一个 persist()：sanitize() 决定写进 SQLite 的内容长什么样，
 * formatForExport() 决定另存 .log / 分享的文本长什么样，二者共用同一份已脱敏数据。
 * 本文件不静态依赖运行时的 database 模块（persist 里才动态 import），可以独立单测。
 *
 * 为什么在写库前脱敏而不是查看时脱敏：错误信息可能带 token、签名 URL、本机绝对路径，
 * 一旦原文落盘就有隐私/泄露风险；统一在入口处理，查看页和导出读到的都是干净数据。
 */
import type { GlobalErrorRecord } from './errors'
import type { ErrorLogInsert, ErrorLogRow } from './database'

const MAX_MESSAGE = 500
const MAX_STACK = 2000
const MAX_INFO = 500
const MAX_COMPONENT = 200

/** 截断到 max 字符，超长时末尾加省略号，避免单条日志撑爆 DB / 导出文件。 */
export function clip(text: string, max: number): string {
  return text.length <= max ? text : `${text.slice(0, max)}…`
}

/**
 * 尽力脱敏：这是安全兜底不是解析器，宁可多打码也不漏。
 * 顺序有讲究：先切 URL 的 query/fragment，再处理头字段/键值/JWT，最后抹绝对路径。
 */
export function sanitize(text: string): string {
  if (!text) return ''
  let out = text

  // 1) URL 只留 origin + path：签名 CDN 的 expires/hash、临时下载凭证全在 query 里。
  out = out.replace(/https?:\/\/[^\s"'<>\\]+/gi, (url) => {
    const cut = url.search(/[?#]/)
    return cut === -1 ? url : `${url.slice(0, cut)}<query>`
  })

  // 2) Bearer 凭证 / Authorization 头。
  // Authorization 的值可能带空格（如 "Basic abc123"），所以吃到行尾/逗号/右括号为止，
  // 而不是在第一个空格停住 —— 否则 "Basic" 被抹了、真正敏感的 "abc123" 反而留下。
  out = out.replace(/Bearer\s+[A-Za-z0-9._~+/=-]+/gi, 'Bearer <redacted>')
  out = out.replace(/(authorization["']?\s*[:=]\s*["']?)[^\r\n,}&]+/gi, '$1<redacted>')

  // 3) 常见敏感键：token / password / secret / apiKey，覆盖 URL 参数与 JSON 字面量
  out = out.replace(
    /((?:token|access[_-]?token|refresh[_-]?token|password|passwd|secret|api[_-]?key)\s*["']?\s*[:=]\s*["']?)[^&\s"',}>\]]+/gi,
    '$1<redacted>',
  )

  // 4) JWT（eyJ 开头的三段 base64url）
  out = out.replace(/eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+/g, '<jwt>')

  // 5) 绝对路径：Android /storage/...；Windows 盘符路径需反斜杠（避免误伤 https:// 的 "s:/"）
  out = out.replace(/\/storage\/[^\s"'<>,;)]+/gi, '<path>')
  out = out.replace(/[A-Za-z]:\\[^\s"'<>,;)]*/g, '<path>')

  return out
}

/** 把一条内存错误记录转成入库参数（脱敏 + 各字段截断）。 */
export function toInsert(record: GlobalErrorRecord): ErrorLogInsert {
  return {
    source: clip(sanitize(record.source), 40),
    message: clip(sanitize(record.message), MAX_MESSAGE),
    stack: record.stack ? clip(sanitize(record.stack), MAX_STACK) : null,
    info: record.info ? clip(sanitize(record.info), MAX_INFO) : null,
    component: record.component ? clip(sanitize(record.component), MAX_COMPONENT) : null,
    timestamp: record.timestamp,
  }
}

/** fire-and-forget 落库；动态 import 让本文件不静态依赖 database，便于单测纯函数。 */
export async function persist(record: GlobalErrorRecord): Promise<void> {
  const { insertErrorLog } = await import('./database')
  await insertErrorLog(toInsert(record))
}

/** 生成另存 .log / 分享用的纯文本。version 由调用方传（避免全局常量妨碍单测）。 */
export function formatForExport(
  rows: ErrorLogRow[],
  meta: { version?: string; exportedAt?: Date } = {},
): string {
  const lines: string[] = [
    'Hiwara error log',
    `Version: ${meta.version ?? 'unknown'}`,
    `Exported: ${(meta.exportedAt ?? new Date()).toISOString()}`,
    `Entries: ${rows.length}`,
    '',
  ]
  for (const row of rows) {
    const time = new Date(row.timestamp).toISOString()
    const where = row.component ? ` ${row.component}:` : ''
    lines.push(`[${time}][${row.source}]${where} ${row.message}`)
    if (row.info) lines.push(`  info: ${row.info}`)
    if (row.stack) lines.push(`  stack: ${row.stack}`)
  }
  return lines.join('\n')
}
