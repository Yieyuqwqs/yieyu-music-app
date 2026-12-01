#!/usr/bin/env node
/*
 * 推送闸门：没"报过到"不许推。
 *
 * ## 为什么要有这个（这是给我自己上的枷锁）
 * 我已经四次在没有核对的情况下相信"文件里写的/别人说的"：
 * 删了还在用的 import、把服务没启动当结论、拿手勾的 ✅ 当已完成。
 * 事后补规则有用，但**规则管的是"下次"，管不住"这次偷懒"**。
 * 所以加一道机械闸门：不跑 begin 就没有全绿凭据，push 直接拒绝。
 *
 * ## 判定（纯函数，可自测）
 * - 没有凭据文件            → 拒绝
 * - 凭据太旧（>12 小时）     → 拒绝
 * - 远端 HEAD 和凭据不一致   → 拒绝（有人推过东西，我看到的可能是过期世界）
 * - 清单判定是 LIE          → 拒绝（勾了但没证据）
 * - 有文档漂移但没一起推     → 拒绝（改过的事实来源不许只留在本地）
 */
import { existsSync, readFileSync } from 'node:fs';

export const MAX_AGE_MS = 12 * 60 * 60 * 1000;

/**
 * @param {{at?:number, head?:string, status?:string, drift?:string[]}|null} marker
 * @param {{now?:number, head?:string, paths?:string[]}} context
 * @returns {{ok:boolean, reason?:string, hint?:string}}
 */
export function evaluateGate(marker, context) {
  const now = context.now ?? Date.now();
  const head = context.head ?? '';
  const paths = context.paths ?? [];

  if (!marker) {
    return { ok: false, reason: '没有开工凭据', hint: '先跑 node tools/begin.mjs' };
  }
  if (!marker.at || now - marker.at > MAX_AGE_MS) {
    return { ok: false, reason: '开工凭据过期（>12 小时）', hint: '先跑 node tools/begin.mjs' };
  }
  if (marker.head !== head) {
    return {
      ok: false,
      reason: '远端 HEAD 变了（凭据是 ' + String(marker.head).slice(0, 7) + '，现在是 ' + head.slice(0, 7) + '）',
      hint: '重跑 node tools/begin.mjs，别用过期的世界干活',
    };
  }
  if (marker.status === 'lie') {
    return { ok: false, reason: '清单和证据对不上（STATUS LIE）', hint: '修代码或改勾，再重跑 begin' };
  }
  const drift = marker.drift || [];
  const missing = drift.filter((path) => !paths.includes(path));
  if (missing.length > 0) {
    return {
      ok: false,
      reason: '这些文档本地改过但没推：' + missing.join(' '),
      hint: '把它们加进这次推送，或跑 verify-docs 看清差异',
    };
  }
  return { ok: true };
}

/** 闸门自己也得被验：五种拒绝 + 一种放行 */
function selftest() {
  const now = 1_000_000_000_000;
  const fresh = { at: now - 1000, head: 'abc', status: 'ok', drift: [] };
  const cases = [
    ['没有凭据 → 拒绝', !evaluateGate(null, { now, head: 'abc' }).ok],
    ['凭据过期 → 拒绝', !evaluateGate({ ...fresh, at: now - MAX_AGE_MS - 1 }, { now, head: 'abc' }).ok],
    ['HEAD 变了 → 拒绝', !evaluateGate(fresh, { now, head: 'def' }).ok],
    ['清单 LIE → 拒绝', !evaluateGate({ ...fresh, status: 'lie' }, { now, head: 'abc' }).ok],
    [
      '有漂移没推 → 拒绝',
      !evaluateGate({ ...fresh, drift: ['PROJECT.md'] }, { now, head: 'abc', paths: ['app/x.kt'] }).ok,
    ],
    [
      '漂移一起推 → 放行',
      evaluateGate({ ...fresh, drift: ['PROJECT.md'] }, { now, head: 'abc', paths: ['PROJECT.md'] }).ok,
    ],
    ['全绿 → 放行', evaluateGate(fresh, { now, head: 'abc', paths: [] }).ok],
  ];
  let failed = 0;
  for (const [name, ok] of cases) {
    if (ok) console.log('✅ ' + name);
    else {
      console.log('✗ ' + name);
      failed += 1;
    }
  }
  return failed === 0 ? 0 : 1;
}

if (process.argv[1] && process.argv[1].endsWith('gate.mjs')) {
  if (process.argv.includes('--selftest')) process.exit(selftest());
  const markerPath = '.verify/begin.json';
  const marker = existsSync(markerPath) ? JSON.parse(readFileSync(markerPath, 'utf8')) : null;
  console.log(JSON.stringify(marker, null, 2));
}
