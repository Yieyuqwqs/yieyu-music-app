#!/usr/bin/env node
/*
 * 一轮完整的"改完就丢进去睡一觉"：
 *
 *   提交 → 等 CI 闸门（compile + test）→ 出结论写文件 → 红了把错误原文摆出来
 *
 * 用法：
 *   node tools/ship.mjs --msg 说明.md 文件1 文件2 …      # 提交并等（默认只等闸门）
 *   node tools/ship.mjs --msg 说明.md --full 文件1 …     # 连 release / 模拟器一起等
 *   node tools/ship.mjs --msg 说明.md --delete 旧文件 文件1 …
 *
 * 结果固定写到 .verify/report.md，人只需要读这一个文件。
 *
 * 设计取舍：这里**不自动改代码**。自动修复在这个规模上只会制造更多 bug，
 * 但"提交 → 等待 → 收集失败证据"这段纯苦力活，完全交给脚本。
 */
import { execSync } from 'node:child_process';
import { readFileSync } from 'node:fs';

const args = process.argv.slice(2);
const msgIndex = args.indexOf('--msg');
if (msgIndex < 0) {
  console.error('用法：node tools/ship.mjs --msg 说明.md [--full] [--delete 路径] 文件1 文件2 …');
  process.exit(2);
}
const msgFile = args[msgIndex + 1];
const full = args.includes('--full');
const deletes = [];
const paths = [];
for (let i = 0; i < args.length; i++) {
  if (args[i] === '--msg') {
    i++;
    continue;
  }
  if (args[i] === '--delete') {
    deletes.push(args[++i]);
    continue;
  }
  if (args[i] === '--full') continue;
  paths.push(args[i]);
}
if (paths.length === 0 && deletes.length === 0) {
  console.error('没有要提交的文件');
  process.exit(2);
}

const message = readFileSync(msgFile, 'utf8');
console.log('== 1/2 提交 ==');
const deleteArgs = deletes.map((d) => '--delete ' + d).join(' ');
const pushCmd = 'node tools/push.mjs --file ' + msgFile + ' ' + paths.join(' ') + (deleteArgs ? ' ' + deleteArgs : '');
try {
  const out = execSync(pushCmd, { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 });
  console.log(out.trim().split('\n').slice(-1)[0]);
} catch (error) {
  console.error('提交失败：');
  console.error((error.stdout || '') + (error.stderr || ''));
  process.exit(1);
}

console.log('\n== 2/2 等 CI（' + (full ? '全部 job' : '闸门：compile + test') + '）==');
const limit = full ? 1200 : 480;
const verifyCmd = 'node tools/verify.mjs ci ' + limit + ' ' + (full ? '' : 'fast ') + '--out .verify/report.md';
let ok = true;
try {
  execSync(verifyCmd, { encoding: 'utf8', stdio: 'inherit', maxBuffer: 32 * 1024 * 1024 });
} catch (error) {
  ok = false;
}

console.log('\n== 结论 ==');
console.log(ok ? '✅ 绿了，可以睡了' : '❌ 红了：错误原文在 .verify/report.md');
if (!ok) {
  console.log('（人只需要读那个文件，然后改代码；再跑一次 ship 即可）');
}
process.exit(ok ? 0 : 1);
