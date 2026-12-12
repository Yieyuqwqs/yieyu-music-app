#!/usr/bin/env node
/*
 * 清单与事实的对照机：PROJECT.md 里勾了"✅"，就必须拿得出证据。
 *
 * ## 为什么需要（这是防御性里最大的那个洞）
 * PROJECT.md 是**数据**，但一直被我当事实用：它说"已完成"，我就不会去查。
 * 于是有人（人手改、脚本、注入）只要动一下表格里的 ✅，我就会照着假清单往前干，
 * 而且干得理直气壮。
 *
 * 这个工具把每条 ✅ 绑到"可执行证据"上（测试数量 / 文件存在 / 代码里没有某写法），
 * 三档输出：
 *   STATUS LIE     ✅ 说完成，但证据不成立      → 退出码 1
 *   STATUS STALE   证据成立，但清单没勾          → 提醒（不失败）
 *   STATUS UNCHECKED  勾了但没登记证据            → 提醒（不失败）
 *
 * ## 怎么加一条
 * 在 REGISTRY 里加一行：清单表格里的 # 号（或 9a 这类编号）+ 证据数组。
 * 证据只认三种硬事实：文件在不在、测试有几个、代码里有没有那种写法。
 * 没有"我觉得做完了"这种证据。
 */
import { existsSync, readFileSync } from 'node:fs';

const CHECKLIST = 'PROJECT.md';

/** 清单表格里的 ✅ 行，逐条绑证据 */
const REGISTRY = [
  { id: '4',  note: '媒体通知 MediaStyle 标准件', tests: ['core/player/src/androidTest/java/com/yieyu/core/player/service/NotificationControlsTest.kt'], min: 6 },
  { id: '8',  note: '冷启动读库异步', tests: ['core/network/src/test/java/com/yieyu/core/network/library/LibraryMergeTest.kt'], min: 5 },
  { id: '9',  note: '混响对齐', tests: ['core/native/src/androidTest/java/com/yieyu/core/nativebridge/NativeConvolverTest.kt'], min: 11 },
  { id: '9a', note: '换房间噪声/IR 归属', tests: ['core/player/src/test/java/com/yieyu/core/player/ReverbIrTest.kt'], min: 4 },
  { id: '9c', note: '31 段原生曲线', tests: ['core/native/src/androidTest/java/com/yieyu/core/nativebridge/NativeEqPresetTest.kt'], min: 5 },
  { id: '9d', note: '用户自存曲线', tests: ['core/domain/src/test/kotlin/com/yieyu/core/domain/codec/EqPresetCodecTest.kt'], min: 11 },
  { id: '9e', note: '假无损内核', tests: ['core/native/src/androidTest/java/com/yieyu/core/nativebridge/NativeLosslessProbeTest.kt'], min: 5 },
  { id: '9f', note: '假无损接进会话', tests: ['core/native/src/androidTest/java/com/yieyu/core/nativebridge/NativeSessionLosslessTest.kt'], min: 2 },
  { id: '10', note: '探针清理决策', files: ['PROBES.md'], code: [{ path: 'scripts/selfcheck-rs/src/main.rs', pattern: 'checkProbeOrphans' }] },
  { id: '12', note: '开源许可文件', files: ['NOTICE-steamaudio.txt', 'NOTICE-ir.txt'] },
  { id: '14', note: '明文 http 默认拦截（本地/局域网自动放行，公网看开关）', tests: ['core/domain/src/test/kotlin/com/yieyu/core/domain/util/CleartextPolicyTest.kt', 'core/network/src/test/java/com/yieyu/core/network/net/CleartextGuardInterceptorTest.kt'], min: 4 },
  { id: '15', note: '播放黑匣子', tests: ['core/player/src/test/java/com/yieyu/core/player/PlaybackProbeTest.kt'], min: 8 },
  { id: '16', note: '通知封面接入', tests: ['core/player/src/test/java/com/yieyu/core/player/artwork/ArtworkCacheTest.kt'], min: 8 },
];

function countTests(path) {
  if (!existsSync(path)) return -1;
  return (readFileSync(path, 'utf8').match(/@Test\b/g) || []).length;
}

/** 解析清单表格：| # | 事项 | 阶段 | 状态 | ... */
function parseTable(text) {
  const rows = new Map();
  for (const line of text.split('\n')) {
    if (!line.trimStart().startsWith('|')) continue;
    const cells = line.split('|').map((cell) => cell.trim());
    if (cells.length < 6) continue;
    const id = cells[1];
    if (!/^\d+[a-z]?$/.test(id)) continue;
    rows.set(id, { item: cells[2], status: cells[4] });
  }
  return rows;
}

