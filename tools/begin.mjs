#!/usr/bin/env node
/*
 * 开工第一条命令：把"我现在看到的世界"固化下来，给 push 当凭据。
 *
 * 它做的事（每件都是我那四次翻车的对应物）：
 * 1. 远端 HEAD 是什么（防止我在过期世界里干活）
 * 2. 关键文档有没有被改过（verify-docs；改过就必须一起推）
 * 3. 清单的 ✅ 拿不拿得出证据（status.mjs；勾了没证据 = LIE）
 * 4. 最近一次 CI 的结论（不猜"应该绿了吧"）
 *
 * 跑完写 .verify/begin.json，push 闸门（tools/gate.mjs）读它：
 * 没有/过期/HEAD 不一致/清单 LIE/漂移没推 → 拒绝推送。
 */
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { homedir } from 'node:os';

const OWNER = process.env.GH_OWNER || 'Yieyuqwqs';
const REPO = process.env.GH_REPO || 'yieyu-music-app';
const BRANCH = process.env.GH_BRANCH || 'main';
const MARKER = '.verify/begin.json';

function token() {
  try {
    return readFileSync(homedir() + '/.ghtoken', 'utf8').trim();
  } catch {
    return '';
  }
}

async function api(path) {
  const response = await fetch('https://api.github.com' + path, {
    headers: {
      Authorization: 'Bearer ' + token(),
      Accept: 'application/vnd.github+json',
    },
  });
  if (!response.ok) throw new Error('HTTP ' + response.status + ' ' + path);
  return response.json();
}

function run(args) {
  const result = spawnSync(process.execPath, args, { encoding: 'utf8' });
  return { ok: result.status === 0, out: (result.stdout || '') + (result.stderr || '') };
}

const head = (await api(`/repos/${OWNER}/${REPO}/git/ref/heads/${BRANCH}`)).object.sha;

const docs = run(['tools/verify-docs.mjs', '--json']);
let drift = [];
try {
  drift = JSON.parse(docs.out.trim().split('\n').pop()).drift || [];
} catch {
  drift = [];
}

const status = run(['tools/status.mjs']);
const statusText = status.ok ? 'ok' : 'lie';

let ci = { run: 0, conclusion: '-' };
try {
  const runs = await api(`/repos/${OWNER}/${REPO}/actions/runs?per_page=1&branch=${BRANCH}`);
  const latest = runs.workflow_runs?.[0];
  if (latest) ci = { run: latest.run_number, conclusion: latest.conclusion || latest.status };
} catch (error) {
  ci = { run: 0, conclusion: '取不到：' + error.message };
}

const marker = { at: Date.now(), head, status: statusText, drift, ci };
mkdirSync('.verify', { recursive: true });
writeFileSync(MARKER, JSON.stringify(marker, null, 2) + '\n');

console.log('BEGIN  ' + new Date(marker.at).toISOString());
console.log('  远端 HEAD   ' + head.slice(0, 7));
console.log('  关键文档    ' + (drift.length === 0 ? '与远端一致' : '改过：' + drift.join(' ') + '（推送时必须带上）'));
console.log('  清单证据    ' + (statusText === 'ok' ? '全部对得上' : '有 LIE，先修'));
console.log('  最近一次 CI #' + ci.run + ' ' + ci.conclusion);
if (statusText !== 'ok') {
  const lie = status.out.split('\n').filter((line) => line.includes('✗')).slice(0, 5);
  for (const line of lie) console.log('    ' + line.trim());
  process.exit(1);
}
