#!/usr/bin/env node
/*
 * Markdown 表格修复器：把"被劈开的表格"接回去。
 *
 * 为什么需要：用符号锚点改表格行时，替换内容常自带换行，一行会变成两行
 * （`| \`tools/x.mjs\` |` 换行接 ` 说明 | 用法 |`）。渲染断了，源码看着"差不多"，
 * 肉眼极难发现 —— 我自己连中三次，才写这个。
 *
 * 修复两类（与 selfcheck 规则 22 的判据一一对应）：
 *   A. 续行接回上一行
 *   B. 表格中间的空行删掉
 *
 * 用法：node tools/table-fix.mjs [--write] [文件…]
 *   不带 --write 时只报告会改什么（默认只看根目录的 md）
 */
import { existsSync, readFileSync, writeFileSync } from 'node:fs';

const args = process.argv.slice(2);
const write = args.includes('--write');
const files = args.filter((a) => !a.startsWith('--'));
const targets = files.length > 0
  ? files
  : ['AGENT.md', 'HANDOFF.md', 'PLAN.md', 'CHANGELOG.md', 'CHANGES.md', 'REFERENCES.md', 'README.md']
      .filter((f) => existsSync(f));

const isRow = (s) => typeof s === 'string' && s.trimStart().startsWith('|');
let changed = 0;

for (const file of targets) {
  const lines = readFileSync(file, 'utf8').split('\n');
  const out = [];
  let touched = 0;

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const prevOut = out.length > 0 ? out[out.length - 1] : '';

    // A：续行接回上一行
    if (isRow(prevOut) && !isRow(line) && line.trim() !== '' && /^\s/.test(line)) {
      out[out.length - 1] = prevOut.replace(/\s+$/, '') + ' ' + line.trimStart();
      touched++;
      continue;
    }

    // B：表格中间的空行
    if (line.trim() === '' && isRow(prevOut)) {
      const nextRow = lines.slice(i + 1).find((s) => s.trim() !== '');
      if (isRow(nextRow)) {
        touched++;
        continue;
      }
    }

    out.push(line);
  }

  if (touched > 0) {
    changed++;
    console.log((write ? '修复 ' : '可修复 ') + file + '：' + touched + ' 处');
    if (write) writeFileSync(file, out.join('\n'));
  }
}

if (changed === 0) console.log('所有表格结构完好');
else if (!write) console.log('（加 --write 才会真的改）');
