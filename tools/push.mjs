#!/usr/bin/env node
/*
 * 用 GitHub Git Data API 一次提交多个文件（等价于 git commit）。
 *
 * ## 为什么需要它
 * 这台手机上没有 git（也没有 JDK/NDK/rustc/python3），只有 node 与 curl。
 * 所以"改完 → 提交 → 等 CI"这条路必须由脚本承担。
 *
 * ## 用法
 *   node tools/push.mjs "提交说明" 路径1 路径2 ...
 *   node tools/push.mjs --file 说明文件路径 路径1 路径2 ...
 *
 * 环境变量：
 *   GH_TOKEN   （必需）有 repo 权限的 token；也可以放在 ~/.ghtoken
 *   GH_OWNER   默认 Yieyuqwqs
 *   GH_REPO    默认 yieyu-music-app
 *   GH_BRANCH  默认 main
 *
 * 行为：读取工作区文件 → 每个文件建 blob → 用 base_tree 打补丁
 *       → 建 commit → 快进分支（force=false，不是快进会失败，不会覆盖别人提交）。
 */
import { existsSync, readFileSync } from 'node:fs';
import { spawn } from 'node:child_process';
import { evaluateGate } from './gate.mjs';
import { homedir } from 'node:os';

const OWNER = process.env.GH_OWNER || 'Yieyuqwqs';
const REPO = process.env.GH_REPO || 'yieyu-music-app';
const BRANCH = process.env.GH_BRANCH || 'main';
const API = 'https://api.github.com';

function token() {
  if (process.env.GH_TOKEN) return process.env.GH_TOKEN.trim();
  const path = homedir() + '/.ghtoken';
  if (existsSync(path)) return readFileSync(path, 'utf8').trim();
  throw new Error('缺少 token：请设置 GH_TOKEN 或写入 ~/.ghtoken');
}

const args = process.argv.slice(2);
let message;
const paths = [];
const deletes = [];
const rest = [];
for (let i = 0; i < args.length; i++) {
  if (args[i] === '--delete') {
    deletes.push(args[++i]);
  } else {
    rest.push(args[i]);
  }
}
if (rest[0] === '--file') {
  message = readFileSync(rest[1], 'utf8');
  for (const p of rest.slice(2)) if (!p.startsWith('--')) paths.push(p);
} else {
  message = rest[0];
  // 过滤掉标志位（--no-watch 等），它们不是文件路径
  for (const p of rest.slice(1)) if (!p.startsWith('--')) paths.push(p);
}
if (!message || (paths.length === 0 && deletes.length === 0)) {
  console.error('用法：node tools/push.mjs "提交说明" 文件1 文件2 …');
  process.exit(2);
}

const H = {
  Authorization: 'Bearer ' + token(),
  Accept: 'application/vnd.github+json',
  'Content-Type': 'application/json',
};

async function call(path, init) {
  const res = await fetch(API + path, { headers: H, ...init });
  const text = await res.text();
  if (!res.ok) throw new Error('HTTP ' + res.status + ' ' + path + '：' + text.slice(0, 300));
  return text ? JSON.parse(text) : {};
}

const t0 = Date.now();
const stage = (name) => console.log('  [' + String(Date.now() - t0).padStart(5) + 'ms] ' + name);

// ---- 开工闸门：没有 begin 凭据不许推（见 tools/gate.mjs 的原理） ----
{
  const markerPath = '.verify/begin.json';
  const marker = existsSync(markerPath) ? JSON.parse(readFileSync(markerPath, 'utf8')) : null;
  let remoteHead = '';
  try {
    remoteHead = (await call('/repos/' + OWNER + '/' + REPO + '/git/ref/heads/' + BRANCH)).object.sha;
  } catch (error) {
    console.log('PUSH 拒绝：取不到远端 HEAD（' + error.message + '）');
    process.exit(3);
  }
  const gate = evaluateGate(marker, { head: remoteHead, paths: [...paths, ...deletes] });
  if (!gate.ok) {
    console.log('PUSH 拒绝：' + gate.reason);
    console.log('  → ' + gate.hint);
    process.exit(3);
  }
}

