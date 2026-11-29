#!/usr/bin/env node
/*
 * 根因审计工具（P5）
 *
 * 回答一个问题：**这套代码里哪些结构，会在加新模块时互相打架？**
 * 输出按根因分组，每条给位置与建议。默认只报告（exit 0），--strict 才失败。
 *
 * 用法：
 *   node tools/audit.mjs
 *   node tools/audit.mjs --strict
 *   node tools/audit.mjs --json
 */
import { readFileSync } from 'node:fs';
import { execSync } from 'node:child_process';

const CODE_EXT = /\.(kt|kts|cpp|h|c)$/;
const SCRIPT_EXT = /\.(mjs|sh)$/;

/* Gradle 构建脚本里的 ":core:domain" 是模块名，不是业务概念 */
const BUILD_FILES = /(^|\/)(build\.gradle\.kts|settings\.gradle\.kts)$|(^|\/)gradle\//;
/* 这些字符串是代码片段，不是"同一个概念被写了两遍" */
const CODE_WORDS = /^(else|null|true|false|break|continue|return|when|if|fun|val|var|int|long|float|double|void|class|object)$/;

function listFiles() {
  try {
    const out = execSync(
      "find . \\( -name '*.kt' -o -name '*.kts' -o -name '*.cpp' -o -name '*.h' -o -name '*.c' -o -name '*.mjs' -o -name '*.sh' \\) -not -path './build/*' -not -path './.git/*' -not -path '*/build/*' -not -path './.steamaudio/*' -print",
      { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 },
    );
    return out.split('\n').filter(Boolean);
  } catch {
    return [];
  }
}

function moduleOf(path) {
  const parts = path.replace(/^\.\//, '').split('/');
  return parts.length >= 2 ? parts.slice(0, 2).join('/') : parts[0];
}

/** 去注释（保留字符串），避免注释里的词被当代码 */
function stripComments(text) {
  return text
    .replace(/\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, ' '))
    .replace(/(^|[^:])\/\/[^\n]*/g, (m, p1) => p1 + ' '.repeat(m.length - p1.length));
}

const files = listFiles();
const code = files.filter((f) => CODE_EXT.test(f));
const scripts = files.filter((f) => SCRIPT_EXT.test(f));
const contents = new Map();
for (const f of files) contents.set(f, readFileSync(f, 'utf8'));

const findings = {
  duplicatedConcept: [],
  branchPileUp: [],
  stringPatch: [],
  todoMarks: [],
};

// ① 同一概念多处定义 ——————————————————————————

const literalOwners = new Map();
for (const file of code) {
  if (BUILD_FILES.test(file)) continue;
  const text = stripComments(contents.get(file));
  for (const m of text.matchAll(/"([^"\\\n]{6,60})"/g)) {
    const literal = m[1];
    if (/^https?:|^androidx\.|^com\.|^kotlin\.|^java\.|%[sd]|^\s*$/.test(literal)) continue;
    if (CODE_WORDS.test(literal.trim())) continue;
    if (/^:/.test(literal)) continue;
    if (/[${}]/.test(literal)) continue;
    if (!/[\u4e00-\u9fa5A-Za-z]/.test(literal)) continue;
    const entry = literalOwners.get(literal) || new Set();
    entry.add(moduleOf(file));
    literalOwners.set(literal, entry);
  }
}
for (const [literal, modules] of literalOwners) {
  if (modules.size < 2) continue;
  findings.duplicatedConcept.push({
    what: '字符串「' + literal + '」',
    modules: [...modules],
    advice: '若它代表协议/键名/提示语，抽成常量放到下层模块，避免两处各改一半',
  });
}

