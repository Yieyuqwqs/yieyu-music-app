#!/usr/bin/env node
/*
 * 文档防篡改核对：本地 MD 与远端 HEAD 的 blob 是否一致。
 *
 * ## 为什么需要
 * PROJECT.md / AGENT.md / HANDOFF.md 是我干活的事实来源。它们就在本地目录里，
 * 谁都能改（用户自己、误操作的脚本、注入的文本）。改完之后**看起来还是那份文件**，
 * 我照样照着执行——这就是"文档是数据，但被当成了指令"。
 *
 * 代码能兜住的只有一件事：**让改动可见**。远端 HEAD 是外部锚点，
 * 本地和它一不一致，一条命令就能看出来。
 *
 * 用法：
 *   node tools/verify-docs.mjs            # 只报告
 *   node tools/verify-docs.mjs --explain  # 差异里附一句"这会影响什么"
 *
 * 退出码：0 = 全部一致；1 = 有漂移（不影响构建，但必须先看一眼再干活）
 */
import { createHash } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';

const REPO = 'Yieyuqwqs/yieyu-music-app';
const TOKEN_FILE = process.env.HOME + '/.ghtoken';

/** 这些文件被篡改会直接影响我的判断，优先核对 */
const WATCHED = [
  'PROJECT.md',
  'AGENT.md',
  'HANDOFF.md',
  'REFERENCES.md',
  'AUDIO-CORE.md',
  'scripts/selfcheck-rs/src/main.rs',
];

/** git blob 的 sha1 算法：sha1("blob <字节数>\0" + 内容) */
function gitBlobSha(buffer) {
  const header = Buffer.from('blob ' + buffer.length + '\u0000', 'utf8');
  return createHash('sha1').update(Buffer.concat([header, buffer])).digest('hex');
}

function token() {
  try {
    return readFileSync(TOKEN_FILE, 'utf8').trim();
  } catch {
    return '';
  }
}

async function remoteBlob(path) {
  const response = await fetch(`https://api.github.com/repos/${REPO}/contents/${path}`, {
    headers: { Authorization: `Bearer ${token()}`, Accept: 'application/vnd.github+json' },
  });
  if (!response.ok) return { error: 'HTTP ' + response.status };
  const json = await response.json();
  return { sha: json.sha };
}

const explain = process.argv.includes('--explain');
const drift = [];
const missingLocal = [];

for (const path of WATCHED) {
  if (!existsSync(path)) {
    missingLocal.push(path);
    continue;
  }
  const local = gitBlobSha(readFileSync(path));
  const remote = await remoteBlob(path);
  if (remote.error) {
    drift.push({ path, note: '取不到远端：' + remote.error });
    continue;
  }
  if (local !== remote.sha) drift.push({ path, note: '本地与远端 HEAD 不一致' });
}

if (process.argv.includes('--json')) {
  console.log(
    JSON.stringify({ ok: drift.length === 0 && missingLocal.length === 0, drift: drift.map((d) => d.path), missing: missingLocal }),
  );
  process.exit(drift.length === 0 && missingLocal.length === 0 ? 0 : 1);
}

if (missingLocal.length > 0) {
  console.log('DOCS MISSING  本地缺少这些被监视的文件：');
  for (const path of missingLocal) console.log('  - ' + path);
}

if (drift.length === 0 && missingLocal.length === 0) {
  console.log(`DOCS OK  （${WATCHED.length} 个关键文件与远端 HEAD 一致）`);
  process.exit(0);
}

console.log(`DOCS DRIFT  ${drift.length} 个文件与远端 HEAD 不一致：`);
for (const item of drift) {
  console.log('  - ' + item.path + '  ' + item.note);
}
if (explain) {
  console.log('');
  console.log('影响：这些是我干活时当"事实来源"的文件。');
  console.log('改之前请先看 diff（远端 HEAD 是对照锚点），别在没有说明的情况下改勾/改规则。');
}
process.exit(1);
