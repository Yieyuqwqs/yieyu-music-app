#!/usr/bin/env node
/*
 * CI 一条命令看完：等运行结束、列出每个 job 的结论、失败时把真正的错误行抓出来。
 *
 * 为什么要这个脚本：这台手机上没有 adb/logcat，每次改完只能靠 CI 出结论；
 * 手写 curl + node -e 一轮要好几条命令，还容易看串行。这里把流程固化下来。
 *
 * 用法：
 *   node tools/ci.mjs last            # 只看最近一次运行的结论
 *   node tools/ci.mjs watch [秒数]     # 轮询直到结束（默认 900 秒）
 *   node tools/ci.mjs logs <jobId>    # 拉某个 job 的日志并提取错误行
 *
 * Token：优先 $GH_TOKEN，其次 ~/.ghtoken（只在本地用，不写进仓库）
 */
import { readFileSync, existsSync } from 'node:fs';
import { homedir } from 'node:os';

const OWNER = process.env.GH_OWNER || 'Yieyuqwqs';
const REPO = process.env.GH_REPO || 'yieyu-music-app';
const API = 'https://api.github.com';

function token() {
  if (process.env.GH_TOKEN) return process.env.GH_TOKEN.trim();
  const path = `${homedir()}/.ghtoken`;
  if (existsSync(path)) return readFileSync(path, 'utf8').trim();
  return '';
}

async function api(path) {
  const res = await fetch(API + path, {
    headers: {
      Authorization: `Bearer ${token()}`,
      Accept: 'application/vnd.github+json',
    },
  });
  const text = await res.text();
  if (!res.ok) throw new Error(`HTTP ${res.status} ${path}: ${text.slice(0, 200)}`);
  return text ? JSON.parse(text) : {};
}

async function latestRun() {
  const data = await api(`/repos/${OWNER}/${REPO}/actions/runs?per_page=1`);
  return (data.workflow_runs || [])[0];
}

async function jobsOf(runId) {
  const data = await api(`/repos/${OWNER}/${REPO}/actions/runs/${runId}/jobs`);
  return data.jobs || [];
}

function report(run, jobs) {
  console.log(`run #${run.run_number}  ${run.status}  ${run.conclusion ?? '-'}`);
  console.log(`  ${run.html_url}`);
  for (const job of jobs) {
    const mark = job.conclusion === 'success' ? '✅' : job.conclusion === null ? '⏳' : '❌';
    console.log(`  ${mark} ${job.name.padEnd(8)} ${job.conclusion ?? job.status}`);
    for (const step of job.steps || []) {
      if (step.conclusion && !['success', 'skipped'].includes(step.conclusion)) {
        console.log(`       ✗ ${step.name}`);
      }
    }
  }
}

const ERROR_PATTERNS = [
  /e: file:\/\/\S+:\d+:\d+ .*/,          // Kotlin 编译错误
  /FAILED$/,                                 // Gradle：xxxTest > name FAILED
  /Test > .* FAILED/,
  /AssertionError/,
  /expected:.*but was:/,                     // 断言期望/实际
  /^.*Test failed.*$/,
  /^\s*error: .*/,
  /FAILURE: Build failed/,
  /There were failing tests/,
  /Caused by: (?!.*MarkedVerificationException).*/,  // 真实原因（跳过那层包装）
];

/**
 * 环境抖动（不是代码错）。
 *
 * 这一类必须明确标出来，否则最贵的不是失败本身，是**误判**：
 * 我会以为是代码写错，去改一堆本来正确的代码；用户会以为又要等一轮。
 * 实测过的一次：native job 报 "could not connect to TCP port 5554: Connection refused"，
 * 原因是宿主 KVM 抖动、模拟器没起来（CI #450）。
 */
const FLAKES = [
  {
    test: /could not connect to TCP port 5554|emulator: ERROR|Failed to boot|boot timed out|No space left on device/i,
    verdict: '模拟器没起来（环境抖动）→ 不是代码错，直接重跑这条 job；workflow 已带一次自动重试',
  },
  {
    test: /Read timed out|Connection reset by peer|Could not resolve host|etimedout/i,
    verdict: '网络/依赖下载抖动 → 不是代码错，重跑',
  },
  {
    test: /Daemon disappeared|Gradle build daemon crashed|There is no space left/i,
    verdict: 'Gradle 守护进程崩了（内存/磁盘）→ 不是代码错，重跑；连续两次再查代码',
  },
];

function classifyFlake(text) {
  for (const f of FLAKES) if (f.test.test(text)) return f.verdict;
  return null;
}

