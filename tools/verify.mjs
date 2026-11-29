#!/usr/bin/env node
/*
 * 一条命令验完：本地静态检查 → 等 CI（含模拟器仪器测试）→ 出文字结论。
 *
 * 存在的理由：这台手机上没有编译器，判断"我的改动对不对"完全依赖 CI。
 * 之前每轮都要手写一堆 curl/node 去看 job 状态、翻测试报告 HTML —— 那是纯消耗。
 * 现在把整条链固化成脚本，输出只有两种东西：通过/失败，以及失败时的原文。
 *
 * 用法：
 *   node tools/verify.mjs local          # 只跑本地静态检查（selfcheck + audit）
 *   node tools/verify.mjs ci [秒]        # 等最近一次 run（默认 900s），出结论
 *   node tools/verify.mjs ci fast [秒]   # 只等 compile 与 test（不等 release/模拟器）
 *   node tools/verify.mjs all            # local + ci fast
 *
 * 令牌：$GH_TOKEN 或 ~/.ghtoken
 */
import { execSync } from 'node:child_process';
import { existsSync, mkdtempSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { join } from 'node:path';

// --out <文件>：把同样的输出写进文件，方便后台跑完直接读
const OUT_ARG_INDEX = process.argv.indexOf('--out');
const OUT_FILE = OUT_ARG_INDEX > 0 ? process.argv[OUT_ARG_INDEX + 1] : null;
const collected = [];
const rawLog = console.log.bind(console);
console.log = (...args) => {
  const line = args.map((a) => (typeof a === 'string' ? a : JSON.stringify(a))).join(' ');
  collected.push(line);
  rawLog(line);
};
function flushOut() {
  if (!OUT_FILE) return;
  try {
    writeFileSync(OUT_FILE, collected.join('\n') + '\n');
  } catch (e) {
    rawLog('写文件失败：' + e.message);
  }
}

const OWNER = process.env.GH_OWNER || 'Yieyuqwqs';
const REPO = process.env.GH_REPO || 'yieyu-music-app';
const API = 'https://api.github.com';

function token() {
  if (process.env.GH_TOKEN) return process.env.GH_TOKEN.trim();
  const path = homedir() + '/.ghtoken';
  if (existsSync(path)) return readFileSync(path, 'utf8').trim();
  return '';
}

const H = { Authorization: 'Bearer ' + token(), Accept: 'application/vnd.github+json' };

async function api(path) {
  const res = await fetch(API + path, { headers: H, redirect: 'follow' });
  const text = await res.text();
  if (!res.ok) throw new Error('HTTP ' + res.status + ' ' + path + '：' + text.slice(0, 200));
  return text ? JSON.parse(text) : {};
}

// ---------------------------------------------------------------- 本地

function runLocal() {
  console.log('== 本地静态检查 ==');
  let ok = true;
  for (const cmd of ['node scripts/selfcheck.mjs', 'node tools/audit.mjs']) {
    try {
      const out = execSync(cmd, { encoding: 'utf8', maxBuffer: 32 * 1024 * 1024 });
      const first = out.split('\n').filter(Boolean).slice(0, 2).join(' / ');
      console.log('  ✅ ' + cmd + '  → ' + first);
    } catch (error) {
      ok = false;
      console.log('  ❌ ' + cmd);
      console.log((error.stdout || error.message || '').split('\n').slice(0, 12).join('\n'));
    }
  }
  return ok;
}

// ---------------------------------------------------------------- CI

const ERROR_PATTERNS = [/e: file:\/\/\S+:\d+:\d+ .*/, /FAILED$/, /AssertionError/, /expected:.*but was:/, /^\s*error: /];

async function jobLogErrors(job) {
  const res = await fetch(API + '/repos/' + OWNER + '/' + REPO + '/actions/jobs/' + job.id + '/logs', {
    headers: H,
    redirect: 'follow',
  });
  if (!res.ok) return [];
  const text = await res.text();
  const lines = text
    .split('\n')
    .map((l) => l.replace(/^\S+Z\s/, '').trimEnd())
    .filter((l) => ERROR_PATTERNS.some((p) => p.test(l)));
  return [...new Set(lines)].slice(0, 12);
}

async function downloadArtifact(name, runId) {
  const artifacts = await api('/repos/' + OWNER + '/' + REPO + '/actions/runs/' + runId + '/artifacts');
  const target = (artifacts.artifacts || []).find((a) => a.name === name);
  if (!target) return null;
  const dir = mkdtempSync(join(tmpdir(), 'dsh-verify-'));
  const zip = join(dir, 'a.zip');
  const res = await fetch(API + '/repos/' + OWNER + '/' + REPO + '/actions/artifacts/' + target.id + '/zip', {
    headers: H,
    redirect: 'follow',
  });
  writeFileSync(zip, Buffer.from(await res.arrayBuffer()));
  execSync('unzip -q -o ' + zip + ' -d ' + dir);
  return dir;
}

function walk(dir, predicate) {
  const out = [];
  for (const name of readdirSync(dir)) {
    const full = join(dir, name);
    if (statSync(full).isDirectory()) out.push(...walk(full, predicate));
    else if (predicate(name)) out.push(full);
  }
  return out;
}

/** 把 JUnit XML 里的失败用例读成文字（模拟器仪器测试的报告就是这种格式） */
function summarizeJUnit(dir) {
  const lines = [];
  const files = walk(dir, (n) => /^TEST-.*\.xml$/.test(n));
  let total = 0;
  let failures = 0;
  for (const file of files) {
    const xml = readFileSync(file, 'utf8');
    for (const m of xml.matchAll(/<testsuite[^>]*tests="(\d+)"[^>]*failures="(\d+)"/g)) {
      total += Number(m[1]);
      failures += Number(m[2]);
    }
    for (const m of xml.matchAll(/<testcase[^>]*name="([^"]+)"[\s\S]{0,800}?<failure[^>]*>([\s\S]{0,300}?)<\/failure>/g)) {
      lines.push('  ✗ ' + m[1] + '：' + m[2].replace(/\s+/g, ' ').slice(0, 160));
    }
  }
  return { total, failures, lines };
}

