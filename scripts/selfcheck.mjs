#!/usr/bin/env node
/*
 * 本地静态自检：专抓最近几轮真实踩过的坑（不需要 JDK / SDK / 编译器）。
 *
 * 这些检查换成编译一定也能抓到，但代价是「推 → 等 4~6 分钟 CI → 看错误」。
 * 能提前在本地用 2 秒抓住的，就不要花那 5 分钟。
 *
 * 用法：node scripts/selfcheck.mjs
 * 退出码：0 全过；1 有问题
 */
import { existsSync, readFileSync } from 'node:fs';
import { execSync } from 'node:child_process';

const problems = [];
const notes = [];

function note(message) {
  notes.push(message);
}

function problem(rule, file, line, message) {
  problems.push({ rule, file, line, message });
}

/** 列出仓库里的源码文件（用 git 不可用时退回 find） */
function listSources() {
  try {
    const out = execSync(
      "find . \\( -name '*.kt' -o -name '*.cpp' -o -name '*.c' -o -name '*.h' -o -name 'CMakeLists.txt' -o -name '*.yml' \\) -not -path './build/*' -not -path './.git/*' -not -path '*/build/*' -print",
      { encoding: 'utf8', maxBuffer: 32 * 1024 * 1024 },
    );
    return out.split('\n').filter(Boolean);
  } catch {
    return [];
  }
}

const files = listSources();
if (files.length === 0) {
  console.log('没有找到源码文件（是不是不在仓库根目录？）');
  process.exit(1);
}

// ---------------------------------------------------------------------------
// 规则 1：Kotlin 字符串模板把标识符吞掉
//   真实案例：kotlin 里写 "queue in=$byteCountB" —— $byteCountB 是一个变量名，
//   本意是 ${byteCount} + 字母 B。编译器报 Unresolved reference，白等一轮 CI。
//   启发式：$ + 标识符，且标识符末尾是大写字母（常见于 "…B / …Ms / …Pct" 这类单位拼接）
// ---------------------------------------------------------------------------
const templateRegex = /\$([A-Za-z_][A-Za-z0-9_]*)/g;
for (const file of files.filter((f) => f.endsWith('.kt'))) {
  const lines = readFileSync(file, 'utf8').split('\n');
  lines.forEach((line, index) => {
    // 跳过转义 \$ 与字符串里的 ${
    const stripped = line.replace(/\\\$/g, '').replace(/\$\{[^}]*\}/g, '');
    for (const match of stripped.matchAll(templateRegex)) {
      const name = match[1];
      if (/[A-Z]$/.test(name) && name.length > 3) {
        problem('template-identifier', file, index + 1, `可疑的字符串模板 $${name}（是不是想写 \${…} 再接字母？）`);
      }
    }
  });
}

// ---------------------------------------------------------------------------
// 规则 2：同一个包内、同签名的顶层扩展函数重复定义
//   真实案例：两个文件都定义了 JsonObject.str(key: String)，
//   编译报 Overload resolution ambiguity，一次刷出 152 条错误。
// ---------------------------------------------------------------------------
const extensionRegex = /^(?:internal |private |public )?fun\s+([A-Za-z_][\w<>,.? ]*)\.([A-Za-z_]\w*)\s*\(([^)]*)\)/;
const byPackage = new Map();
for (const file of files.filter((f) => f.endsWith('.kt'))) {
  const content = readFileSync(file, 'utf8');
  const packageMatch = content.match(/^package\s+([\w.]+)/m);
  if (!packageMatch) continue;
  const pkg = packageMatch[1];
  const lines = content.split('\n');
  lines.forEach((line, index) => {
    const m = line.match(extensionRegex);
    if (!m) return;
    const receiver = m[1].trim();
    const name = m[2];
    const params = m[3].split(',').length;
    const key = `${pkg}|${receiver}.${name}/${params}`;
    const entry = byPackage.get(key) || [];
    entry.push(`${file}:${index + 1}`);
    byPackage.set(key, entry);
  });
}
for (const [key, places] of byPackage) {
  if (places.length > 1) {
    const [pkg, signature] = key.split('|');
    problem(
      'duplicate-extension',
      places[1].split(':')[0],
      Number(places[1].split(':')[1]),
      `包 ${pkg} 内 ${signature} 被定义了 ${places.length} 次：${places.join(', ')}（会编译不过：重载歧义）`,
    );
  }
}

// ---------------------------------------------------------------------------
// 规则 3：大括号平衡（kt / c / cpp / h 都查一遍）
// ---------------------------------------------------------------------------
for (const file of files) {
  const text = readFileSync(file, 'utf8');
  let depth = 0;
  for (const ch of text) {
    if (ch === '{') depth++;
    else if (ch === '}') depth--;
    if (depth < 0) break;
  }
  if (depth !== 0) {
    problem('brace-balance', file, 0, `大括号不平衡（差 ${depth}）`);
  }
}

