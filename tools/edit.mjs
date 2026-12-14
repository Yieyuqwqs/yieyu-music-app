#!/usr/bin/env node
/* 零转义补丁器。 */
import { execSync } from 'node:child_process';
import { copyFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { basename, dirname, resolve } from 'node:path';

/** 备份放仓库外面。踩过的坑：一开始放在仓库内的 .verify/backups/，
 * 结果 preflight 的 find/grep 把它当成第二份源码 → "括号不平衡""重复定义""红线违规"全是假警。 */
const BACKUP_ROOT = process.env.DSH_EDIT_BACKUPS || homedir() + '/.edit-backups';


const args = process.argv.slice(2);
const patchPath = args.find((a) => !a.startsWith('--'));
const dry = args.includes('--dry');
const allowAll = args.includes('--all');
const noCheck = args.includes('--no-check');

if (!patchPath) {
  console.error('用法：node tools/edit.mjs 补丁文件.md [--dry] [--all] [--no-check]');
  process.exit(2);
}

function parse(text) {
  const ops = [];
  const lines = text.split('\n');
  let op = null;
  let mode = null;
  let buffer = [];

  const flushBuffer = () => {
    if (!op) return;
    const block = buffer.join('\n');
    if (mode === 'find') op.find = block;
    else if (mode === 'replace') op.replace = block;
    buffer = [];
  };

  for (const line of lines) {
    if (line.startsWith('### file:')) {
      flushBuffer();
      if (op) ops.push(op);
      op = { file: line.slice('### file:'.length).trim(), find: null, replace: null };
      mode = null;
      continue;
    }
    if (line.trim() === '<<< find') {
      flushBuffer();
      mode = 'find';
      continue;
    }
    if (line.trim() === '=== replace') {
      flushBuffer();
      mode = 'replace';
      continue;
    }
    if (line.trim() === '>>>') {
      flushBuffer();
      if (op) ops.push(op);
      op = null;
      mode = null;
      continue;
    }
    if (mode) buffer.push(line);
  }
  flushBuffer();
  if (op) ops.push(op);
  return ops.filter((o) => o.find !== null && o.replace !== null);
}

const ops = parse(readFileSync(patchPath, 'utf8'));
if (ops.length === 0) {
  console.error('补丁文件里没有解析出任何操作（检查 <<< find / === replace / >>> 标记）');
  process.exit(2);
}

// ---- 先全部校验，一处不对就整体不动手 ----
const problems = [];
for (const op of ops) {
  if (!existsSync(op.file)) {
    problems.push(op.file + ': 文件不存在');
    continue;
  }
  const content = readFileSync(op.file, 'utf8');
  const count = content.split(op.find).length - 1;
  if (count === 0) problems.push(op.file + ': find 内容在文件里找不到');
  else if (count > 1 && !allowAll) {
    problems.push(op.file + ': find 内容出现了 ' + count + ' 次（不唯一，加 --all 才允许全部替换）');
  }
}
if (problems.length > 0) {
  console.error('补丁校验失败，未做任何修改：');
  for (const p of problems) console.error('  ✗ ' + p);
  process.exit(1);
}

// ---- 备份 ----
const stamp = new Date().toISOString().replace(/[:.]/g, '-');
const backupDir = resolve(BACKUP_ROOT, basename(process.cwd()) + '/' + stamp);

const touched = [...new Set(ops.map((o) => o.file))];
if (!dry) {
  for (const file of touched) {
    const target = backupDir + '/' + file;
    mkdirSync(dirname(target), { recursive: true });
    copyFileSync(file, target);
  }
}

// ---- 应用 ----
for (const op of ops) {
  let content = readFileSync(op.file, 'utf8');
  content = allowAll ? content.split(op.find).join(op.replace) : content.replace(op.find, op.replace);
  if (!dry) writeFileSync(op.file, content);
  console.log((dry ? '[dry] ' : '') + '改了 ' + op.file);
}

if (dry) {
  console.log('校验通过（dry-run，没动文件）');
  process.exit(0);
}

// ---- 兜底：selfcheck 不过就回滚 ----
if (!noCheck && existsSync('scripts/selfcheck.sh')) {
  try {
    const out = execSync('sh scripts/selfcheck.sh', { encoding: 'utf8' });
    const line = out.split('\n').find((l) => l.includes('SELFCHECK')) || '';
    console.log('自检通过：' + line.trim());
  } catch (error) {
    console.error('自检不通过，自动回滚：');
    for (const file of touched) {
      copyFileSync(backupDir + '/' + file, file);
    }
    console.error((error.stdout || '').split('\n').slice(0, 8).join('\n'));
    console.error('已回滚到改动前（备份在 ' + backupDir + '）');
    process.exit(1);
  }
}

console.log('完成。备份：' + backupDir);
