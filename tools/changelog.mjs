#!/usr/bin/env node
/*
 * 从提交历史生成 CHANGELOG.md（自动块，勿手改）。
 *
 * 为什么需要：CHANGES.md 是 P0 时代手工写的改动清单，属于历史文档；
 * 而"最近改了什么"这类信息每天在变，手写必然漂移。
 *
 * 用法：
 *   node tools/changelog.mjs                 # 取最近 80 条，重写自动块
 *   node tools/changelog.mjs --limit 200     # 取更多
 *   node tools/changelog.mjs --dry           # 只打印，不写文件
 *
 * 约定：提交信息用 `类型(范围): 说明` 的写法（本项目一直这么写）。
 * 生成的内容放在 <!-- auto:begin --> 与 <!-- auto:end --> 之间，
 * 其余部分（手写的说明）原样保留。
 */
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';

const OWNER = process.env.GH_OWNER || 'Yieyuqwqs';
const REPO = process.env.GH_REPO || 'yieyu-music-app';
const args = process.argv.slice(2);
const dry = args.includes('--dry');
const limitIndex = args.indexOf('--limit');
const limit = limitIndex >= 0 ? Number(args[limitIndex + 1]) : 80;

function token() {
  if (process.env.GH_TOKEN) return process.env.GH_TOKEN.trim();
  const path = homedir() + '/.ghtoken';
  if (existsSync(path)) return readFileSync(path, 'utf8').trim();
  throw new Error('缺少 token：设置 GH_TOKEN 或写入 ~/.ghtoken');
}

const SECTIONS = [
  ['feat', '新功能'],
  ['fix', '修复'],
  ['perf', '性能'],
  ['refactor', '重构'],
  ['test', '测试'],
  ['docs', '文档与工具'],
  ['chore', '杂项'],
  ['other', '其他'],
];

function typeOf(message) {
  const first = message.split('\n')[0];
  const match = first.match(/^(\w+)(\([^)]*\))?!?:/);
  if (!match) return 'other';
  const type = match[1].toLowerCase();
  return SECTIONS.some(([key]) => key === type) ? type : 'other';
}

function scopeOf(message) {
  const match = message.split('\n')[0].match(/^\w+\(([^)]*)\)/);
  return match ? match[1] : '';
}

function subjectOf(message) {
  const first = message.split('\n')[0];
  return first.replace(/^\w+(\([^)]*\))?!?:\s*/, '');
}

const headers = {
  Authorization: 'Bearer ' + token(),
  Accept: 'application/vnd.github+json',
};

async function fetchCommits() {
  const out = [];
  let page = 1;
  while (out.length < limit && page <= 5) {
    const res = await fetch(
      'https://api.github.com/repos/' + OWNER + '/' + REPO + '/commits?per_page=100&page=' + page,
      { headers },
    );
    if (!res.ok) throw new Error('HTTP ' + res.status + ' 取提交失败');
    const batch = await res.json();
    if (batch.length === 0) break;
    out.push(...batch.map((c) => ({ sha: c.sha, message: c.commit.message, date: c.commit.author.date })));
    page++;
  }
  return out.slice(0, limit);
}

const commits = await fetchCommits();
if (commits.length === 0) {
  console.error('没有取到提交');
  process.exit(1);
}

// 按日期分组（同一提交日归一段），段内再按类型分组
const byDate = new Map();
for (const commit of commits) {
  const day = (commit.date || '').slice(0, 10);
  if (!byDate.has(day)) byDate.set(day, []);
  byDate.get(day).push(commit);
}

const lines = [];
lines.push('> 本段由 `tools/changelog.mjs` 自动生成，**不要手改**（会被下次覆盖）。');
lines.push('> 手写的改动说明请继续写在 `CHANGES.md`。');
lines.push('');

for (const [day, dayCommits] of byDate) {
  lines.push('## ' + day);
  lines.push('');
  for (const [type, title] of SECTIONS) {
    const group = dayCommits.filter((c) => typeOf(c.message) === type);
    if (group.length === 0) continue;
    lines.push('**' + title + '**');
    for (const commit of group) {
      const scope = scopeOf(commit.message);
      const subject = subjectOf(commit.message);
      const short = commit.sha.slice(0, 7);
      lines.push('- ' + (scope ? '`' + scope + '` ' : '') + subject + '（`' + short + '`）');
    }
    lines.push('');
  }
}

const auto = lines.join('\n');
const begin = '<!-- auto:begin -->';
const end = '<!-- auto:end -->';

let file = existsSync('CHANGELOG.md') ? readFileSync('CHANGELOG.md', 'utf8') : '';
if (!file.includes(begin)) {
  file = '# 变更日志\n\n' + begin + '\n' + end + '\n';
}
const before = file.slice(0, file.indexOf(begin) + begin.length);
const after = file.slice(file.indexOf(end));
const next = before + '\n\n' + auto + '\n' + after;

if (dry) {
  console.log(next);
  process.exit(0);
}
writeFileSync('CHANGELOG.md', next);
console.log('CHANGELOG.md 已更新：' + commits.length + ' 条提交，' + byDate.size + ' 个日期段');