async function dumpErrors(job) {
  const res = await fetch(`${API}/repos/${OWNER}/${REPO}/actions/jobs/${job.id}/logs`, {
    headers: { Authorization: `Bearer ${token()}`, Accept: 'application/vnd.github+json' },
    redirect: 'follow',
  });
  if (!res.ok) {
    console.log(`  （拉不到 ${job.name} 的日志：HTTP ${res.status}）`);
    return;
  }
  const text = await res.text();
  const lines = text.split('\n');
  const hits = [];
  for (const line of lines) {
    const clean = line.replace(/^\S+Z\s/, '').trimEnd();
    if (ERROR_PATTERNS.some((p) => p.test(clean))) hits.push(clean);
  }
  const unique = [...new Set(hits)];
  console.log(`\n—— ${job.name} 的错误行（${unique.length}）——`);
  for (const line of unique.slice(0, 12)) console.log('  ' + line.replace(/file:\/\/\S*yieyu-music-app\//, ''));
  if (unique.length === 0) console.log('  （没匹配到错误行，看完整日志：' + job.html_url + '）');
  const flake = classifyFlake(text);
  console.log(flake ? '  → 判定：' + flake : '  → 判定：像是真错误（不是环境抖动），按上面的错误行修');
}

const [, , command, arg] = process.argv;

// `node tools/ci.mjs fast` —— 只等 compile 与 test（不等 release / 模拟器），
//   用来把"我这行代码错没错"的反馈压到 2~3 分钟。
if (command === 'fast') {
  const limitMs = (Number(arg) || 600) * 1000;
  const started = Date.now();
  const GATE_JOBS = ['compile', 'test'];
  for (;;) {
    const run = await latestRun();
    const jobs = await jobsOf(run.id);
    const gates = jobs.filter((j) => GATE_JOBS.includes(j.name));
    const done = gates.length > 0 && gates.every((j) => j.conclusion !== null);
    const failed = gates.filter((j) => j.conclusion && j.conclusion !== 'success');
    if (done || (failed.length > 0 && done)) {
      console.log('run #' + run.run_number + '  ' + run.html_url);
      for (const job of jobs) {
        const mark = job.conclusion === 'success' ? '✅' : job.conclusion === null ? '⏳' : '❌';
        console.log('  ' + mark + ' ' + job.name.padEnd(8) + ' ' + (job.conclusion ?? job.status));
      }
      for (const job of failed) await dumpErrors(job);
      process.exit(failed.length > 0 ? 1 : 0);
    }
    if (Date.now() - started > limitMs) {
      console.log('等待超时，当前状态：');
      report(run, jobs);
      process.exit(2);
    }
    await new Promise((r) => setTimeout(r, 15000));
  }
}
// `node tools/ci.mjs testfail` —— 下载测试报告 artifact，把失败的异常原文挖出来
if (command === 'testfail') {
  const { execSync } = await import('node:child_process');
  const { mkdtempSync, readdirSync, statSync, writeFileSync: writeZip } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const { join } = await import('node:path');
  const run = await latestRun();
  const artifacts = await api('/repos/' + OWNER + '/' + REPO + '/actions/runs/' + run.id + '/artifacts');
  const report = (artifacts.artifacts || []).find((a) => a.name === 'yieyu-test-report');
  if (!report) { console.log('没有测试报告 artifact'); process.exit(0); }
  const dir = mkdtempSync(join(tmpdir(), 'dsh-test-'));
  const zipPath = join(dir, 'report.zip');
  const res = await fetch(API + '/repos/' + OWNER + '/' + REPO + '/actions/artifacts/' + report.id + '/zip', {
    headers: { Authorization: 'Bearer ' + token(), Accept: 'application/vnd.github+json' },
    redirect: 'follow',
  });
  writeZip(zipPath, Buffer.from(await res.arrayBuffer()));
  execSync('unzip -q -o ' + zipPath + ' -d ' + dir);
  const walk = (d) => {
    const out = [];
    for (const name of readdirSync(d)) {
      const full = join(d, name);
      if (statSync(full).isDirectory()) out.push(...walk(full));
      else if (/Test\.html$/.test(name)) out.push(full);
    }
    return out;
  };
  const files = walk(dir);
  let shown = 0;
  for (const file of files) {
    const html = readFileSync(file, 'utf8');
    if (!/failures/.test(html)) continue;
    const pres = [...html.matchAll(/<pre>([\s\S]{0,1200}?)<\/pre>/g)].map((m) => m[1]);
    if (pres.length === 0) continue;
    console.log('\n==== ' + file.split('/').pop() + ' ====');
    for (const pre of pres.slice(0, 2)) {
      console.log(pre.replace(/<[^>]+>/g, '').split('\n').slice(0, 14).join('\n'));
    }
    if (++shown >= 3) break;
  }
  if (shown === 0) console.log('报告里没找到失败详情');
  process.exit(0);
}
// `node tools/ci.mjs failed` —— 不等跑完，直接把当前所有失败 job 的错误原文抓出来
if (command === 'failed') {
  const run = await latestRun();
  const jobs = await jobsOf(run.id);
  report(run, jobs);
  const failed = jobs.filter((j) => j.conclusion && j.conclusion !== 'success');
  if (failed.length === 0) console.log('\n暂无失败 job（可能还在跑）');
  for (const job of failed) await dumpErrors(job);
  process.exit(0);
}

if (command === 'logs') {
  const jobs = await jobsOf((await latestRun()).id);
  const job = jobs.find((j) => String(j.id) === String(arg));
  if (!job) {
    console.log('找不到该 job，可选：', jobs.map((j) => `${j.name}=${j.id}`).join(' '));
  } else {
    await dumpErrors(job);
  }
} else if (command === 'watch') {
  const limitMs = (Number(arg) || 900) * 1000;
  const started = Date.now();
  let run = await latestRun();
  while (run && ['queued', 'in_progress', 'waiting', 'requested', 'pending'].includes(run.status)) {
    if (Date.now() - started > limitMs) {
      console.log('超时，最后一次状态：');
      report(run, await jobsOf(run.id));
      process.exit(2);
    }
    await new Promise((r) => setTimeout(r, 20000));
    run = await latestRun();
  }
  const jobs = await jobsOf(run.id);
  report(run, jobs);
  for (const job of jobs) {
    if (job.conclusion && job.conclusion !== 'success') await dumpErrors(job);
  }
} else {
  const run = await latestRun();
  const jobs = await jobsOf(run.id);
  report(run, jobs);
}