// ---- 单文件快速路径 ----
// GitHub API 实测：首次请求 2.6s（TLS 握手），之后每次约 650ms。
// Git Data API 提交一个文件要 5 个请求（ref/commit/blob/tree/commit/patch）≈ 3.5s；
// Contents API 只要 2 个（取 sha + 写）。日常最多的是单文件推送，所以走快路。
if (paths.length === 1 && deletes.length === 0) {
  const path = paths[0];
  const content = readFileSync(path, 'utf8');
  const encoded = Buffer.from(content, 'utf8').toString('base64');

  let existingSha = null;
  try {
    const existing = await call('/repos/' + OWNER + '/' + REPO + '/contents/' + encodeURI(path) + '?ref=' + BRANCH);
    existingSha = existing.sha || null;
  } catch (error) {
    if (!String(error.message).startsWith('HTTP 404')) throw error;
  }

  const body = { message: message, content: encoded, branch: BRANCH };
  if (existingSha) body.sha = existingSha;
  const result = await call('/repos/' + OWNER + '/' + REPO + '/contents/' + encodeURI(path), {
    method: 'PUT',
    body: JSON.stringify(body),
  });
  stage('单文件快速路径完成');
  console.log('OK ' + (result.commit?.sha || '').slice(0, 7) + '（总耗时 ' + (Date.now() - t0) + 'ms）');

  if (!process.argv.includes('--no-watch')) {
    const child = spawn(
      process.execPath,
      ['tools/verify.mjs', 'ci', '600', 'fast', '--out', '.verify/report.md'],
      { detached: true, stdio: 'ignore', env: process.env },
    );
    child.unref();
    console.log('后台 watcher 已挂起 → 结论会写进 .verify/report.md');
  }
  process.exit(0);
}

const ref = await call('/repos/' + OWNER + '/' + REPO + '/git/ref/heads/' + BRANCH);
const baseCommit = ref.object.sha;
const base = await call('/repos/' + OWNER + '/' + REPO + '/git/commits/' + baseCommit);
console.log('基准提交 ' + baseCommit.slice(0, 7));

// 并发上传 blob：原来是一个一个 await，12 个文件就是 12 个网络来回。
// 并发度压到 6，避免触发二次限流。
const CONCURRENCY = 6;
const blobs = [];
async function uploadOne(path) {
  const content = readFileSync(path, 'utf8');
  const blob = await call('/repos/' + OWNER + '/' + REPO + '/git/blobs', {
    method: 'POST',
    body: JSON.stringify({
      content: Buffer.from(content, 'utf8').toString('base64'),
      encoding: 'base64',
    }),
  });
  blobs.push({ path: path, mode: '100644', type: 'blob', sha: blob.sha });
  console.log('  blob ' + path + ' ' + blob.sha.slice(0, 7));
}
for (let i = 0; i < paths.length; i += CONCURRENCY) {
  await Promise.all(paths.slice(i, i + CONCURRENCY).map(uploadOne));
}
const tree = blobs;

for (const path of deletes) {
  tree.push({ path: path, mode: '100644', type: 'blob', sha: null });
  console.log('  delete ' + path);
}

stage('blob 上传完成（' + paths.length + ' 个文件）');

const newTree = await call('/repos/' + OWNER + '/' + REPO + '/git/trees', {
  method: 'POST',
  body: JSON.stringify({ base_tree: base.tree.sha, tree: tree }),
});

const commit = await call('/repos/' + OWNER + '/' + REPO + '/git/commits', {
  method: 'POST',
  body: JSON.stringify({ message: message, tree: newTree.sha, parents: [baseCommit] }),
});

const updated = await call('/repos/' + OWNER + '/' + REPO + '/git/refs/heads/' + BRANCH, {
  method: 'PATCH',
  body: JSON.stringify({ sha: commit.sha, force: false }),
});
stage('提交与快进完成');
console.log('OK ' + updated.object.sha.slice(0, 7) + '（总耗时 ' + (Date.now() - t0) + 'ms）');

// 推完自动挂后台 watcher：跑完把结论写进 .verify/report.md
// （加 --no-watch 可关闭）
if (!process.argv.includes('--no-watch')) {
  const child = spawn(
    process.execPath,
    ['tools/verify.mjs', 'ci', '600', 'fast', '--out', '.verify/report.md'],
    { detached: true, stdio: 'ignore', env: process.env },
  );
  child.unref();
  console.log('后台 watcher 已挂起 → 结论会写进 .verify/report.md');
}