async function runCi({ fast, limitSeconds }) {
  const limitMs = limitSeconds * 1000;
  const started = Date.now();
  const GATES = fast ? ['compile', 'test'] : ['compile', 'test', 'native', 'release'];

  let run;
  let jobs;
  for (;;) {
    const data = await api('/repos/' + OWNER + '/' + REPO + '/actions/runs?per_page=1');
    run = (data.workflow_runs || [])[0];
    if (!run) return false;
    // 刚创建的 run 有时还查不到 jobs（GitHub 侧 404），当作"还没准备好"继续等
    try {
      const jobData = await api('/repos/' + OWNER + '/' + REPO + '/actions/runs/' + run.id + '/jobs');
      jobs = jobData.jobs || [];
    } catch (error) {
      console.log('run 尚未就绪，稍等…（' + error.message.slice(0, 60) + '）');
      await new Promise((r) => setTimeout(r, 15000));
      continue;
    }
    const relevant = fast ? jobs.filter((j) => GATES.includes(j.name)) : jobs;
    const done = relevant.length > 0 && relevant.every((j) => j.conclusion !== null);
    if (done) break;
    if (Date.now() - started > limitMs) {
      console.log('等待超时，当前状态：');
      break;
    }
    await new Promise((r) => setTimeout(r, 15000));
  }

  console.log('\n== CI ==');
  console.log('run #' + run.run_number + '  ' + run.html_url);
  let failed = [];
  for (const job of jobs) {
    if (fast && !GATES.includes(job.name)) continue;
    const mark = job.conclusion === 'success' ? '✅' : job.conclusion === null ? '⏳' : '❌';
    const seconds = job.started_at && job.completed_at
      ? Math.round((new Date(job.completed_at) - new Date(job.started_at)) / 1000) + 's'
      : '-';
    console.log('  ' + mark + ' ' + job.name.padEnd(8) + ' ' + (job.conclusion ?? job.status) + '  ' + seconds);
    if (job.conclusion && job.conclusion !== 'success') failed.push(job);
  }

  for (const job of failed) {
    console.log('\n—— ' + job.name + ' 的错误 ——');
    const errors = await jobLogErrors(job);
    if (errors.length === 0) console.log('  （日志里没匹配到错误行，去 ' + job.html_url + ' 看）');
    for (const line of errors) console.log('  ' + line.replace(/.*yieyu-music-app\//, ''));
  }

  // 单元测试 / 仪器测试的具体失败用例
  if (failed.some((j) => j.name === 'test')) {
    const dir = await downloadArtifact('yieyu-test-report', run.id);
    if (dir) {
      const { total, failures, lines } = summarizeJUnit(dir);
      console.log('\n—— 单元测试：' + total + ' 例，失败 ' + failures + ' ——');
      for (const line of lines.slice(0, 10)) console.log(line);
    }
  }
  if (failed.some((j) => j.name === 'native')) {
    const dir = await downloadArtifact('yieyu-native-test-report', run.id);
    if (dir) {
      const { total, failures, lines } = summarizeJUnit(dir);
      console.log('\n—— 仪器测试（模拟器）：' + total + ' 例，失败 ' + failures + ' ——');
      for (const line of lines.slice(0, 10)) console.log(line);
    }
  }

  console.log('\n结论：' + (failed.length === 0 ? '全部通过' : failed.length + ' 个 job 失败'));
  return failed.length === 0;
}

// ---------------------------------------------------------------- 入口

const args = process.argv.slice(2).filter((a) => a !== '');
const mode = args[0] || 'all';
const fast = args.includes('fast');
const secondsArg = args.find((a, i) => /^\d+$/.test(a) && args[i - 1] !== '--out');
const limitSeconds = secondsArg ? Number(secondsArg) : fast ? 420 : 900;

if (mode === 'local') {
  const ok = runLocal();
  flushOut();
  process.exit(ok ? 0 : 1);
}
if (mode === 'ci') {
  const ok = await runCi({ fast, limitSeconds });
  flushOut();
  process.exit(ok ? 0 : 1);
}
// all
const localOk = runLocal();
const ciOk = await runCi({ fast: true, limitSeconds });
flushOut();
process.exit(localOk && ciOk ? 0 : 1);