function checkEvidence(entry) {
  const failures = [];
  for (const path of entry.files || []) {
    if (!existsSync(path)) failures.push('缺文件 ' + path);
  }
  for (const rule of entry.code || []) {
    if (!existsSync(rule.path)) {
      failures.push('缺文件 ' + rule.path);
      continue;
    }
    if (!readFileSync(rule.path, 'utf8').includes(rule.pattern)) {
      failures.push(rule.path + ' 里找不到 ' + rule.pattern);
    }
  }
  for (const path of entry.tests || []) {
    const count = countTests(path);
    if (count < 0) failures.push('缺测试文件 ' + path);
    else if (count < entry.min) failures.push(path.split('/').pop() + ' 只有 ' + count + ' 例（要求 ≥' + entry.min + '）');
  }
  return failures;
}

/** 逐条对证：可注入 rows + registry，便于自测 */
function evaluate(rows, registry) {
  const lies = [];
  const stale = [];
  const unchecked = [];

  for (const entry of registry) {
    const row = rows.get(entry.id);
    if (!row) {
      lies.push({ id: entry.id, note: entry.note, reason: '清单里找不到 #' + entry.id + ' 这一行（被删或编号改了）' });
      continue;
    }
    const claimedDone = row.status.includes('✅');
    const failures = checkEvidence(entry);
    if (claimedDone && failures.length > 0) {
      lies.push({ id: entry.id, note: entry.note, reason: failures.join('；') });
    } else if (!claimedDone && failures.length === 0) {
      stale.push({ id: entry.id, note: entry.note, reason: '证据齐了但清单没勾（' + row.status + '）' });
    }
  }

  for (const [id, row] of rows) {
    if (!row.status.includes('✅')) continue;
    if (!registry.some((entry) => entry.id === id)) {
      unchecked.push({ id, note: row.item.slice(0, 28) });
    }
  }

  return { lies, stale, unchecked };
}

function report(lies, stale, unchecked, totalRows) {
  const line = (kind, body) => console.log('  ' + kind + ' ' + body);

if (lies.length > 0) {
  console.log('STATUS LIE  ' + lies.length + ' 条「已完成」拿不出证据：');
  for (const item of lies) line('✗', '#' + item.id + ' ' + item.note + '：' + item.reason);
}
if (stale.length > 0) {
  console.log('STATUS STALE  ' + stale.length + ' 条证据齐了但没勾：');
  for (const item of stale) line('·', '#' + item.id + ' ' + item.note + '：' + item.reason);
}
if (unchecked.length > 0) {
  console.log('STATUS UNCHECKED  ' + unchecked.length + ' 条勾了但没登记证据（加一行就能管住）：');
  for (const item of unchecked) line('?', '#' + item.id + ' ' + item.note);
}

  if (lies.length > 0) return 1;
  if (stale.length === 0 && unchecked.length === 0) {
    console.log('STATUS OK  （' + REGISTRY.length + ' 条已完成项都能拿证据对上；另有 ' + (totalRows - REGISTRY.length) + ' 条未登记）');
  }
  return 0;
}

/** 自测：三档判定必须都灵（假安全性的老毛病，工具也得自己验证） */
function selftest() {
  const rows = new Map([
    ['1', { item: '有证据且勾了', status: '✅' }],
    ['2', { item: '说完成但没证据', status: '✅' }],
    ['3', { item: '证据齐但没勾', status: '🟨' }],
    ['4', { item: '勾了但没登记', status: '✅' }],
  ]);
  const registry = [
    { id: '1', note: 'ok', files: ['PROJECT.md'] },
    { id: '2', note: 'lie', files: ['这个文件不存在.txt'] },
    { id: '3', note: 'stale', files: ['PROJECT.md'] },
  ];
  const result = evaluate(rows, registry);
  const checks = [
    ['LIE 必须报出来', result.lies.length === 1 && result.lies[0].id === '2'],
    ['STALE 必须报出来', result.stale.length === 1 && result.stale[0].id === '3'],
    ['UNCHECKED 必须报出来', result.unchecked.length === 1 && result.unchecked[0].id === '4'],
    ['没有假阳性', result.lies.length === 1],
  ];
  let failed = 0;
  for (const [name, ok] of checks) {
    if (ok) console.log('✅ ' + name);
    else { console.log('✗ ' + name); failed += 1; }
  }
  return failed === 0 ? 0 : 1;
}

if (process.argv.includes('--selftest')) {
  process.exit(selftest());
}

const rows = parseTable(readFileSync(CHECKLIST, 'utf8'));
const { lies, stale, unchecked } = evaluate(rows, REGISTRY);
process.exit(report(lies, stale, unchecked, rows.size));