const funOwners = new Map();
for (const file of code.filter((f) => f.endsWith('.kt'))) {
  const text = stripComments(contents.get(file));
  for (const m of text.matchAll(/^(?:internal |private |public |suspend |inline )*fun\s+(?:<[^>]+>\s*)?([a-zA-Z_]\w{7,})\s*\(/gm)) {
    const entry = funOwners.get(m[1]) || new Set();
    entry.add(moduleOf(file));
    funOwners.set(m[1], entry);
  }
}
for (const [name, modules] of funOwners) {
  if (modules.size < 2) continue;
  findings.duplicatedConcept.push({
    what: '函数 ' + name + '()',
    modules: [...modules],
    advice: '确认是否同一职责的两份实现；若是，收敛成一份并加测试锁住',
  });
}

// ② 特判堆积 ——————————————————————————

const BRANCH_PATTERNS = [
  /when\s*\(\s*(?:platform|source|kind|quality|pt|type)\s*\)/g,
  /if\s*\(\s*(?:platform|source|kind)\s*(?:==|!=)/g,
  /(?:platform|source)\s*(?:==|!=)\s*(?:MusicPlatform|SourceKind)\./g,
];
for (const file of code.filter((f) => f.endsWith('.kt'))) {
  const text = stripComments(contents.get(file));
  let count = 0;
  for (const pattern of BRANCH_PATTERNS) count += (text.match(pattern) || []).length;
  if (count >= 6) {
    findings.branchPileUp.push({
      file,
      count,
      advice: '按平台/来源的分支已很多：抽成策略表（map/registry），比继续加 if 安全',
    });
  }
}

// ③ 字符串补丁痕迹 ——————————————————————————

/* 分析工具自身会提到 replace/源码扩展名，不是补丁 */
const ANALYSIS_TOOLS = /(^|\/)(selfcheck\.mjs|audit\.mjs|ci\.mjs)$/;
for (const file of scripts) {
  if (ANALYSIS_TOOLS.test(file)) continue;
  const lines = contents.get(file).split('\n');
  lines.forEach((line, index) => {
    const touchesSource = /\.(kt|kts|cpp|h|c)\b/.test(line) || /src\/main/.test(line);
    const rewrites = /\breplace\s*\(|sed\s+-i|>\s*[^|]*\.(kt|kts|cpp|h)\b/.test(line);
    if (touchesSource && rewrites) {
      findings.stringPatch.push({
        file,
        line: index + 1,
        advice: '用字符串替换改源码：源码结构一变补丁就静默失效；应做结构性改动',
      });
    }
  });
}

// ④ 待办标记 ——————————————————————————

const TODO_PATTERN = /\b(TODO|FIXME|HACK|XXX)\b/;
for (const file of files) {
  if (ANALYSIS_TOOLS.test(file) || /(^|\/)tools\//.test(file)) continue; // 工具自身源码里就有这些词
  const lines = contents.get(file).split('\n');
  lines.forEach((line, index) => {
    if (TODO_PATTERN.test(line)) {
      findings.todoMarks.push({ file, line: index + 1, text: line.trim().slice(0, 90) });
    }
  });
}

// 输出 ——————————————————————————

if (process.argv.includes('--json')) {
  console.log(JSON.stringify(findings, null, 2));
  process.exit(0);
}

const total =
  findings.duplicatedConcept.length +
  findings.branchPileUp.length +
  findings.stringPatch.length +
  findings.todoMarks.length;

console.log('==== 根因审计 ====');
console.log('代码 ' + code.length + ' 个文件 / 脚本 ' + scripts.length + ' 个');
console.log('');
console.log('① 同一概念多处定义：' + findings.duplicatedConcept.length);
for (const item of findings.duplicatedConcept.slice(0, 12)) {
  console.log('   - ' + item.what + '  →  ' + item.modules.join(', '));
  console.log('     ' + item.advice);
}
if (findings.duplicatedConcept.length > 12) {
  console.log('   …还有 ' + (findings.duplicatedConcept.length - 12) + ' 条');
}
console.log('');
console.log('② 特判堆积（单文件 ≥6 个平台分支）：' + findings.branchPileUp.length);
for (const item of findings.branchPileUp) {
  console.log('   - ' + item.file + '  ' + item.count + ' 处');
  console.log('     ' + item.advice);
}
console.log('');
console.log('③ 字符串补丁痕迹：' + findings.stringPatch.length);
for (const item of findings.stringPatch.slice(0, 8)) {
  console.log('   - ' + item.file + ':' + item.line);
}
console.log('');
console.log('④ 待办标记：' + findings.todoMarks.length);
for (const item of findings.todoMarks.slice(0, 8)) {
  console.log('   - ' + item.file + ':' + item.line + '  ' + item.text);
}
console.log('');
console.log('合计 ' + total + ' 条。按根因处理，不要逐条打补丁。');

if (process.argv.includes('--strict') && total > 0) process.exit(1);