// ---------------------------------------------------------------------------
// 规则 4：同一个包内重复的顶层类型声明
//   真实案例：Song 的 JSON DTO 在用户库和下载记录里各写了一份（SongDto），
//   改模型时只改一处，两边就会漂移。这条规则强制"一个包里同名的顶层类型只能有一份"。
// ---------------------------------------------------------------------------
const typeRegex = /^(?:internal |private |public |abstract |sealed |data |enum )*(?:class|object|interface)\s+([A-Za-z_]\w*)/;
const typesByPackage = new Map();
for (const file of files.filter((f) => f.endsWith('.kt'))) {
  const content = readFileSync(file, 'utf8');
  const packageMatch = content.match(/^package\s+([\w.]+)/m);
  if (!packageMatch) continue;
  const pkg = packageMatch[1];
  content.split('\n').forEach((line, index) => {
    if (line.startsWith(' ') || line.startsWith('\t')) return; // 只看顶格声明
    const m = line.match(typeRegex);
    if (!m) return;
    const key = pkg + '|' + m[1];
    const entry = typesByPackage.get(key) || [];
    entry.push(file + ':' + (index + 1));
    typesByPackage.set(key, entry);
  });
}
for (const [key, places] of typesByPackage) {
  if (places.length > 1) {
    const [pkg, name] = key.split('|');
    problem(
      'duplicate-type',
      places[1].split(':')[0],
      Number(places[1].split(':')[1]),
      '包 ' + pkg + ' 内顶层类型 ' + name + ' 出现 ' + places.length + ' 次：' + places.join(', '),
    );
  }
}

// ---------------------------------------------------------------------------
// 提示：待办标记数量（不判失败，只是让我知道还剩多少烂尾）
// ---------------------------------------------------------------------------
let todoCount = 0;
for (const file of files) {
  const text = readFileSync(file, 'utf8');
  todoCount += (text.match(/\b(TODO|FIXME|XXX)\b/g) || []).length;
}
note('源码里 TODO/FIXME 共 ' + todoCount + ' 处');

// ---------------------------------------------------------------------------
// 规则 5：Kotlin 的 external fun 必须在本工程有对应 JNI 符号
//   真实风险：改了类名/包名或方法签名，Kotlin 编得过，运行时才 UnsatisfiedLinkError
//   （而这类错误恰好发生在音频线程上 —— 表现就是"没声音"）
// ---------------------------------------------------------------------------
const jniImplemented = new Set();
const cppFiles = files.filter((f) => f.endsWith('.cpp'));
for (const file of cppFiles) {
  const text = readFileSync(file, 'utf8');
  for (const match of text.matchAll(/Java_([A-Za-z0-9_]+)\b/g)) {
    jniImplemented.add(match[1]);
  }
}
for (const file of files.filter((f) => f.endsWith('.kt'))) {
  const content = readFileSync(file, 'utf8');
  const pkgMatch = content.match(/^package\s+([\w.]+)/m);
  if (!pkgMatch) continue;
  const pkgPath = pkgMatch[1].replace(/\./g, '_');
  // 找出本文件里声明的类/对象名，用于拼 JNI 名
  const classNames = [...content.matchAll(/^(?:internal |private |public )*(?:class|object)\s+([A-Za-z_]\w*)/gm)].map((m) => m[1]);
  content.split('\n').forEach((line, index) => {
    const ext = line.match(/external\s+fun\s+([A-Za-z_]\w*)\s*\(/);
    if (!ext) return;
    // 往上找最近的类/对象声明（简单启发式：文件内第一个类名）
    const owner = classNames[0];
    const symbol = owner ? `${pkgPath}_${owner}_native` : `${pkgPath}_native`;
    const exists = [...jniImplemented].some((impl) => impl.endsWith(symbol + '_' + ext[1]) || impl.includes(`_${owner}_${ext[1]}`));
    if (!exists) {
      problem(
        'rule5-jni-missing',
        file,
        index + 1,
        `external fun ${ext[1]} 在 cpp 里找不到对应 JNI 符号（运行时才会 UnsatisfiedLinkError，音频线程上就是没声音）`,
      );
    }
  });
}

// ---------------------------------------------------------------------------
// 规则 6：cpp 目录里的 .cpp 必须被 CMakeLists 收录
//   真实风险：新写了源文件忘了加进 CMake —— 编译能过，但那个函数根本没编进去
// ---------------------------------------------------------------------------
const cmakePath = files.find((f) => f.endsWith('cpp/CMakeLists.txt'));
if (cmakePath) {
  const cmake = readFileSync(cmakePath, 'utf8');
  for (const file of cppFiles) {
    if (!file.includes('/cpp/')) continue;
    const base = file.split('/').pop();
    if (!cmake.includes(base)) {
      problem('rule6-cmake-missing', file, 0, `没有加进 CMakeLists.txt，这个文件不会被编译`);
    }
  }
}

// ---------------------------------------------------------------------------
// 规则 7：工作流里引用的脚本必须存在
// ---------------------------------------------------------------------------
const workflow = files.find((f) => f.endsWith('.github/workflows/android.yml'));
if (workflow) {
  const text = readFileSync(workflow, 'utf8');
  for (const match of text.matchAll(/sh (scripts\/[\w.-]+\.sh)/g)) {
    // 直接查文件系统：源码清单里只有 .kt/.c/.cpp/.h/CMakeLists/.yml，拿它判断 .sh 会永远误报
    if (!existsSync(match[1])) {
      problem('rule7-workflow-script', workflow, 0, `引用了不存在的脚本 ${match[1]}`);
    }
  }
}

// ---------------------------------------------------------------------------
// 输出
// ---------------------------------------------------------------------------
if (problems.length === 0) {
  console.log(`SELFCHECK PASS  （${files.length} 个源文件）`);
} else {
  console.log(`SELFCHECK FAIL  ${problems.length} 个问题：`);
  for (const p of problems) {
    const where = p.line ? `${p.file}:${p.line}` : p.file;
    console.log(`  [${p.rule}] ${where}  ${p.message}`);
  }
}
if (notes.length > 0) {
  console.log(`\n提示（${notes.length} 条，仅供参考）：`);
  for (const n of notes.slice(0, 10)) console.log('  - ' + n);
}
process.exit(problems.length === 0 ? 0 : 1);
