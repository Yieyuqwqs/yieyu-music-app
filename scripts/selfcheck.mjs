#!/usr/bin/env node
/*
 * 本地静态自检 v2：词法级扫描 + 跨文件符号表 + 每条规则的自我测试。
 *
 * ## 为什么是"词法级"而不是正则扫原文
 * 正则扫原文最典型的漏/误报来源是**字符串和注释里的内容被当成代码**：
 *  - 我在测试里写了一句 JSON "{不是json" 就让 preflight 的括号统计误报（少一个右括号）
 *  - 字符串里出现 $countB 是 bug，但注释里写 "$countB" 不是
 * 所以先把源码"脱敏"：字符串、字符字面量、行/块注释、模板里的 ${...} 内容全部替换成空格，
 * 长度保持不变（行列号不变），结构类规则全部跑在脱敏文本上。
 *
 * ## 规则怎么保证不漏
 * 每条规则都配一个自测用例：注入一份"应该有病"的样本，断言规则必须报出来；
 * 再注入一份"不该有病"的样本，断言不报。用 --selftest 跑，CI 每次都会跑。
 * 一个永远不响的检查比没有检查更危险——它会让人以为已经查过了。
 *
 *
 * ## 硬规矩（别人接手也照这个做）
 * 每修好一个 bug，**必须**在这里加一条规则或一个自测用例。
 * 理由很朴素：这类错误都不是"想不明白"，而是"记不住"。
 * 加规则的成本是 20 行，重新踩一次的成本是一轮 CI（5 分钟）+ 一次误判。
 * 已经有规则的，就先想能不能把现有规则扩到覆盖它，避免规则数量膨胀。
 * 用法：
 *   node scripts/selfcheck.mjs           # 扫本仓库
 *   node scripts/selfcheck.mjs --selftest # 只跑规则自测
 *   node scripts/selfcheck.mjs --verbose  # 打印跳过的规则
 */
import { closeSync, existsSync, openSync, readdirSync, readFileSync, readSync } from 'node:fs';
import fs from 'node:fs';

import { execSync } from 'node:child_process';

// ---------------------------------------------------------------------------
// 词法脱敏
// ---------------------------------------------------------------------------

/**
 * 把字符串/字符/注释的内容替换成空格（保持长度与换行），
 * 这样 `"$countB"` 这种字符串内容不会被结构规则看到，而行列号不变。
 */
export function maskSource(text) {
  const out = text.split('');
  const n = text.length;
  let i = 0;
  const blank = (from, to) => {
    for (let k = from; k < to && k < n; k++) {
      if (out[k] !== '\n') out[k] = ' ';
    }
  };
  while (i < n) {
    const c = text[i];
    const next = text[i + 1];
    // 行注释
    if (c === '/' && next === '/') {
      const end = text.indexOf('\n', i);
      const stop = end === -1 ? n : end;
      blank(i, stop);
      i = stop;
      continue;
    }
    // 块注释（Kotlin 支持嵌套）
    if (c === '/' && next === '*') {
      let depth = 1;
      let j = i + 2;
      while (j < n && depth > 0) {
        if (text[j] === '/' && text[j + 1] === '*') {
          depth++;
          j += 2;
        } else if (text[j] === '*' && text[j + 1] === '/') {
          depth--;
          j += 2;
        } else {
          j++;
        }
      }
      blank(i, j);
      i = j;
      continue;
    }
    // 三引号原始字符串
    if (c === '"' && text.startsWith('"""', i)) {
      const end = text.indexOf('"""', i + 3);
      const stop = end === -1 ? n : end + 3;
      blank(i, stop);
      i = stop;
      continue;
    }
    // 普通字符串（含 ${...} 里其实是代码，但为了不漏掉字符串边界，这里整体屏蔽；
    // 模板表达式的检查由规则 1 单独在原文上做）
    if (c === '"') {
      let j = i + 1;
      while (j < n) {
        if (text[j] === '\\') {
          j += 2;
          continue;
        }
        if (text[j] === '"') {
          j++;
          break;
        }
        if (text[j] === '\n') break; // 未闭合，别把整份文件吞掉
        j++;
      }
      blank(i, j);
      i = j;
      continue;
    }
    // 字符字面量
    if (c === "'") {
      let j = i + 1;
      while (j < n) {
        if (text[j] === '\\') {
          j += 2;
          continue;
        }
        if (text[j] === "'") {
          j++;
          break;
        }
        if (text[j] === '\n') break;
        j++;
      }
      blank(i, j);
      i = j;
      continue;
    }
    i++;
  }
  return out.join('');
}

/** 只脱敏注释、保留字符串：规则 1 要看字符串内容，但不能被注释误伤 */
export function maskComments(text) {
  const out = text.split('');
  const n = text.length;
  let i = 0;
  while (i < n) {
    if (text[i] === '/' && text[i + 1] === '/') {
      let j = i;
      while (j < n && text[j] !== '\n') j++;
      for (let k = i; k < j; k++) out[k] = ' ';
      i = j;
      continue;
    }
    if (text[i] === '/' && text[i + 1] === '*') {
      let depth = 1;
      let j = i + 2;
      while (j < n && depth > 0) {
        if (text[j] === '/' && text[j + 1] === '*') { depth++; j += 2; }
        else if (text[j] === '*' && text[j + 1] === '/') { depth--; j += 2; }
        else j++;
      }
      for (let k = i; k < j && k < n; k++) if (out[k] !== '\n') out[k] = ' ';
      i = j;
      continue;
    }
    if (text[i] === '"') {
      let j = i + 1;
      while (j < n) {
        if (text[j] === '\\') { j += 2; continue; }
        if (text[j] === '"') { j++; break; }
        if (text[j] === '\n') break;
        j++;
      }
      i = j;
      continue;
    }
    i++;
  }
  return out.join('');
}

/** 逐行包成 {line, text}，方便报行列号 */
function linesOf(text) {
  return text.split('\n');
}

// ---------------------------------------------------------------------------
// 规则实现（都是纯函数：喂文本，返回问题数组）——这样才测得到
// ---------------------------------------------------------------------------

/** 规则 1：Kotlin 字符串模板把标识符吞掉（"$countB" 想写 "${count}B"） */
export function checkTemplateIdentifier(path, original) {
  const problems = [];
  linesOf(maskComments(original)).forEach((raw, index) => {
    // 去掉转义 \$ 与完整的 ${...}
    const line = raw.replace(/\\\$/g, ' ');
    for (const match of line.matchAll(/\$([A-Za-z_][A-Za-z0-9_]*)/g)) {
      const name = match[1];
      // 全大写蛇形是常量名（$MAX_RAW_CHARS / $BASE / $QQ_PAGE_SIZE），
      // 不是"$count 后面吞了个单位字母 B"；要抓的是 camelCase 以大写结尾。
      if (/^[A-Z][A-Z0-9_]*$/.test(name)) continue;
      if (/[A-Z]$/.test(name) && name.length > 3) {
        problems.push({
          rule: 'template-identifier',
          file: path,
          line: index + 1,
          message: `可疑模板变量 $${name}（是不是想写 \${…} 再接单位字母？）`,
        });
      }
    }
  });
  return problems;
}

/** 规则 2：同一包内同签名顶层扩展函数重复定义 → 重载歧义 */
export function checkDuplicateExtensions(files) {
  const problems = [];
  const seen = new Map();
  for (const file of files) {
    const masked = file.masked;
    for (const match of masked.matchAll(
      /^(?:internal |private |public )?fun\s+([A-Za-z_][\w<>,.? ]*?)\.([A-Za-z_]\w*)\s*\(([^)]*)\)/gm,
    )) {
      const receiver = match[1].trim();
      const name = match[2];
      const arity = match[3].trim() === '' ? 0 : match[3].split(',').length;
      const key = `${file.pkg}|${receiver}.${name}/${arity}`;
      const entry = seen.get(key) || [];
      entry.push(file.path);
      seen.set(key, entry);
    }
  }
  for (const [key, places] of seen) {
    if (places.length > 1) {
      problems.push({
        rule: 'duplicate-extension',
        file: places[1],
        line: 0,
        message: `${key} 被定义了 ${places.length} 次（${places.join(', ')}）→ 编译期重载歧义`,
      });
    }
  }
  return problems;
}

/** 规则 3：同一包内重复的顶层类型声明 */
export function checkDuplicateTypes(files) {
  const problems = [];
  const seen = new Map();
  for (const file of files) {
    linesOf(file.masked).forEach((line, index) => {
      if (/^\s/.test(line)) return; // 只看顶格声明
      const match = line.match(
        /^(?:internal |private |public |abstract |sealed |data |enum |open |annotation )*(?:class|object|interface)\s+([A-Za-z_]\w*)/,
      );
      if (!match) return;
      const key = `${file.pkg}|${match[1]}`;
      const entry = seen.get(key) || [];
      entry.push({ file: file.path, line: index + 1 });
      seen.set(key, entry);
    });
  }
  for (const [key, places] of seen) {
    if (places.length > 1) {
      problems.push({
        rule: 'duplicate-type',
        file: places[1].file,
        line: places[1].line,
        message: `${key} 出现 ${places.length} 次（${places.map((p) => p.file).join(', ')}）`,
      });
    }
  }
  return problems;
}

/** 规则 4：括号平衡（在脱敏文本上查，字符串里的花括号不再误报） */
export function checkBraceBalance(path, masked) {
  let depth = 0;
  let minDepth = 0;
  for (const ch of masked) {
    if (ch === '{') depth++;
    else if (ch === '}') {
      depth--;
      if (depth < minDepth) minDepth = depth;
    }
  }
  if (depth !== 0 || minDepth < 0) {
    return [{ rule: 'brace-balance', file: path, line: 0, message: `大括号不平衡（净差 ${depth}）` }];
  }
  return [];
}

/**
 * 规则 5：非 suspend 函数里调用 suspend 函数。
 * 真实案例：detailCached() 少写 suspend，里面调了 suspend 的 netease.playlistDetail()。
 *
 * 关键难点：`viewModelScope.launch { … }` 这种协程构建器的 lambda **本身就是 suspend 上下文**，
 * 里面的 suspend 调用完全合法。所以扫描函数体时必须知道"是不是在协程 lambda 里"。
 * 第一版没做这个判断，一次扫出 116 条误报 —— 噪声会让人直接忽略所有报错。
 */
export function checkMissingSuspend(files) {
  const problems = [];
  const suspendNames = new Set();
  for (const file of files) {
    for (const m of file.masked.matchAll(/\bsuspend\s+fun\s+(?:<[^>]+>\s*)?([A-Za-z_]\w*)\s*\(/g)) {
      suspendNames.add(m[1]);
    }
  }
  if (suspendNames.size === 0) return problems;

  // 这些构建器的 lambda 体是 suspend 上下文，里面的调用不算错
  const coroutineBuilder = /\b(launch|async|withContext|runBlocking|coroutineScope|supervisorScope|flow|flowOf|produce|actor|awaitAll)\s*[({]/;
  const declaration = /\bfun\s+(?:<[^>]+>\s*)?([A-Za-z_]\w*)\s*\(/g;

  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const text = file.masked;

    for (const match of text.matchAll(declaration)) {
      // 声明本身前后 60 字符里有 suspend → 自己就是 suspend 函数
      const around = text.slice(Math.max(0, match.index - 60), match.index + 10);
      if (/\bsuspend\b/.test(around)) continue;

      const name = match[1];
      // 参数表
      let i = match.index + match[0].length - 1;
      let depth = 0;
      for (; i < text.length; i++) {
        if (text[i] === '(') depth++;
        else if (text[i] === ')') {
          depth--;
          if (depth === 0) break;
        }
      }
      // 找函数体起点
      let bodyStart = i + 1;
      while (bodyStart < text.length && /[\s:\w<>,.?']/.test(text[bodyStart])) bodyStart++;
      if (text[bodyStart] !== '{' && text[bodyStart] !== '=') continue;

      // 扫函数体，同时记录"协程 lambda 深度"
      let braceDepth = 0;
      let coroutineDepth = 0;
      let bodyEnd = text.length;
      let j = bodyStart;
      if (text[bodyStart] === '=') {
        const end = text.indexOf('\n', bodyStart);
        bodyEnd = end === -1 ? text.length : end;
      } else {
        let d = 0;
        for (; j < text.length; j++) {
          if (text[j] === '{') d++;
          else if (text[j] === '}') {
            d--;
            if (d === 0) {
              bodyEnd = j + 1;
              break;
            }
          }
        }
      }

      const body = text.slice(bodyStart, bodyEnd);
      // 逐字符扫描，跟踪协程构建器打开的块
      const stack = [];
      let pendingBuilder = false;
      for (let k = 0; k < body.length; k++) {
        const slice = body.slice(Math.max(0, k - 40), k + 1);
        if (coroutineBuilder.test(slice) && /\{[^}]*$/.test(slice)) pendingBuilder = true;
        const ch = body[k];
        if (ch === '{') {
          stack.push(pendingBuilder ? 'coroutine' : 'plain');
          pendingBuilder = false;
          braceDepth++;
        } else if (ch === '}') {
          stack.pop();
          braceDepth--;
        } else if (ch === '.') {
          const call = body.slice(k).match(/^\.\s*([A-Za-z_]\w*)\s*\(/);
          if (!call) continue;
          const callee = call[1];
          if (callee === name || !suspendNames.has(callee)) continue;
          if (stack.includes('coroutine')) continue; // 在协程 lambda 里，合法
          const lineNumber = text.slice(0, match.index).split('\n').length;
          problems.push({
            rule: 'missing-suspend',
            file: file.path,
            line: lineNumber,
            message: '非 suspend 的 ' + name + '() 里直接调用了 suspend 的 ' + callee + '()（协程构建器外）',
          });
          break;
        }
      }
      void braceDepth;
    }
  }
  return problems;
}

/**
 * 规则 6：public 声明暴露 internal 类型（Kotlin 编译期报 "public exposes internal type"）
 *
 * 只抓真 public 暴露，所以必须认可见性与作用域（以前逐行扫，误报了三类）：
 *  - private object 里的 public 成员（NativeGuard 的 NativeReaper.register）——
 *    有效可见性是 private；
 *  - private fun 本身的参数（BackupCodec.checksumOf）；
 *  - internal data class 的多行构造参数（BackupFileDto.payload）——
 *    参数行本身没有 internal 字样，可见性在声明头那一行。
 * 因此扫描时维护花括号作用域栈与括号（声明头）栈，每层记它的可见性；
 * 任一层是 private/internal，里面的类型使用就不算暴露。
 * 注意 public 构造器的 private val 参数仍算暴露（构造器本身是 public，
 * 调用方得先拿到 internal 类型才能构造），不能因为参数带 private 就放行。
 */
export function checkInternalExposure(files) {
  const problems = [];
  const internalTypes = new Set();
  for (const file of files) {
    for (const m of file.masked.matchAll(
      /internal\s+(?:data\s+|abstract\s+|sealed\s+|enum\s+|value\s+|annotation\s+)*(?:class|object|interface)\s+([A-Za-z_]\w*)/g,
    )) {
      internalTypes.add(m[1]);
    }
  }
  if (internalTypes.size === 0) return problems;

  // 行首声明的可见性：跳过注解后看修饰符串里有没有 private/internal
  const headVisibility = (line) => {
    const head = line.replace(/^\s*(?:@[\w.]+(?:\([^)]*\))?\s*)*/, '');
    const mods = head.match(
      /^(?:(?:public|private|internal|protected|abstract|sealed|data|enum|open|final|override|suspend|inline|operator|infix|tailrec|const|lateinit|companion|value|annotation|expect|actual)\s+)+/,
    );
    if (!mods) return null;
    if (/\bprivate\b/.test(mods[0])) return 'private';
    if (/\binternal\b/.test(mods[0])) return 'internal';
    return null;
  };
  // 行中间的 private/internal 声明（private constructor、单行类体里的 private fun）。
  // 不含 val/var：构造参数的 private val 不能放行（见上）。
  const midVisibility = (textBefore) => {
    const m = textBefore.match(
      /\b(private|internal)\s+(?:suspend\s+|inline\s+|data\s+|abstract\s+|sealed\s+|enum\s+|value\s+)*(?:fun|class|object|interface|constructor)\b/,
    );
    return m ? m[1] : null;
  };

  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const braceStack = []; // 每层 { 的可见性（null = public/普通块）
    const parenStack = []; // 每层 ( 的可见性（声明头参数表继承声明的可见性）
    let pendingVis = null; // class/object/interface 声明头已出现、类体 { 还没到
    let pendingAge = 0;
    linesOf(file.masked).forEach((line, index) => {
      // 新声明开始（且不在上一声明的参数表里）→ 上一声明的 pending 作废，
      // 否则 internal class Foo（无类体）会把下一行 public 声明也罩住。
      if (
        pendingVis &&
        parenStack.length === 0 &&
        /^\s*(?:@[\w.]+(?:\([^)]*\))?\s*)*(?:(?:public|private|internal|protected|abstract|sealed|data|enum|open|final|override|suspend|inline|const|lateinit|companion)\s+)*(?:class|object|interface|fun|val|var)\b/.test(
          line,
        )
      ) {
        pendingVis = null;
        pendingAge = 0;
      }
      const headVis = headVisibility(line);
      const matches = [...line.matchAll(/:\s*([A-Z]\w*)\s*[,)]/g)].filter((m) =>
        internalTypes.has(m[1]),
      );
      let mi = 0;
      const checkMatch = (m) => {
        const vis =
          headVis ||
          midVisibility(line.slice(0, m.index)) ||
          pendingVis ||
          braceStack.find((v) => v) ||
          parenStack.find((v) => v);
        if (vis) return; // private/internal 声明或作用域内，不是 public 暴露
        problems.push({
          rule: 'internal-exposure',
          file: file.path,
          line: index + 1,
          message: `public 声明里用了 internal 类型 ${m[1]}（编译期会报 public exposes internal type）`,
        });
      };
      for (let i = 0; i < line.length; i++) {
        while (mi < matches.length && matches[mi].index === i) checkMatch(matches[mi++]);
        const ch = line[i];
        if (ch === '(') {
          parenStack.push(
            headVis || midVisibility(line.slice(0, i)) || pendingVis || parenStack[parenStack.length - 1] || null,
          );
        } else if (ch === ')') {
          parenStack.pop();
        } else if (ch === '{') {
          braceStack.push(headVis || midVisibility(line.slice(0, i)) || pendingVis || null);
          // 类体 { 消费掉 pending；参数表里的 lambda { 不算（parenStack 非空）
          if (parenStack.length === 0) {
            pendingVis = null;
            pendingAge = 0;
          }
        } else if (ch === '}') {
          braceStack.pop();
        }
      }
      while (mi < matches.length) checkMatch(matches[mi++]);

      // 声明头跨行：class/object/interface 的可见性先记下，等类体 { 或参数表结束
      if (headVis && /\b(?:class|object|interface)\b/.test(line) && !line.includes('{')) {
        pendingVis = headVis;
        pendingAge = 0;
      } else if (pendingVis && parenStack.length === 0) {
        // 参数表已闭合且本行没有类体 {（上面已消费的话 pendingVis 为 null）：
        // 说明没有类体，别让 pending 泄漏到下一个声明的作用域上。
        // 无参数表的声明头（internal class Foo : Bar 续行）多宽限一行。
        if (line.includes(')') || ++pendingAge > 1) {
          pendingVis = null;
          pendingAge = 0;
        }
      }
    });
  }
  return problems;
}

/** 规则 7：import com.yieyu.* 的符号必须真的存在 */
export function checkUnresolvedImports(files) {
  const problems = [];
  const declared = new Map(); // pkg|name -> path
  for (const file of files) {
    if (!file.path.endsWith('.kt') || !file.pkg) continue;
    const add = (name) => declared.set(`${file.pkg}|${name}`, file.path);
    for (const m of file.masked.matchAll(
      /^(?:internal |private |public |abstract |sealed |data |enum |open |annotation )*(?:class|object|interface|typealias)\s+([A-Za-z_]\w*)/gm,
    )) {
      add(m[1]);
    }
    // 顶层函数（含 @Composable / suspend / extension）：AppBackground、toDomain 这类都在这
    for (const m of file.masked.matchAll(
      /^(?:@\w+(?:\([^)]*\))?\s*)*(?:internal |private |public |inline |operator |suspend |tailrec |override )*fun\s+(?:<[^>]+>\s*)?[\w.<>?, ]*?([A-Za-z_]\w*)\s*\(/gm,
    )) {
      add(m[1]);
    }
    // 顶层常量/属性
    for (const m of file.masked.matchAll(
      /^(?:internal |private |public |const )*(?:val|var)\s+([A-Za-z_]\w*)/gm,
    )) {
      add(m[1]);
    }
  }
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    for (const m of file.masked.matchAll(/^import\s+(com\.yieyu\.[\w.]+)\.([A-Za-z_]\w*)\s*$/gm)) {
      const typeName = m[2];
      // 只审"类型"导入：函数/扩展函数导入（toDomain、safeResult…）没法用这份符号表判断
      if (!/^[A-Z]/.test(typeName)) continue;
      // BuildConfig 是构建产物，不在源码里
      if (typeName === 'BuildConfig') continue;
      const key = `${m[1]}|${typeName}`;
      if (!declared.has(key)) {
        problems.push({
          rule: 'unresolved-import',
          file: file.path,
          line: 0,
          message: `import ${m[1]}.${m[2]} 在本仓库找不到声明`,
        });
      }
    }
  }
  return problems;
}

/**
 * 规则 8：feature 层引用 state.<字段> 必须真的在 UiState 里
 * 真实案例：给 domain 的 PlaybackState 加了 audioDebug，却没加到 PlayerUiState，
 * 编译报 Unresolved reference。
 */
export function checkStateFields(files) {
  const problems = [];
  // 收集所有 data class XxxUiState / PlaybackState 的字段
  const fieldsByType = new Map();
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const text = file.masked;
    const classMatches = [...text.matchAll(/data\s+class\s+([A-Za-z_]\w*)(?:\(|\s*\{)/g)];
    for (const match of classMatches) {
      const name = match[1];
      if (!/UiState$|PlaybackState$|^Player.*State$/.test(name)) continue;
      const start = text.indexOf(match[0]) + match[0].length - 1;
      // 取到配对的右括号
      let depth = 0;
      let end = start;
      for (let k = start; k < text.length; k++) {
        if (text[k] === '(') depth++;
        else if (text[k] === ')') {
          depth--;
          if (depth === 0) {
            end = k;
            break;
          }
        }
      }
      const body = text.slice(start + 1, end);
      const fields = new Set();
      for (const f of body.matchAll(/(?:val|var)\s+([A-Za-z_]\w*)\s*:/g)) fields.add(f[1]);
      // 类体里的计算属性（val x get() = …）也要收，否则会误报
      let braceStart = text.indexOf('{', end);
      if (braceStart !== -1 && braceStart - end < 4) {
        let d = 0;
        let k = braceStart;
        for (; k < text.length; k++) {
          if (text[k] === '{') d++;
          else if (text[k] === '}') {
            d--;
            if (d === 0) break;
          }
        }
        const classNameBody = text.slice(braceStart, k);
        for (const f of classNameBody.matchAll(/(?:val|var)\s+([A-Za-z_]\w*)/g)) fields.add(f[1]);
      }
      fieldsByType.set(name, fields);
    }
  }
  if (fieldsByType.size === 0) return problems;

  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    linesOf(file.masked).forEach((line, index) => {
      // 只看明确叫 state 的局部变量（避免把别的对象误判）
      if (!file.path.includes('/feature/')) return;
      for (const m of line.matchAll(/\bstate\s*\.\s*([A-Za-z_]\w*)(\s*\()?/g)) {
        if (m[2]) continue; // state.collectAsStateWithLifecycle( 之类是方法调用
        const field = m[1];
        const known = [...fieldsByType.values()].some((set) => set.has(field));
        if (!known) {
          problems.push({
            rule: 'unknown-state-field',
            file: file.path,
            line: index + 1,
            message: `state.${field} 在任何 UiState 里都找不到（是不是忘了加字段？）`,
          });
        }
      }
    });
  }
  return problems;
}

/** 规则 9：用了 .dp / .sp 却没 import 对应的 unit 扩展 */
export function checkMissingUnitImport(path, masked) {
  const problems = [];
  const usesDp = /\d+\.\d+\.dp\b|\d+\.dp\b/.test(masked);
  const usesSp = /\d+\.sp\b/.test(masked);
  if (usesDp && !/import\s+androidx\.compose\.ui\.unit\.dp/.test(masked)) {
    problems.push({ rule: 'missing-dp-import', file: path, line: 0, message: '用了 .dp 但没有 import androidx.compose.ui.unit.dp' });
  }
  if (usesSp && !/import\s+androidx\.compose\.ui\.unit\.sp/.test(masked)) {
    problems.push({ rule: 'missing-sp-import', file: path, line: 0, message: '用了 .sp 但没有 import androidx.compose.ui.unit.sp' });
  }
  return problems;
}

/**
 * 规则 13：reducer 里同步了 playback.<字段>，UI 状态里却没有这个字段。
 * 真实案例：给 domain 的 PlaybackState 加了 audioDebug、也在 reducer 里同步了，
 * 却忘了加到 PlayerUiState —— 编译报 Unresolved reference。
 * 这条是精确规则：只看 `intent.playback.<f>` 的用法与 UiState 字段集合。
 */
export function checkPlaybackStateSync(files) {
  const problems = [];
  const uiFields = new Set();
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const text = file.masked;
    for (const match of text.matchAll(/data\s+class\s+([A-Za-z_]\w*)(?:\(|\s*\{)/g)) {
      const name = match[1];
      if (!/State$/.test(name)) continue;
      // PlaybackState 是源头，不是 UI 侧；否则永远能对上
      if (name === 'PlaybackState') continue;
      const startAt = text.indexOf(match[0]) + match[0].length - 1;
      let depth = 0;
      let endAt = startAt;
      for (let k = startAt; k < text.length; k++) {
        if (text[k] === '(') depth++;
        else if (text[k] === ')') {
          depth--;
          if (depth === 0) {
            endAt = k;
            break;
          }
        }
      }
      for (const f of text.slice(startAt, endAt).matchAll(/(?:val|var)\s+([A-Za-z_]\w*)\s*:/g)) uiFields.add(f[1]);
    }
  }
  if (uiFields.size === 0) return problems;

  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    // 只看 reducer：只有它们在做"播状态 → UI 状态"的同步映射；
    // 页面里 val x = playback.currentSong?.id 这种是本地计算，不是同步
    if (!/Reducer\.kt$/.test(file.path)) continue;
    linesOf(file.masked).forEach((line, index) => {
      if (/^\s*import\s/.test(line)) return;
      // 赋值式同步：左侧是本方状态字段，右侧是 playback 的字段
      for (const m of line.matchAll(/([A-Za-z_]\w*)\s*=\s*[^=].*?\bplayback\s*\.\s*([A-Za-z_]\w*)/g)) {
        const target = m[1];
        const source = m[2];
        // 允许改名映射：只要目标名或源名在 UI 状态里存在即可
        if (uiFields.has(target) || uiFields.has(source)) continue;
        problems.push({
          rule: 'playback-state-sync',
          file: file.path,
          line: index + 1,
          message: '同步了 playback.' + source + ' → ' + target + '，但 UI 状态里两个名字都没有',
        });
      }
    });
  }
  return problems;
}

/**
 * 规则 14：C/C++ 里的 #include "x.h" 必须能找到文件。
 * 真实场景：Steam Audio 的头是构建前下载到 cpp/include/ 的，
 * 一旦忘了把该目录加进 CMake 的 include 路径，编译就报找不到头文件 —— 白等一轮 CI。
 */
export function checkIncludeResolvable(files) {
  const problems = [];
  const known = new Set();
  for (const file of files) {
    if (!/\.(h|hpp)$/.test(file.path)) continue;
    known.add(file.path.split('/').pop());
  }
  for (const file of files) {
    if (!/\.(c|cpp)$/.test(file.path)) continue;
    // 用原文：脱敏会把 include 的引号内容替换成空格，规则就永远不响
    linesOf(file.original).forEach((line, index) => {
      const m = line.match(/^\s*#include\s+"([^"]+)"/);
      if (!m) return;
      const header = m[1];
      const base = header.split('/').pop();
      if (known.has(base)) return;
      // 构建前下载的第三方头（phonon*）允许缺失：对应 ABI 没取到库时编译宏会把它挡掉
      if (/^phonon/.test(base)) return;
      problems.push({
        rule: 'include-resolvable',
        file: file.path,
        line: index + 1,
        message: '找不到头文件 ' + header + '（检查 CMake 的 include 路径或文件名）',
      });
    });
  }
  return problems;
}

/**
 * 规则 15：音频线程回调里访问 ExoPlayer（或跨线程回调里做事）。
 *
 * 真实案例：`onDebug = { line -> refreshAudioDebug() }` —— onDebug 跑在音频线程上，
 * 里面读 exoPlayer.playbackState 会抛 IllegalStateException（Media3 有线程亲和性），
 * 被包成 ERROR_CODE_FAILED_RUNTIME_CHECK(1004)，直接把播放打断。
 * 表现出来就是"点了播放没声音、播放器停在 IDLE"。
 *
 * 判定：`onDebug = {` / `onSpectrum = {` 这类"音频线程回调"的块内部，
 * 不许出现 exoPlayer. / _state. / refreshAudioDebug( 这类只属于播放线程的东西。
 */
export function checkAudioThreadSafety(files) {
  const problems = [];
  const forbidden = [/\bexoPlayer\s*\./, /\b_state\s*\./, /\brefreshAudioDebug\s*\(/, /\brunBlocking\s*\(/];
  const callbackStart = /\b(onDebug|onSpectrum)\s*=\s*\{/;

  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const lines = linesOf(file.masked);
    let inside = false;
    let depth = 0;
    lines.forEach((line, index) => {
      if (!inside && callbackStart.test(line)) {
        inside = true;
        depth = 0;
      }
      if (inside) {
        depth += (line.match(/\{/g) || []).length - (line.match(/\}/g) || []).length;
        for (const pattern of forbidden) {
          if (pattern.test(line)) {
            problems.push({
              rule: 'audio-thread-safety',
              file: file.path,
              line: index + 1,
              message: '音频线程回调里访问了播放线程专属的东西（' + line.trim().slice(0, 60) + '）',
            });
            break;
          }
        }
        if (depth <= 0) inside = false;
      }
    });
  }
  return problems;
}

/**
 * 规则 16：core:native 的 main 源码里不许直接 import android.*（除非显式标注放行）。
 *
 * 真实案例：SpectrumAudioProcessor.onFlush() 里调了 android.os.SystemClock.elapsedRealtime()，
 * 这个类有**纯 JVM 单测**，而单元测试里 android.* 是 "not mocked" —— 一调就抛，
 * 8 个测试全部失败（看起来像"全都坏了"，其实只是一行 Android 调用）。
 *
 * 需要 Android 依赖时，在文件里写一行 `// ALLOW_ANDROID:` 说明理由即可放行。
 */
export function checkNoAndroidInNativeMain(files) {
  const problems = [];
  for (const file of files) {
    if (!file.path.includes('/core/native/src/main/')) continue;
    if (!file.path.endsWith('.kt')) continue;
    const text = file.original;
    if (/\/\/\s*ALLOW_ANDROID/.test(text)) continue;
    linesOf(text).forEach((line, index) => {
      const m = line.match(/^\s*import\s+(android\.[\w.]+)/);
      if (!m) return;
      problems.push({
        rule: 'no-android-in-native-main',
        file: file.path,
        line: index + 1,
        message: 'core:native 有纯 JVM 单测，这里不能用 ' + m[1] + '（需要就写 // ALLOW_ANDROID: 理由）',
      });
    });
  }
  return problems;
}

export function checkJniSymbols(files) {
  const problems = [];

  // 收集 C/C++ 里所有 JNI 导出符号（Java_com_xxx_Class_method）
  const implemented = new Set();
  for (const file of files) {
    if (!/\.(c|cpp)$/.test(file.path)) continue;
    for (const m of file.masked.matchAll(/Java_[A-Za-z0-9_]+/g)) {
      implemented.add(m[0]);
    }
  }
  if (implemented.size === 0) return problems;

  // Kotlin 里每个 external fun 都必须有对应 JNI 符号。
  // 只看符号最后一段（方法名），不怕包名/类名写法差异。
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    linesOf(file.masked).forEach((line, index) => {
      const m = line.match(/external\s+fun\s+([A-Za-z_]\w*)\s*\(/);
      if (!m) return;
      const funName = m[1];
      let found = false;
      for (const symbol of implemented) {
        if (symbol.endsWith('_' + funName)) {
          found = true;
          break;
        }
      }
      if (!found) {
        problems.push({
          rule: 'jni-missing',
          file: file.path,
          line: index + 1,
          message: 'external fun ' + funName + ' 在 C/C++ 里没有对应 JNI 符号（运行时 UnsatisfiedLinkError；发生在音频线程上就是崩溃/没声音）',
        });
      }
    });
  }
  return problems;
}

/**
 * 规则 18：`}` 后面直接跟 `= xxx`（Kotlin 里永远非法）。
 *
 * 真实案例：用脚本给接口加默认实现时，把原来 `fun f() = Unit` 的表达式体
 * 拼到了新函数的 `}` 后面，变成 `} = Unit`，编译报
 * "Expecting member declaration"。这类错误自检抓不到（没编译器），
 * 但形态是确定的，所以单独判一条。
 */
export function checkBraceEq(path, masked) {
  const problems = [];
  const lines = linesOf(masked);
  lines.forEach((line, index) => {
    if (!/\}\s*=\s*[A-Za-z0-9_"']/.test(line)) return;
    // 排除合法情形：lambda 结束 `} = ` 出现在表达式里，例如 `val x = run { } = ...` 极少见
    if (/=\s*\{/.test(line) && !/\}\s*=/.test(line)) return;
    problems.push({
      rule: 'brace-equals',
      file: path,
      line: index + 1,
      message: '`}` 后面跟了 `=`，Kotlin 不合法（多半是补丁把表达式体拼到了块体后面）',
    });
  });
  return problems;
}

/**
 * 规则 19：用了 Compose 布局组件却没 import。
 *
 * 真实案例：给调音面板加「味精」一节时用了 `Row(`，
 * 但 import 只补了 Switch/Spacer/width，漏了 Row，
 * 编译报 "Unresolved reference 'Row'"，后面还跟一串
 * "@Composable invocations can only happen from the context..." 的连坐错误。
 *
 * 这些组件名几乎不会在别处出现，按"用了就必须 import"判即可。
 */
const COMPOSE_LAYOUT_NAMES = ['Row', 'Column', 'Box', 'Spacer', 'FlowRow', 'LazyRow', 'LazyColumn'];

export function checkComposeImports(path, masked) {
  const problems = [];
  if (!path.endsWith('.kt')) return problems;

  const lines = linesOf(masked);
  const imports = lines.filter((l) => l.trimStart().startsWith('import ')).join('\n');
  const body = lines.filter((l) => !l.trimStart().startsWith('import ')).join('\n');

  for (const name of COMPOSE_LAYOUT_NAMES) {
    // 用法：Name( 或 Name<  （排除修饰器里的 .Name 之类）
    const used = new RegExp('(^|[^.\\w])' + name + '\\s*[({<]').test(body);
    if (!used) continue;
    // LazyRow/LazyColumn 在 foundation.lazy 包里，所以别把路径写死成 layout
    const imported = new RegExp('import\\s+androidx\\.compose\\.[\\w.]*\\.' + name + '\\b').test(imports);
    if (!imported) {
      problems.push({
        rule: 'compose-import',
        file: path,
        line: 0,
        message: '用了 ' + name + '(' + ' 但没有 import androidx.compose.foundation.layout.' + name,
      });
    }
  }
  return problems;
}

/**
 * 规则 20：文档漂移 —— 文档里引用的脚本/工具必须真的存在。
 *
 * 真实风险：HANDOFF/AGENT 里写了 `node tools/verify.mjs`，
 * 哪天脚本改名或删掉，接手的人照着敲就是一串 ENOENT，
 * 而且没人会想到"文档写错了"。文档越权威，漂移越坑。
 *
 * 只检查**带目录前缀**的引用（tools/… 、scripts/…），
 * 这样不会误报普通的路径描述。
 */
export function checkDocsDrift() {
  const problems = [];
  const docs = [
    'AGENT.md',
    'HANDOFF.md',
    'PLAN.md',
    'README.md',
    'BUILD.md',
    'CHANGES.md',
    'CHANGELOG.md',

    'FEATURES.md',
    'REFERENCES.md',
    'design/VISUAL-DIRECTION.md',
    'design/UI-PATTERNS.md',
    'design/UI-REBUILD.md',
  ].filter((f) => existsSync(f));

  const seen = new Set();
  for (const doc of docs) {
    const text = readFileSync(doc, 'utf8');
    linesOf(text).forEach((line, index) => {
      // 抓 `node tools/x.mjs`、`sh scripts/x.sh`、以及表格里裸写的 tools/x.mjs
      for (const m of line.matchAll(/(?:^|[\s`(])((?:tools|scripts)\/[\w.-]+\.(?:mjs|sh|js))/g)) {
        const ref = m[1];
        const key = ref;
        if (seen.has(key)) continue;
        seen.add(key);
        if (!existsSync(ref)) {
          problems.push({
            rule: 'docs-drift',
            file: doc,
            line: index + 1,
            message: '文档引用了不存在的脚本 ' + ref + '（改名了还是没提交？）',
          });
        }
      }
    });
  }
  return problems;
}

/**
 * 规则 21：同一个函数里，`val` 被 `++` / `--` / `+=` 改 —— 编译必红。
 *
 * 真实来历：CI #402。我给统计加了个 `val calls`，而函数里早有一个调试计数器
 * 也叫 `calls`（`calls++`），于是那两行 `calls++` 变成了"给 val 赋值"，
 * 编译直接失败。这类撞名自己看不出来，编译器会告诉你，但那要等一轮 CI。
 *
 * 只在一个函数体内比对名字，避免不同函数里各用 `i` 的误报。
 */
export function checkShadowedVal(file, masked) {
  const problems = [];
  const lines = masked.split('\n');
  // 只抓 ++ / -- ：对 val 一定非法。
  // `+=` 不能抓 —— `val list = mutableListOf<Int>(); list += 1` 是合法的
  // （MutableList.plusAssign），抓它会误报（实测在本仓库就误报 2 处）。
  const inc = '(\\+\\+|--)';


  for (let i = 0; i < lines.length; i++) {
    if (!/\bfun\s+/.test(lines[i])) continue;
    let depth = 0;
    let bodyStart = -1;
    let j = i;
    for (; j < lines.length; j++) {
      for (const ch of lines[j]) {
        if (ch === '{') {
          depth++;
          if (bodyStart < 0) bodyStart = j;
        } else if (ch === '}') {
          depth--;
        }
      }
      if (bodyStart >= 0 && depth <= 0) break;
    }
    if (bodyStart < 0) continue;

    const body = lines.slice(bodyStart, Math.min(j + 1, lines.length));
    const valNames = new Map();
    body.forEach((line, idx) => {
      const m = line.match(/\bval\s+([A-Za-z_]\w*)\s*[:=]/);
      if (m) valNames.set(m[1], idx);
    });
    for (const [name, valIndex] of valNames) {
      const pattern = new RegExp('\\b' + name + '\\s*' + inc);
      for (let k = 0; k < body.length; k++) {
        if (k === valIndex) continue;
        if (pattern.test(body[k])) {
          problems.push({
            rule: 'shadowed-val',
            file,
            line: bodyStart + valIndex + 1,
            message:
              '`val ' + name + '` 在同一个函数里又被自增/赋值（' +
              (bodyStart + k + 1) + ' 行）——大概率是撞名，编译会红',
          });
          break;
        }
      }
    }
    i = j;
  }
  return problems;
}

/**
 * 规则 22：Markdown 表格被劈开。
 *
 * 真实来历：我用符号锚点替换表格行时，替进去的内容自带换行，把一行劈成两行
 * （`| \`tools/edit.mjs\` |` 换行再接 ` 说明 | 用法 |`）。渲染出来表格就断了，
 * 但 Markdown 源码看着"差不多"，肉眼极难发现——我自己连中三次。
 *
 * 判据（只看结构性断裂，不猜内容）：
 *   A. 表格行后面紧跟一行"续行"（以空格开头且不是 | ），再后面又是表格行
 *   B. 两行表格之间隔了一个空行，空行之后又继续表格
 */
const DOC_FILES = [
    'PROJECT.md',
    'STABILITY.md',
    'design/INTERACTION.md',
    'design/NOTIFICATION.md',

    'AGENT.md',
    'HANDOFF.md',
    'PLAN.md',
    'README.md',
    'BUILD.md',
    'CHANGES.md',
    'CHANGELOG.md',

    'FEATURES.md',
    'REFERENCES.md',
    'design/VISUAL-DIRECTION.md',
    'design/UI-PATTERNS.md',
    'design/UI-REBUILD.md',
  
].map((x) => x);

export function checkMarkdownTables(file, text) {
  const problems = [];
  const lines = text.split('\n');
  const isRow = (s) => typeof s === 'string' && s.trimStart().startsWith('|');

  for (let i = 0; i < lines.length; i++) {
    const prev = i > 0 ? lines[i - 1] : '';
    const next = i + 1 < lines.length ? lines[i + 1] : '';

    // A：续行夹在两行表格之间
    if (isRow(prev) && !isRow(lines[i]) && lines[i].trim() !== '' && /^\s/.test(lines[i]) && isRow(next)) {
      problems.push({
        rule: 'markdown-table',
        file,
        line: i + 1,
        message: '表格行被劈开（这一行是上一行的续行），渲染会断表',
      });
    }

    // B：空行夹在两行表格之间
    if (isRow(prev) && lines[i].trim() === '' && isRow(next)) {
      problems.push({
        rule: 'markdown-table',
        file,
        line: i + 1,
        message: '表格中间多了一个空行（会把表格断成两张）',
      });
    }
  }
  return problems;
}

/**
 * 规则 23：CMakeLists 里列出的源文件必须存在。
 *
 * 真实来历：CI #407 报 "Cannot find source file: dsp/reverb_abi.cpp"。
 * 根因不是 CMake 写法错，而是我本地有那个文件、**忘了提交**。
 * CMake 的报错埋在几百行日志里，看着像配置问题，实际是"文件不在仓库里"。
 *
 * 这条规则在 CI 里会直接说清缺哪个文件，省一轮排查。
 */
export function checkCmakeSources() {
  const problems = [];
  const cmake = 'core/native/src/main/cpp/CMakeLists.txt';
  if (!existsSync(cmake)) return problems;

  const text = readFileSync(cmake, 'utf8');
  const block = text.match(/add_library\([^)]*\)/s);
  if (!block) return problems;

  const dir = 'core/native/src/main/cpp';
  // 注意顺序：cpp 必须在 c 前面，否则 ".cpp" 会被当成 ".c" 匹配成 fft_spectrum.c
  for (const m of block[0].matchAll(/([A-Za-z0-9_/]+\.(?:cpp|c))\b/g)) {

    const rel = m[1];
    if (!existsSync(dir + '/' + rel)) {
      problems.push({
        rule: 'cmake-sources',
        file: cmake,
        line: 0,
        message: 'CMake 引用了不存在的源文件 ' + rel + '（多半是没提交）',
      });
    }
  }
  return problems;
}

// ---------------------------------------------------------------------------
// 加载仓库
// ---------------------------------------------------------------------------

function listFiles() {
  try {
    const out = execSync(
      "find . \\( -name '*.kt' -o -name '*.cpp' -o -name '*.c' -o -name '*.h' -o -name 'CMakeLists.txt' -o -name '*.yml' -o -name '*.sh' \\) -not -path './build/*' -not -path './.git/*' -not -path '*/build/*' -not -path './.steamaudio/*' -not -path './.verify/*' -not -path '*/include/phonon*.h' -not -path './third_party/*' -not -path '*/node_modules/*' -print",

      { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 },
    );
    return out.split('\n').filter(Boolean);
  } catch {
    return [];
  }
}

function loadRepo() {
  return listFiles().map((path) => {
    const original = readFileSync(path, 'utf8');
    const masked = maskSource(original);
    const pkgMatch = masked.match(/^package\s+([\w.]+)/m);
    return { path, original, masked, pkg: pkgMatch ? pkgMatch[1] : null };
  });
}

// ---------------------------------------------------------------------------
// 汇总
// ---------------------------------------------------------------------------

/**
 * 规则 23：测试信号左右反相
 *
 * 症状：卷积/抽头的湿声恒为 0，断言永远测不出东西（测了等于没测）。
 * 根因：`ShortArray(n) { if (it % 2 == 0) 12000 else -12000 }` 这种"逐样本交替"，
 *      在交错立体声里等于每一帧左 +A、右 -A —— 即**左右完全反相**；
 *      而我们按单声道下混驱动 DSP，下混 (L+R)/2 正好是 0，等于没喂信号。
 * 防线：测试里出现这种插值直接判失败。要交替就按帧交替 (it / 2) % 2。
 */
export function checkTestSignalPhase(files) {
  const problems = [];
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    if (!/(androidTest|\/test\/)/.test(file.path)) continue;
    const lines = maskComments(file.original).split('\n');
    // 注意：豁免标记写在注释里，而 maskComments 会把注释抹成空格，
    // 所以标记要去未脱敏的原文里找。
    const rawLines = file.original.split('\n');

    lines.forEach((line, index) => {
      if (!/if\s*\(\s*it\s*%\s*2\s*==\s*0\s*\)/.test(line)) return;
      if (!/else\s+-/.test(line)) return;
      // 反相不是永远错：测侧声道/声像时它恰恰是正确素材。
      // 需要时在上一行或本行写 `// selfcheck-allow: test-signal-antiphase` 显式豁免。
      const allowed = [rawLines[index], rawLines[index - 1], rawLines[index - 2]]
        .filter(Boolean)
        .some((l) => l.includes('selfcheck-allow: test-signal-antiphase'));

      if (allowed) return;
      problems.push({
        rule: 'test-signal-antiphase',
        file: file.path,
        line: index + 1,
        message:
          '逐样本交替 = 左右声道完全反相；单声道下混 (L+R)/2 恰好为 0，测试会永远测不到湿声。' +
          '改用同相正弦，或按帧交替 ((it / 2) % 2 == 0)',
      });
    });
  }
  return problems;
}

/**
 * 规则 24：脚本里用 `grep "a\|b"`
 *
 * Android 的 grep 是 toybox 实现，**不支持 \| 交替**，而且不报错——
 * 静默返回 0 结果，看起来就像"代码里没有这个东西"。
 * 这一条曾让我误判"探针没写进文件"，白烧一轮排查。
 */
export function checkShellGrepAlternation() {
  const problems = [];
  const dir = 'scripts';
  if (!existsSync(dir)) return problems;
  for (const name of readdirSync(dir)) {
    if (!name.endsWith('.sh')) continue;
    const path = dir + '/' + name;
    const text = readFileSync(path, 'utf8');
    text.split('\n').forEach((line, index) => {
      if (!/\bgrep\b/.test(line)) return;
      if (!/\\\|/.test(line)) return;
      problems.push({
        rule: 'shell-grep-alternation',
        file: path,
        line: index + 1,
        message: 'toybox grep 不支持 \\| 交替（静默返回 0）；用 grep -E，或拆成多次 grep',
      });
    });
  }
  return problems;
}

/**
 * 规则 25：卷积诊断数组长度三处不一致
 *
 * convDebug 的探针要同时改三处：Kotlin 的 `IntArray(N)`、
 * C ABI 的 `int values[N]`、JNI 的 `jint values[N]`。
 * 少改一处不会编译失败，只会让新探针**静默读成 0**——
 * 这次排查中我连踩两回（5→8→10）。所以让它机械地对齐。
 */
export function checkConvDebugConsistency(files) {
  const problems = [];
  const kt = files.find((f) => f.path.endsWith('nativebridge/NativeAudioSession.kt'));
  const abi = files.find((f) => f.path.endsWith('dsp/conv_abi.cpp'));
  const jni = files.find((f) => f.path.endsWith('cpp/native_bridge.cpp'));
  const pick = (text, re) => {
    const m = text ? text.match(re) : null;
    return m ? Number(m[1]) : null;
  };
  const sizes = [
    [kt, pick(kt && kt.original, /fun convDebug\(\)[\s\S]{0,200}?IntArray\((\d+)\)/)],
    [abi, pick(abi && abi.original, /int values\[(\d+)\]/)],
    [jni, pick(jni && jni.original, /jint values\[(\d+)\]/)],
  ].filter(([file, size]) => file && size !== null);
  const distinct = [...new Set(sizes.map(([, size]) => size))];
  if (distinct.length > 1) {
    for (const [file, size] of sizes) {
      problems.push({
        rule: 'conv-debug-size',
        file: file.path,
        line: 0,
        message: `卷积诊断数组长度不一致（这里 ${size}，全仓库 ${distinct.join('/')}）；扩展探针时三处必须同时改`,
      });
    }
  }
  return problems;
}

/**
 * 规则 26：主线程阻塞原语
 *
 * "点了没反应"最常见的根因不是触摸延迟，而是主线程被 IO/阻塞调用占住：
 * 输入事件只能排队，`wq` 越堆越长，最后一律表现为"卡手"。
 * 所以这三个原语在主代码（非测试）里出现即失败，要阻塞就明写豁免标记。
 */
export function checkMainThreadBlocking(files) {
  const problems = [];
  const patterns = [
    { re: /\brunBlocking\s*[({]/, why: 'runBlocking 会把整条主线程停住，输入事件全部排队' },
    { re: /\bThread\.sleep\s*\(/, why: 'Thread.sleep 在主线程上等于停帧' },
    { re: /\bSystemClock\.sleep\s*\(/, why: 'SystemClock.sleep 同上，而且不休眠中断' },
  ];
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    if (/(androidTest|\/test\/)/.test(file.path)) continue;
    const raw = file.original.split('\n');
    maskComments(file.original)
      .split('\n')
      .forEach((line, index) => {
        for (const { re, why } of patterns) {
          if (!re.test(line)) continue;
          // 豁免标记写在上一行或上面几行都算（理由通常要写两三行）
          const near = [raw[index], raw[index - 1], raw[index - 2], raw[index - 3]]
            .filter(Boolean)
            .join(' ');
          if (near.includes('selfcheck-allow: main-thread-blocking')) return;

          problems.push({ rule: 'main-thread-blocking', file: file.path, line: index + 1, message: why });
        }
      });
  }
  return problems;
}

/**
 * 规则 27：普通滚动不要开无缓冲分发
 *
 * `View.requestUnbufferedDispatch()` 只适合手写/绘画那种局部增量场景。
 * 普通列表滚动开它，会失去系统重采样、增加唤醒与分发压力，观感反而更抖。
 * 真需要时写 `// selfcheck-allow: unbuffered-dispatch` 说明理由。
 */
export function checkUnbufferedDispatch(files) {
  const problems = [];
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    if (/(androidTest|\/test\/)/.test(file.path)) continue;
    const raw = file.original.split('\n');
    maskComments(file.original)
      .split('\n')
      .forEach((line, index) => {
        if (!/requestUnbufferedDispatch\s*\(/.test(line)) return;
        const near = [raw[index], raw[index - 1], raw[index - 2]].filter(Boolean).join(' ');
        if (near.includes('selfcheck-allow: unbuffered-dispatch')) return;
        problems.push({
          rule: 'unbuffered-dispatch',
          file: file.path,
          line: index + 1,
          message: '普通滚动不要开无缓冲分发（会失去重采样、加重分发压力）；仅手写场景可开，并写豁免标记说明',
        });
      });
  }
  return problems;
}

/**
 * 规则 34：31 段曲线表必须逐组 31 个值、且不越界
 *
 * 真实事故形态：往 C++ 曲线表里手写 31 个数，少打一个（或删掉一个 0）——
 * 后续所有段**整体错位一位**，编译照过、测试照过、声音只是"有点怪"。
 * 这类错误只能靠机器数：一组 31 个，少一个就报，报在第几组第几行。
 *
 * 同时守住"单一真相"：Kotlin 侧不许再按频率插值算曲线
 * （`hz <= 200 -> ...` 那种写法是 10 段时代的产物，31 段插值听感是塌的，
 *  而且会和 C 侧的中心频率表各写一套，改一处另一处不跟）。
 */
export function checkEqPresets(files) {
  const problems = [];
  const header = files.find((f) => /\/dsp\/eq31_presets\.h$/.test(f.path));
  if (!header) {
    problems.push({
      rule: 'eq-presets',
      file: 'core/native/src/main/cpp/dsp/eq31_presets.h',
      line: 0,
      message: '找不到 31 段曲线表（是否改名/移动？测试与 ABI 都指着它）',
    });
    return problems;
  }
  const raw = header.original;
  const lines = raw.split('\n');

  const bandsDecl = raw.match(/constexpr\s+int\s+EQ31_PRESET_BANDS\s*=\s*(\d+)\s*;/);
  const bands = bandsDecl ? Number(bandsDecl[1]) : 0;
  if (bands !== 31) {
    problems.push({
      rule: 'eq-presets',
      file: header.path,
      line: 0,
      message: 'EQ31_PRESET_BANDS 应为 31（当前 ' + bands + '）；段数一变，界面推子数量与 C 侧会错位',
    });
  }

  const tableRe = /static const float (k\w+)\[[^\]]*\] = \{([^}]*)\}/g;
  let found = 0;
  for (const m of raw.matchAll(tableRe)) {
    found += 1;
    const name = m[1];
    const values = m[2].split(',').map((t) => t.trim()).filter(Boolean);
    const startLine = raw.slice(0, m.index).split('\n').length;
    if (values.length !== bands) {
      problems.push({
        rule: 'eq-presets',
        file: header.path,
        line: startLine,
        message: name + ' 有 ' + values.length + ' 个值，应为 ' + bands + ' 个（少一个就整段错位，声音会怪但不报错）',
      });
      continue;
    }
    values.forEach((token, index) => {
      const value = Number(token.replace(/f$/i, ''));
      if (!Number.isFinite(value)) {
        problems.push({ rule: 'eq-presets', file: header.path, line: startLine + 1, message: name + ' 第 ' + (index + 1) + ' 段不是数字：' + token });
      } else if (Math.abs(value) > 12) {
        problems.push({
          rule: 'eq-presets',
          file: header.path,
          line: startLine + 1,
          message: name + ' 第 ' + (index + 1) + ' 段 ' + value + 'dB 超出 ±12（31 段窄带大增益容易啸叫）',
        });
      }
    });
  }

  if (found !== 9) {
    problems.push({
      rule: 'eq-presets',
      file: header.path,
      line: 0,
      message: '曲线组数是 ' + found + '，界面与 C 侧约定 9 组（组数变了要同步 EqPreset 枚举与仪器测试）',
    });
  }

  // Kotlin 侧不许再自算曲线
  const kt = files.find((f) => /\/EqPresets\.kt$/.test(f.path));
  if (kt) {
    const ktRaw = kt.original;
    ktRaw.split('\n').forEach((line, index) => {
      if (/^\s*(\*|\/\/)/.test(line)) return;                    // 注释里讲历史不算
      if (/hz\s*[<>]=?\s*\d/.test(line)) {
        problems.push({
          rule: 'eq-presets',
          file: kt.path,
          line: index + 1,
          message: '又在 Kotlin 里按频率插值算曲线了：曲线表的唯一真相在 dsp/eq31_presets.h',
        });
      }
    });
  }
  return problems;
}


/**
 * 规则 36：模拟器仪器测试必须"抖得起"（CI #450）
 *
 * 起因：native job 报 `could not connect to TCP port 5554: Connection refused`——
 * 宿主 KVM 抖动，模拟器压根没起来，跟代码无关，但整条流水线判红。
 * 这类失败会让人**误以为是自己写错了**，然后去改一堆没问题的代码。
 *
 * 约定（缺一条就报）：
 * 1. 仪器测试步骤有 `emulator-boot-timeout`（冷启动慢时不至于 90 秒就判死）
 * 2. 第一次尝试 `continue-on-error: true`（不立刻判死）
 * 3. 存在重试步骤，条件是 `steps.emu-first.outcome == 'failure'`
 */
export function checkEmulatorRetry(files) {
  const wf = files.find((f) => f.path.endsWith('.github/workflows/android.yml'));
  if (!wf) return [];
  // 用原文：YAML 里的引号会让 maskSource 误判成字符字面量，把整段抹空，
  // 于是规则永远看不到这些标记（第一版就这么"永远不响"）。
  const text = wf.original ?? wf.masked;
  if (!/connectedDebugAndroidTest/.test(text)) return [];

  const problems = [];
  const need = (ok, message) => {
    if (!ok) problems.push({ rule: 'emulator-retry', file: wf.path, line: 0, message });
  };

  need(/emulator-boot-timeout:/.test(text),
    '仪器测试步骤缺 emulator-boot-timeout：模拟器冷启动会超时误判');
  need(/id:\s*emu-first/.test(text) && /continue-on-error:\s*true/.test(text),
    '第一次仪器测试没设 continue-on-error：模拟器抖动会直接判红');
  need(/emu-first\.outcome\s*==\s*'failure'/.test(text),
    '缺"模拟器没起来就重试一次"的步骤（条件应为 steps.emu-first.outcome == \'failure\'）');
  need(/-wipe-data/.test(text),
    '重试时没有 -wipe-data：脏 AVD 常常起不来');
  return problems;
}

/**
 * 规则 58：每个打包 APK 的 job 都必须先取混响 IR
 *
 * 真实事故（2026-12-12）：compile job 有 fetch-ir、release job 漏了，
 * 于是 debug 包 13 个房间 IR 齐全、正式包一个都没有。卷积预设在
 * 正式包里全回退算法内核（6..13 号参数还完全相同），用户换预设
 * 跟没换一样，而编译/单测/结构检查全绿——资产缺失不报错。
 * 约定：workflow 里凡是跑 assembleDebug/assembleRelease 的 job，
 * 必须在打包步骤之前出现 fetch-ir.sh。
 */
export function checkIrFetchPerAssembleJob(files) {
  const wf = files.find((f) => f.path.endsWith('.github/workflows/android.yml'));
  if (!wf) return [];
  const full = wf.original ?? wf.masked;
  // 只看 jobs: 之后：on: 下的触发器也是两空格键，不能当 job 切
  const jobsAt = full.search(/^jobs:[ \t]*$/m);
  if (jobsAt < 0) return [];
  const text = full.slice(jobsAt);
  const problems = [];
  // 按 job 切分：jobs: 下两空格缩进的键就是 job 名
  const jobStarts = [...text.matchAll(/^ {2}([A-Za-z0-9_-]+):[ \t]*$/gm)];
  for (let i = 0; i < jobStarts.length; i++) {
    const start = jobStarts[i].index;
    const end = i + 1 < jobStarts.length ? jobStarts[i + 1].index : text.length;
    const body = text.slice(start, end);
    const assembleAt = body.search(/assemble(?:Debug|Release)/);
    if (assembleAt < 0) continue;
    const fetchAt = body.indexOf('fetch-ir.sh');
    if (fetchAt < 0 || fetchAt > assembleAt) {
      problems.push({
        rule: 'ir-fetch-per-job',
        file: wf.path,
        line: 0,
        message: `job ${jobStarts[i][1]} 打包 APK 前没取混响 IR（fetch-ir.sh）：` +
          '这个包的卷积预设会全回退算法内核，换预设听不出差别',
      });
    }
  }
  return problems;
}


/**
 * 规则 35：androidTest 里的类型引用必须真的存在
 *
 * 起因（2026-11-30，CI #449）：测试里写了 `NativeLosslessProbe.Report`，
 * 而实际类型是顶层 `LosslessReport`。编译器先报"Unresolved reference 'Report'"，
 * 然后该变量后面每一个成员都跟着 unresolved——错误信息一片，很难一眼看出是类型名写错。
 * 更要命的是只有 native job 挂，白等一轮 CI。
 *
 * 只查"类型位置"（`:` / `is` / `as` / `->` 之后），所以
 * `NativeLosslessProbe.VERDICT_TRUE` 这种常量比较不会被误报。
 *
 * 宁可少报不可误报：只要这个名字在仓库任意类型里当过嵌套成员（可能来自继承），就放过。
 */
export function checkNestedTypeRefs(files) {
  const kt = files.filter((f) => f.path.endsWith('.kt'));
  const tests = kt.filter((f) => /\/src\/androidTest\//.test(f.path));
  if (tests.length === 0) return [];

  const declared = new Set();
  for (const f of kt) {
    for (const m of f.masked.matchAll(/\b(?:class|interface|object|typealias)\s+([A-Z][A-Za-z0-9_]*)/g)) {
      declared.add(m[1]);
    }
  }

  const ownersOf = new Map();
  const nestedAnywhere = new Set();
  for (const f of kt) {
    const text = f.masked;
    for (const m of text.matchAll(/\b(?:class|interface|object)\s+([A-Z][A-Za-z0-9_]*)/g)) {
      const name = m[1];
      const braceStart = text.indexOf('{', m.index);
      if (braceStart < 0) continue;
      let depth = 0;
      let end = -1;
      for (let k = braceStart; k < text.length; k++) {
        if (text[k] === '{') depth++;
        else if (text[k] === '}') {
          depth--;
          if (depth === 0) { end = k; break; }
        }
      }
      if (end < 0) continue;
      const body = text.slice(braceStart, end);
      if (!ownersOf.has(name)) ownersOf.set(name, new Set());
      for (const inner of body.matchAll(/\b(?:class|interface|object|typealias)\s+([A-Z][A-Za-z0-9_]*)/g)) {
        ownersOf.get(name).add(inner[1]);
        nestedAnywhere.add(inner[1]);
      }
    }
  }

  const problems = [];
  const TYPE_BEFORE = /(?::|\bis|\bas|->)\s*$/;
  for (const f of tests) {
    const lines = f.masked.split('\n');
    lines.forEach((line, index) => {
      for (const m of line.matchAll(/([A-Z][A-Za-z0-9_]*)\.([A-Z][a-z][A-Za-z0-9_]*)/g)) {
        const left = m[1];
        const right = m[2];
        if (right === 'Companion') continue;
        if (!TYPE_BEFORE.test(line.slice(Math.max(0, m.index - 24), m.index))) continue;
        if (!ownersOf.has(left)) continue;
        if (ownersOf.get(left).has(right)) continue;
        if (declared.has(right) || nestedAnywhere.has(right)) continue;
        problems.push({
          rule: 'nested-type-ref',
          file: f.path,
          line: index + 1,
          message: left + '.' + right + ' —— ' + left + ' 里没有 ' + right + '，仓库里也没有叫 ' + right + ' 的类型（类型名写错了？）',
        });
      }
    });
  }
  return problems;
}

function run(files) {
  const problems = [];
  for (const file of files) {
    if (file.path.endsWith('.kt')) {
      problems.push(...checkTemplateIdentifier(file.path, file.original));
      problems.push(...checkBraceBalance(file.path, file.masked));
      problems.push(...checkKotlinNestedComment(file.path, file.original));
      problems.push(...checkBraceEq(file.path, file.masked));
      problems.push(...checkComposeImports(file.path, file.masked));
      problems.push(...checkMissingUnitImport(file.path, file.masked));
    } else if (/\.(c|cpp|h)$/.test(file.path)) {
      problems.push(...checkBraceBalance(file.path, file.masked));
    }
  }
  problems.push(...checkDuplicateExtensions(files.filter((f) => f.path.endsWith('.kt'))));
  problems.push(...checkDuplicateTypes(files.filter((f) => f.path.endsWith('.kt'))));
  problems.push(...checkMissingSuspend(files));
  problems.push(...checkInternalExposure(files));
  problems.push(...checkUnresolvedImports(files));
  problems.push(...checkStateFields(files));
  problems.push(...checkPlaybackStateSync(files));
  problems.push(...checkIncludeResolvable(files));
  problems.push(...checkAudioThreadSafety(files));
  problems.push(...checkJniSymbols(files));
  problems.push(...checkEqPresets(files));
  problems.push(...checkDuplicateMacroDefines(files));
  try {
    const irNoticePath = 'NOTICE-ir.txt';
    const steamNoticePath = 'NOTICE-steamaudio.txt';
    const fetchIrPath = 'scripts/fetch-ir.sh';
    if (existsSync(fetchIrPath)) {
      const fetchText = readFileSync(fetchIrPath, 'utf8');
      const block = /MANIFEST="([\s\S]*?)"\n/.exec(fetchText);
      const names = block
        ? block[1].split('\n').map((line) => line.trim().split(/\s+/)[0]).filter(Boolean)
        : [];
      problems.push(
        ...checkNoticeCoverage(
          existsSync(irNoticePath) ? readFileSync(irNoticePath, 'utf8') : '',
          existsSync(steamNoticePath) ? readFileSync(steamNoticePath, 'utf8') : '',
          names,
        ),
      );
    }
  } catch (error) {
    problems.push({ rule: 'notice', file: 'scripts/selfcheck.mjs', line: 0, message: '署名检查失败：' + error.message });
  }
  try {
    const privacyPath = 'PRIVACY.md';
    /* listFiles() 只收源码类文件，Manifest 是 XML —— 必须自己找，否则权限集合恒为空（这个坑当场踩了） */
    const manifestPaths = execSync(
      "find . -name 'AndroidManifest.xml' -not -path './build/*' -not -path '*/build/*' -print",
      { encoding: 'utf8' },
    )
      .split('\n')
      .filter(Boolean);
    const permissions = new Set();
    let cleartext = false;
    for (const manifestPath of manifestPaths) {
      const text = readFileSync(manifestPath, 'utf8');
      for (const match of text.matchAll(/android\.permission\.[A-Z_]+/g)) permissions.add(match[0]);
      if (/usesCleartextTraffic\s*=\s*"true"/.test(text)) cleartext = true;
    }
    problems.push(
      ...checkPermissionDisclosure(
        [...permissions],
        cleartext,
        existsSync(privacyPath) ? readFileSync(privacyPath, 'utf8') : '',
      ),
    );
  } catch (error) {
    problems.push({ rule: 'permission-disclosure', file: 'scripts/selfcheck.mjs', line: 0, message: '权限披露检查失败：' + error.message });
  }
  try {
    /* 与 tools/audit.mjs ⑥ 同一套正则与阈值：两边必须永远列同一批文件 */
    const probeRe = /\b(dbg_[a-z_]+|probe_[a-z_]+|last_peak_|blocks_done_)\b/g;
    const probeFiles = [];
    for (const file of files) {
      if (!/\.(c|cpp|cc|h|hpp)$/.test(file.path)) continue;
      const ids = [...new Set(file.original.match(probeRe) || [])];
      const count = (file.original.match(probeRe) || []).length;
      if (count >= 4) probeFiles.push({ path: file.path, ids });
    }
    problems.push(
      ...checkProbeDecisions(probeFiles, existsSync('PROBES.md') ? readFileSync('PROBES.md', 'utf8') : ''),
    );
  } catch (error) {
    problems.push({ rule: 'probe-decisions', file: 'scripts/selfcheck.mjs', line: 0, message: '探针决策检查失败：' + error.message });
  }
  try {
    const manifests = execSync(
      "find . -name 'AndroidManifest.xml' -not -path './build/*' -not -path '*/build/*' -print",
      { encoding: 'utf8' },
    )
      .split('\n')
      .filter(Boolean);
    const allowsCleartext = manifests.some((path) =>
      /usesCleartextTraffic\s*=\s*"true"/.test(readFileSync(path, 'utf8')),
    );
    const kotlinText = files
      .filter((file) => file.path.endsWith('.kt'))
      .map((file) => file.original)
      .join('\n');
    problems.push(...checkCleartextGuard(allowsCleartext, kotlinText));
  } catch (error) {
    problems.push({ rule: 'cleartext-guard', file: 'scripts/selfcheck.mjs', line: 0, message: '明文守卫检查失败：' + error.message });
  }
  problems.push(...checkCmakeSources());
  problems.push(...checkDocsDrift());
  try {
    const roomsFile = 'core/player/src/main/java/com/yieyu/core/player/ReverbIr.kt';
    const fetchFile = 'scripts/fetch-ir.sh';
    if (existsSync(roomsFile) && existsSync(fetchFile)) {
      const roomAssets = [...readFileSync(roomsFile, 'utf8').matchAll(/"ir\/[^"]+\.wav"/g)]
        .map((m) => m[0].slice(1, -1));
      const manifestText = readFileSync(fetchFile, 'utf8');
      const start = manifestText.indexOf('MANIFEST="');
      const body = start < 0 ? '' : manifestText.slice(start + 10, manifestText.indexOf('"', start + 10));
      const manifest = [...body.matchAll(/[A-Za-z0-9._-]+\.wav/g)].map((m) => `ir/${m[0]}`);
      problems.push(...checkIrManifestParity(roomAssets, manifest));
    }
  } catch (error) {
    problems.push({ rule: 'ir-manifest', file: 'scripts/selfcheck.mjs', line: 0, message: '房间表对比失败：' + error.message });
  }

  for (const doc of DOC_FILES) {
    if (!existsSync(doc)) continue;
    problems.push(...checkMarkdownTables(doc, readFileSync(doc, 'utf8')));
  }
  problems.push(
    ...files
      .filter((f) => f.path.endsWith(".kt"))
      .flatMap((f) => checkShadowedVal(f.path, f.masked)),
  );
  problems.push(...checkNoAndroidInNativeMain(files));
  problems.push(...checkTestSignalPhase(files));
  problems.push(...checkShellGrepAlternation());
  problems.push(...checkConvDebugConsistency(files));
  problems.push(...checkMainThreadBlocking(files));
  problems.push(...checkUnbufferedDispatch(files));
  problems.push(...checkForbiddenApi(files));
  problems.push(...checkIrAssets());
  problems.push(...checkSessionEnableParity(files));
  problems.push(...checkNestedTypeRefs(files));
  problems.push(...checkEmulatorRetry(files));
  problems.push(...checkIrFetchPerAssembleJob(files));

  // 规则 44/45/46/47：以前只在 selftest 里出现过、主流程根本没调用（= 假的安全性）
  const sources = files.map((f) => ({ path: f.path, text: f.original }));
  problems.push(...checkMediaSessionServiceStarted(files));
  problems.push(...checkClassLiteralImports(files));
  problems.push(...checkEngineNotLeakedToUi(files));
  problems.push(...checkMediaSessionCallbackHome(files));
  // 注意：loadRepo 只加载 .kt/.cpp/.h/.yml/.sh，**不含 .md**。
  // 上一版把清单检查挂在 sources 上，本地跑永远是绿的（假的安全性，selftest 却全过）。
  // 这里必须自己读盘。
  problems.push(
    ...checkChecklistDanger(
      ['PROJECT.md']
        .filter((path) => existsSync(path))
        .map((path) => ({ path, text: readFileSync(path, 'utf8') })),
    ),
  );
  problems.push(...checkProbeOrphans(sources));
  problems.push(...checkPlayerVideoWallpaper(sources));
  problems.push(...checkAutoAdvanceWiring(sources));
  problems.push(...checkForegroundServiceGuard(sources));
  problems.push(...checkSettingsSheetStyle(sources));
  for (const file of files) {
    problems.push(...checkNoLibraryInternalApi(file.original, file.path));
    if (file.path.includes('core/player/') && !file.path.endsWith('ChannelGuard.kt')) {
      problems.push(...checkChannelGuard(file.original, file.path));
    }
  }
  try {
    const layoutDir = 'core/player/src/main/res/layout';
    const layouts = existsSync(layoutDir)
      ? readdirSync(layoutDir)
          .filter((name) => name.includes('notification'))
          .map((name) => ({ file: layoutDir + '/' + name, text: readFileSync(layoutDir + '/' + name, 'utf8') }))
      : [];
    const builderPath = 'core/player/src/main/java/com/yieyu/core/player/service/RemoteNotificationViews.kt';
    if (layouts.length > 0 && existsSync(builderPath)) {
      problems.push(...checkNotificationIds(layouts, readFileSync(builderPath, 'utf8')));
    }
    // 规则 48：媒体通知必须是系统 MediaStyle 标准件（自绘 RemoteViews 已删除）
    const providerPath = 'core/player/src/main/java/com/yieyu/core/player/service/YieyuMediaNotificationProvider.kt';
    if (existsSync(providerPath)) {
      problems.push(...checkMediaStyleNotification(readFileSync(providerPath, 'utf8')));
    }
  } catch (error) {
    problems.push({ rule: 'notification-ids', file: 'scripts/selfcheck.mjs', line: 0, message: '自绘通知检查失败：' + error.message });
  }




  // 规则 10：cpp 未进 CMake
  const cmake = files.find((f) => f.path.endsWith('cpp/CMakeLists.txt'));
  if (cmake) {
    for (const file of files.filter((f) => f.path.endsWith('.cpp') && f.path.includes('/cpp/'))) {
      const base = file.path.split('/').pop();
      if (!cmake.original.includes(base)) {
        problems.push({ rule: 'cmake-missing', file: file.path, line: 0, message: '没有加进 CMakeLists.txt，不会被编译' });
      }
    }
  }

  // 规则 11：工作流引用的脚本必须存在
  for (const file of files.filter((f) => f.path.endsWith('.yml'))) {
    for (const m of file.original.matchAll(/sh (scripts\/[\w.-]+\.sh)/g)) {
      if (!existsSync(m[1])) {
        problems.push({ rule: 'workflow-script', file: file.path, line: 0, message: `引用了不存在的脚本 ${m[1]}` });
      }
    }
  }

  // 规则 12：Kotlin external fun 必须有对应 JNI 符号
  const symbols = new Set();
  for (const file of files.filter((f) => f.path.endsWith('.cpp'))) {
    for (const m of file.original.matchAll(/Java_([A-Za-z0-9_]+)/g)) symbols.add(m[1]);
  }
  for (const file of files.filter((f) => f.path.endsWith('.kt'))) {
    if (!file.pkg) continue;
    const pkgPath = file.pkg.replace(/\./g, '_');
    const owners = [...file.masked.matchAll(/^(?:internal |private |public )*(?:class|object)\s+([A-Za-z_]\w*)/gm)].map((m) => m[1]);
    linesOf(file.masked).forEach((line, index) => {
      const m = line.match(/external\s+fun\s+([A-Za-z_]\w*)\s*\(/);
      if (!m) return;
      const expectedSuffix = `${pkgPath}_${owners[0] || ''}_${m[1]}`;
      const found = [...symbols].some((s) => s === expectedSuffix || s.endsWith(`_${m[1]}`) && s.includes(pkgPath));
      if (!found) {
        problems.push({
          rule: 'jni-missing',
          file: file.path,
          line: index + 1,
          message: `external fun ${m[1]} 在 cpp 里没有对应 JNI 符号（运行时才 UnsatisfiedLinkError）`,
        });
      }
    });
  }
  return problems;
}

/**
 * 规则 29：IR 资产的声道/采样率必须被卷积内核接受。
 *
 * 真实事故：13 个 IR 里有 3 个是 4 声道（含「大厅」bright-hall），
 * 而 `load_ir()` 只接受 1/2 声道 → 装载失败 → **静默回退算法混响**。
 * 界面上还是「大厅」，耳朵听到的是 Freeverb。这种"没报错但没生效"
 * 只有读 wav 头才能发现，所以做成规则：不依赖编译、不依赖真机。
 *
 * 接受集从 convolver.h 的条件里解析，改内核时规则自动跟着变。
 */
export function checkIrAssets(entries) {
  const problems = [];
  let allowed = [1, 2];
  let resamples = false;
  try {
    const src = readFileSync('core/native/src/main/cpp/dsp/convolver.h', 'utf8');
    const found = [...src.matchAll(/ir_channels\s*!=\s*(\d+)/g)].map((m) => Number(m[1]));
    if (found.length > 0) allowed = [...new Set(found)];
    // 内核自己能重采样，就不该再对 IR 采样率报警
    resamples = /resample\s*\(/.test(src);
  } catch {
    // 解析不到就按 1/2 声道：误报比漏报更容易被发现
  }


  const list = entries || listIrAssets();
  for (const entry of list) {
    if (!allowed.includes(entry.channels)) {
      problems.push({
        rule: 'ir-asset-mismatch',
        file: entry.path,
        line: 0,
        message: `${entry.channels} 声道会被 load_ir 拒绝 → 静默回退算法混响（内核只接受 ${allowed.join('/')} 声道）`,
      });
    }
    if (!resamples && entry.sampleRate && entry.sampleRate !== 44100) {

      problems.push({
        rule: 'ir-asset-mismatch',
        file: entry.path,
        line: 0,
        message: `IR 采样率 ${entry.sampleRate} ≠ 44100，内核不做重采样 → 房间尺寸与音色偏`,
      });
    }
  }
  return problems;
}

/** 读 assets/ir/*.wav 的 fmt 头（只读前 64 字节，别把二进制读进内存） */
function listIrAssets() {
  const dir = 'app/src/main/assets/ir';
  const out = [];
  let names = [];
  try {
    names = readdirSync(dir).filter((n) => n.endsWith('.wav'));
  } catch {
    return out;
  }
  for (const name of names) {
    const path = `ir/${name}`;
    try {
      const fd = openSync(`${dir}/${name}`, 'r');
      const buffer = Buffer.alloc(64);
      readSync(fd, buffer, 0, 64, 0);
      closeSync(fd);
      const at = buffer.indexOf('fmt ');
      if (at < 0) continue;
      out.push({
        path,
        channels: buffer.readUInt16LE(at + 10),
        sampleRate: buffer.readUInt32LE(at + 12),
      });
    } catch {
      continue;
    }
  }
  return out;
}

/**
 * 规则 30：会话层打开某内核时，必须同时打开内核自己的开关。
 *
 * 真实事故：`yieyu_session_set_hrtf` 只把 `session->hrtf_enabled` 设成 1，
 * 没调 `yieyu_hrtf_set_enabled(core, 1)`。内核那一层仍是"关=直通"，
 * 于是 hrtfReady=true、界面显示已开启，**一个块都没渲染**。
 * 仪器测试里的读数：hrtfDebug = 1, 0, 0, 0（可用=1，渲染块数=0）。
 * 这类"假的开着"只能靠交叉检查，所以固化成规则。
 */
const CORE_ENABLE_NAME = {
    hrtf: 'hrtf',
    vinyl: 'vinyl',
    eq: 'eq31',      // 均衡器的 C 侧叫 eq31
    reverb: 'reverb',
    surround: 'surround',
    conv: 'conv',
};

export function checkSessionEnableParity(files) {
  const problems = [];
  const target = files.find((f) => f.path.endsWith('cpp/audio_session.cpp'));
  if (!target) return problems;
  const text = target.masked;
  const lines = linesOf(text);
  for (const [flag, core] of Object.entries(CORE_ENABLE_NAME)) {
    const assignments = [];
    lines.forEach((line, index) => {
      if (new RegExp(`session->${flag}_enabled\\s*=\\s*1`).test(line)) assignments.push(index + 1);
    });
    if (assignments.length === 0) continue;
    const hasEnable = new RegExp(`yieyu_${core}_set_enabled\\s*\\(`).test(text);
    if (!hasEnable) {
      problems.push({
        rule: 'core-enable-parity',
        file: target.path,
        line: assignments[0],
        message: `打开了 ${flag}_enabled，但没有调用 yieyu_${core}_set_enabled(...)：内核仍是直通（"假的开着"）`,
      });
    }
  }
  return problems;
}

/**
 * 规则 28：禁用"看起来该有、其实不存在"的 API。


 *
 * 为什么需要这条：`player.currentMetadata` 这种写法**语法完全合法**，
 * Kotlin 编译器要到编译期才报 `Unresolved reference`，而我本地没有 JDK/Gradle，
 * 只能等 CI 跑 3~5 分钟才知道。一个字母的代价是一整轮排队。
 * 所以把踩过的符号写进表里，本地零成本拦掉。
 *
 * 只放"确证不存在"的符号；拿不准的宁可不放——误报会让我习惯性忽略规则。
 */
const FORBIDDEN_APIS = [
  {
    pattern: /\.currentMetadata\b/,
    reason:
      'media3 的 Player 没有 currentMetadata（CI 报 Unresolved reference）；' +
      '改用 player.currentMediaItem?.mediaMetadata',
  },
  {
    pattern: /\bMediaMetadata\.Builder\(\)\s*\.setTitle\(/,
    reason: 'MediaMetadata.Builder 没有 setTitle；用 setTitleCharSequence 或 setTitle(CharSequence) 前先确认签名',
  },
];

export function checkForbiddenApi(files) {
  const problems = [];
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const lines = linesOf(file.masked);
    for (const rule of FORBIDDEN_APIS) {
      lines.forEach((line, index) => {
        if (!rule.pattern.test(line)) return;
        problems.push({
          rule: 'forbidden-api',
          file: file.path,
          line: index + 1,
          message: rule.reason,
        });
      });
    }
  }
  return problems;
}

/**
 * 规则 31：Kotlin 块注释里出现「星号加斜杠」—— 注释会嵌套，一个收尾关不回来
 *
 * 真实事故（2026-11-30，CI #441 一次红掉四个 job）：
 * KDoc 里拿 app/src/main/assets/ir/*.wav 当通配符写。星号加斜杠在注释内部
 * 又开了一层注释；Kotlin 的块注释是可嵌套的，于是整个文档注释把后面的代码
 * 一起吃掉，编译器只在文件末尾报 "ReverbIr.kt:43:1 Unclosed comment"——
 * 那个行号跟真正出问题的地方毫无关系，翻代码只会越看越懵。
 *
 * 讽刺的是：我自己写这条规则的注释时也犯了同一个错（注释里写了收尾符号），
 * 当场把 selfcheck.mjs 本身弄崩——同一个坑半天内踩两次。
 *
 * 为什么规则 4（括号平衡）抓不到：它跑在脱敏文本上，而被吃掉的代码
 * 在脱敏后就是一片空白，括号依旧平衡。注释被吞，正是它安静的原因。
 */
export function checkKotlinNestedComment(path, original) {
  if (!path.endsWith('.kt') && !path.endsWith('.kts')) return [];
  const problems = [];
  let index = 0;
  let line = 1;
  let depth = 0;
  let openLine = 0;
  while (index < original.length) {
    const char = original[index];
    if (char === '\n') {
      line++;
      index++;
      continue;
    }
    if (depth > 0) {
      if (original.startsWith('/*', index)) {
        problems.push({
          rule: 'kotlin-nested-comment',
          file: path,
          line,
          message: '块注释里又出现 /* （Kotlin 注释可嵌套）：别在注释里写通配符，改成文字描述',
        });
        depth++;
        index += 2;
        continue;
      }
      if (original.startsWith('*/', index)) {
        depth--;
        index += 2;
        continue;
      }
      index++;
      continue;
    }
    if (original.startsWith('//', index)) {
      const end = original.indexOf('\n', index);
      index = end < 0 ? original.length : end;
      continue;
    }
    if (original.startsWith('/*', index)) {
      depth = 1;
      openLine = line;
      index += 2;
      continue;
    }
    if (original.startsWith('\"\"\"', index)) {
      const end = original.indexOf('\"\"\"', index + 3);
      const segment = original.slice(index, end < 0 ? original.length : end + 3);
      line += (segment.match(/\n/g) ?? []).length;
      index = end < 0 ? original.length : end + 3;
      continue;
    }
    if (char === '\"' || char === "'") {
      let cursor = index + 1;
      while (cursor < original.length && original[cursor] !== char) {
        if (original[cursor] === '\\') cursor++;
        if (original[cursor] === '\n') break;
        cursor++;
      }
      index = cursor + 1;
      continue;
    }
    index++;
  }
  if (depth !== 0) {
    problems.push({
      rule: 'kotlin-nested-comment',
      file: path,
      line: openLine,
      message: '块注释没有闭合（最常见原因：注释正文里有 /*）',
    });
  }
  return problems;
}
/**
 * 规则 43：Manifest 允许明文流量时，代码里必须有默认拦截的守卫（安全姿势不许回退）。
 *
 * 背景：为了支持免证书的自建网关，Manifest 保留 usesCleartextTraffic="true"。
 * 这是个"能力"，不是"许可"——真正的许可由设置里的开关决定，默认关闭。
 * 有三处一起成立才算守住，任何一处被顺手改掉都不会编译失败，只会静默变危险：
 *   ① 领域接口默认 `allowCleartext(): Boolean = false`
 *   ② 存在拦截器且抛出可读错误（CleartextGuardInterceptor）
 *   ③ OkHttp 构建时真的挂上它（NetworkModule 里 addInterceptor）
 */
export function checkCleartextGuard(manifestCleartext, kotlinText) {
  const problems = [];
  if (!manifestCleartext) return problems;
  const text = kotlinText || '';
  const demand = (ok, message) => {
    if (!ok) problems.push({ rule: 'cleartext-guard', file: 'core/network', line: 0, message });
  };
  demand(
    /fun allowCleartext\(\): Boolean = false/.test(text),
    'Manifest 允许明文流量，但设置项默认值不是 false（默认放行 http = 直链可被替换）',
  );
  demand(
    /class CleartextGuardInterceptor/.test(text) && /shouldBlock\(/.test(text),
    'Manifest 允许明文流量，但找不到 CleartextGuardInterceptor / CleartextPolicy.shouldBlock（没有守门人）',
  );
  demand(
    /addInterceptor\(CleartextGuardInterceptor/.test(text),
    '拦截器写了但没挂到 OkHttp 上（等于摆着看的门）',
  );
  return problems;
}

/**
 * 规则 42：诊断探针必须有决策记录（P6 清理不许凭印象）。
 *
 * 事故背景：探针是"排查时救命、收尾时碍眼"的东西。
 * 没有决策记录时有两种后果，都很难看：
 *   ① 一刀删光 → 下次"没声音"又要从零重加，白烧一整轮
 *   ② 一个不删 → 内部结构常年暴露在接口里，release 包带着一堆 dbg_ 字段
 * 所以要求：被审计 ⑥ 列出来的每个探针标识符，都必须在 PROBES.md 有"保留/开关化/改名/删除"的决定。
 *
 * 判据：与 tools/audit.mjs 完全同一套（同正则、同阈值 ≥4），
 * 这样"审计列出来的"和"规则要求的"永远是同一批，不会各自漂移。
 */
export function checkProbeDecisions(probeFiles, probesText) {
  const problems = [];
  const text = probesText || '';
  if (probeFiles.length > 0 && !text) {
    problems.push({
      rule: 'probe-decisions',
      file: 'PROBES.md',
      line: 0,
      message: '有探针文件但没有 PROBES.md：P6 清理会变成拍脑袋',
    });
    return problems;
  }
  for (const file of probeFiles) {
    for (const id of file.ids) {
      if (!text.includes(id)) {
        problems.push({
          rule: 'probe-decisions',
          file: file.path,
          line: 0,
          message: '探针 ' + id + ' 没有在 PROBES.md 里的决定（保留/开关化/改名/删除）',
        });
      }
    }
  }
  return problems;
}

/**
 * 规则 41：Manifest 里每个权限都必须在 PRIVACY.md 的**权限表**里有解释（发布合规）。
 *
 * 事故背景：加权限是最容易"顺手就做"的事——为了一行锁屏保活加 WAKE_LOCK，
 * 为了弹通知加 POST_NOTIFICATIONS。代码没人反对，但商店审核和用户看到的是
 * 一个"申请了六七个权限却说不清为什么"的应用。这类问题同样不会让测试变红。
 *
 * 为什么只认"表格行"：PRIVACY.md 里还有一段"我们没有申请这些权限"的说明，
 * 那段文字会把 CAMERA/READ_MEDIA_AUDIO 之类名字都写进去。若按"全文出现"判定，
 * 偷偷加一个媒体读取权限也不会报（这个漏洞在实现时当场被负向用例抓住）。
 * 所以只认 ## 三 节里以 | 开头的表格行：表格才是"用途 + 降级"的正式披露位置。
 */
export function checkPermissionDisclosure(manifestPermissions, manifestCleartext, privacyText) {
  const problems = [];
  const text = privacyText || '';
  if (!text) {
    problems.push({
      rule: 'permission-disclosure',
      file: 'PRIVACY.md',
      line: 0,
      message: '缺少隐私与权限说明文件（申请了权限就必须说明用途）',
    });
    return problems;
  }

  const sectionStart = text.search(/^##\s*三/m);
  const sectionEnd = sectionStart >= 0 ? text.slice(sectionStart + 3).search(/^##\s/m) : -1;
  const section =
    sectionStart >= 0
      ? sectionEnd >= 0
        ? text.slice(sectionStart, sectionStart + 3 + sectionEnd)
        : text.slice(sectionStart)
      : '';
  const rows = section.split('\n').filter((line) => line.trim().startsWith('|'));

  const hasPermission = (name) => {
    const short = name.split('.').pop();
    return rows.some((row) => row.includes(name) || new RegExp('\\b' + short + '\\b').test(row));
  };

  for (const name of manifestPermissions) {
    if (!hasPermission(name)) {
      problems.push({
        rule: 'permission-disclosure',
        file: 'PRIVACY.md',
        line: 0,
        message: 'Manifest 申请了 ' + name.split('.').pop() + '，但权限表里没有它的用途与降级行为',
      });
    }
  }

  const documented = new Set();
  for (const row of rows) for (const match of row.match(/android\.permission\.[A-Z_]+/g) || []) documented.add(match);
  for (const name of documented) {
    if (!manifestPermissions.includes(name)) {
      problems.push({
        rule: 'permission-disclosure',
        file: 'PRIVACY.md',
        line: 0,
        message: '权限表写了 ' + name + '，但 Manifest 里没有（文档与实现不符）',
      });
    }
  }

  if (manifestCleartext && !/usesCleartextTraffic|明文流量/.test(text)) {
    problems.push({
      rule: 'permission-disclosure',
      file: 'PRIVACY.md',
      line: 0,
      message: '开了 usesCleartextTraffic 却没写明文流量风险说明',
    });
  }
  return problems;
}

/**
 * 规则 40：用到第三方素材就必须有署名文件，且清单逐个覆盖（发布合规）。
 *
 * 事故背景：IR 是 OpenAIR 的 CC BY 3.0 素材，早期只在 fetch 脚本注释里写了一句出处，
 * 仓库里没有署名文件——CC BY 的署名义务是"分发时可见"，写在注释里等于没有。
 * 这类错误不会让任何测试变红，只会在上架/被投诉时炸。
 *
 * 判据：
 *   ① IR 清单（scripts/fetch-ir.sh 的 MANIFEST）里每个 wav 都必须在 NOTICE-ir.txt 出现
 *   ② NOTICE-steamaudio.txt 必须存在且写明 Apache License 2.0
 *   ③ NOTICE-ir.txt 必须写明 CC BY 3.0
 * 不校验作者姓名：署名信息不全时宁可写"待补"，也不编造（见文件里的补充说明）。
 */
export function checkNoticeCoverage(irNotice, steamNotice, manifestNames) {
  const problems = [];
  const irText = irNotice || '';
  const steamText = steamNotice || '';
  if (!irText) {
    problems.push({
      rule: 'notice',
      file: 'NOTICE-ir.txt',
      line: 0,
      message: '缺少 IR 署名文件：分发 CC BY 素材必须有可见署名',
    });
  } else {
    if (!/CC BY 3\.0|CC-BY-3\.0|Creative Commons Attribution 3\.0/.test(irText)) {
      problems.push({
        rule: 'notice',
        file: 'NOTICE-ir.txt',
        line: 0,
        message: 'IR 署名文件没写明许可证 CC BY 3.0',
      });
    }
    for (const name of manifestNames) {
      if (!irText.includes(name)) {
        problems.push({
          rule: 'notice',
          file: 'NOTICE-ir.txt',
          line: 0,
          message: '清单里的 ' + name + ' 没有出现在署名文件里（加了 IR 没写署名）',
        });
      }
    }
  }
  if (!steamText) {
    problems.push({
      rule: 'notice',
      file: 'NOTICE-steamaudio.txt',
      line: 0,
      message: '缺少 Steam Audio 署名文件（Apache-2.0 要求随分发保留）',
    });
  } else if (!/Apache License, Version 2\.0|Apache-2\.0/.test(steamText)) {
    problems.push({
      rule: 'notice',
      file: 'NOTICE-steamaudio.txt',
      line: 0,
      message: 'Steam Audio 署名文件没写明 Apache License 2.0',
    });
  }
  return problems;
}

/**
 * 规则 39：同名宏只能在仓库里定义一次（CI #454）。
 *
 * 真实事故：YIEYU_LOSSLESS_SLOTS 在 dsp/lossless_probe_abi.h 里是 8，
 * audio_engine.h 里又写了 6。两个翻译单元各看到不同的值：
 * JNI 按 6 开栈数组、内核按 8 回填 → 越界写坏栈，仪器测试进程直接崩；
 * 同时 Kotlin 因为返回值 6 不等于 8，界面一直显示“-”。
 * 编译不报错，只有仪器测试报“进程崩了”，查起来非常绕。
 *
 * 判据：同名宏在两个文件里取值不同 → 失败。
 * 同值重复不拦（老代码里常见），include 守卫和每 TU 各自的 LOG_TAG 也放过。
 */
export function checkDuplicateMacroDefines(files) {
  const problems = [];
  const perFileLocal = new Set(['LOG_TAG', 'NDEBUG', 'CL_TARGET_OPENCL_VERSION']);
  const seen = new Map();
  for (const file of files) {
    if (!/\.(c|cpp|cc|h|hpp)$/.test(file.path)) continue;
    const lines = file.original.split('\n');
    /* 条件编译栈：只把"有 #else/#elif 的条件块"算成互斥分支。
     * 为什么不按"深度 > 0"一刀切：**include 守卫本身就是 #ifndef/#endif**，
     * 一刀切会让几乎所有头文件里的宏都豁免，规则 39 直接变成哑巴（这个坑我当场踩了一次）。
     * 有 #else 才是真互斥——Steam Audio 的 IPLAPI / IPL_NUM_BANDS 正是这种形状（CI #456）。 */
    const stack = [];
    lines.forEach((line, index) => {
      const directive = /^\s*#\s*(if|ifdef|ifndef|elif|else|endif)\b/.exec(line);
      if (directive) {
        const kind = directive[1];
        if (kind === 'if' || kind === 'ifdef' || kind === 'ifndef') stack.push(false);
        else if (kind === 'elif' || kind === 'else') {
          if (stack.length > 0) stack[stack.length - 1] = true;
        } else if (kind === 'endif') stack.pop();
        return;
      }
      if (stack.some((hasAlternative) => hasAlternative)) return; /* 互斥分支，不比较 */
      const match = /^\s*#\s*define\s+([A-Z][A-Z0-9_]{3,})\s+(.+?)\s*$/.exec(line);
      if (!match) return;
      const name = match[1];
      const value = match[2].replace(/\/\/.*$/, '').trim();
      if (/(_H|_H_|_HPP)$/.test(name) || perFileLocal.has(name)) return;
      if (!seen.has(name)) seen.set(name, []);
      seen.get(name).push({ file: file.path, line: index + 1, value });
    });
  }
  for (const [name, places] of seen) {
    if (places.length < 2) continue;
    const values = new Set(places.map((place) => place.value));
    if (values.size < 2) continue;
    const where = places.map((place) => place.file + ':' + place.line + '=' + place.value).join(' / ');
    for (const place of places) {
      problems.push({
        rule: 'macro-duplicate',
        file: place.file,
        line: place.line,
        message: name + ' 在多个文件里定义且取值不同（' + where + '）；两个 TU 会看到不同的值，后果是越界写或永远不相等',
      });
    }
  }
  return problems;
}

/**
 * 规则 44：探针不许"孤儿"——记了就一定有人读。
 *
 * 真实教训：这项目里已经出现过两次"探针写了没人看"的情况，
 * 加的时候以为能定位问题，真出事时导出里根本没有那一节，等于白记。
 * 规则口径：core 下任何名为 *Probe.kt 的文件，它的对象名必须在本文件之外被引用。
 */
/**
 * 规则 45：自绘通知引用的控件 id，必须在布局里真实存在。
 *
 * 为什么这条规则值钱：RemoteViews 的 id 写错**不会**在编译期报错，
 * 编译、单测、静态检查全都过，一直到真机通知栏 inflate 时才炸——
 * 表现是"通知消失"或系统提示"某应用的通知无法显示"。
 * 这是本项目最贵的一类错误：CI 全绿但用户看不到通知。
 *
 * 口径：
 * - 自绘代码里出现的 R.id.X 必须存在于本模块的每个布局中
 * - 只有展开态才有的控件（进度、收藏）列进白名单，必须且只能出现在 expanded 布局
 */
/**
 * 规则 46：不许用 media3 的"按键桥"内部 API。
 *
 * 真实事故（CI #462）：自绘通知要 PendingIntent，我用了
 * `MediaButtonReceiver.buildMediaButtonPendingIntent`——看着像公开 API，
 * 实际是库内部实现，编译直接 "Unresolved reference"。
 * 这类引用**本地没有编译器就发现不了**，又是一轮 5 分钟 CI。
 *
 * 现在改成自己模块里的显式广播（NotificationActionReceiver），只依赖 Android 自带 API。
 * 规则口径：源码里出现这些库内部符号就失败，连注释里写也不行（避免下次照着抄）。
 */
/**
 * 规则 47：通知渠道必须经过 ChannelGuard，不许直接 createNotificationChannel。
 *
 * 真实教训：安卓 12+ 用户可以把某个渠道关成"无"，而**已存在渠道的 importance
 * 程序改不回来**——直接 createNotificationChannel 对已关死的渠道是空操作。
 * 结果就是"歌在放、代码全对、通知栏永远空着"，而且没有任何报错。
 *
 * 口径：core/player 里除 ChannelGuard.kt 之外出现 createNotificationChannel( 就失败。
 */
export function checkChannelGuard(sourceText, label) {
  const problems = [];
  if (!sourceText.includes('createNotificationChannel(')) return problems;
  problems.push({
    rule: 'channel-guard',
    file: label || '?',
    line: 0,
    message: '不许直接建渠道：走 ChannelGuard.ensure(...)，否则渠道被关死后永远不显示通知',
  });
  return problems;
}

export function checkNoLibraryInternalApi(sourceText, label) {
  const banned = ['buildMediaButtonPendingIntent', 'MediaButtonReceiver'];
  const problems = [];
  for (const name of banned) {
    if (sourceText.includes(name)) {
      problems.push({
        rule: 'lib-internal-api',
        file: label || '?',
        line: 0,
        message: name + ' 是 media3 库内部 API，跨版本会编译不过；用自己模块的显式广播',
      });
    }
  }
  return problems;
}

export function checkNotificationIds(layouts, builderText) {
  const problems = [];
  if (!layouts || layouts.length === 0 || !builderText) return problems;
  const expandedOnly = new Set(['yieyu_progress', 'yieyu_favorite']);

  const idsOf = (text) => new Set(Array.from(text.matchAll(/@\+id\/(\w+)/g)).map((m) => m[1]));
  const layoutIds = layouts.map((layout) => ({
    file: layout.file,
    expanded: /expanded/.test(layout.file),
    ids: idsOf(layout.text),
  }));
  const referenced = Array.from(new Set(Array.from(builderText.matchAll(/R\.id\.(\w+)/g)).map((m) => m[1])));

  for (const id of referenced) {
    const holders = layoutIds.filter((layout) => layout.ids.has(id));
    if (holders.length === 0) {
      problems.push({
        rule: 'notification-ids',
        file: layouts[0].file,
        line: 0,
        message: 'R.id.' + id + ' 在任何布局里都不存在——真机 inflate 会崩，通知直接不显示',
      });
      continue;
    }
    if (expandedOnly.has(id)) {
      const wrong = holders.filter((layout) => !layout.expanded);
      if (wrong.length > 0) {
        problems.push({
          rule: 'notification-ids',
          file: wrong[0].file,
          line: 0,
          message: id + ' 只应出现在展开态布局（紧凑态没有它）',
        });
      }
      const missing = layoutIds.filter((layout) => layout.expanded && !layout.ids.has(id));
      if (missing.length > 0) {
        problems.push({
          rule: 'notification-ids',
          file: missing[0].file,
          line: 0,
          message: '展开态缺少 ' + id + '，但自绘代码会往里写数据',
        });
      }
      continue;
    }
    for (const layout of layoutIds) {
      if (!layout.ids.has(id)) {
        problems.push({
          rule: 'notification-ids',
          file: layout.file,
          line: 0,
          message: '布局缺少 ' + id + '，但自绘代码会往里写数据（inflate 后为 null 会崩）',
        });
      }
    }
  }
  return problems;
}

/**
 * 规则 48：媒体通知必须是系统 MediaStyle 标准件，不许自绘 RemoteViews。
 *
 * 真实教训：旧自绘版式用 setCustomContentView + setStyle(null) 顶掉
 * MediaStyle，锁屏/状态栏拿到写死深蓝底的普通通知，与系统深浅色、
 * 动态取色、Android 13+ 媒体面板全部脱节，展开态进度/收藏恒隐藏。
 * 系统模板处理了大封面/紧凑三动作/进度插值/锁屏排版，数据喂对即可。
 * 口径：Provider 必须含 MediaStyle+紧凑三动作+大图+锁屏可见+colorized
 * +单色小图标，且不得出现自绘入口与系统旧 ic_media 图标（注释不算）。
 */
export function checkMediaStyleNotification(sourceText) {
  const problems = [];
  const code = sourceText
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/^\s*\/\/.*$/gm, '');
  const required = [
    'MediaStyleNotificationHelper.MediaStyle',
    'setShowActionsInCompactView(0, 1, 2)',
    'setLargeIcon',
    'VISIBILITY_PUBLIC',
    'setColorized(true)',
    'ic_notification_music_note',
  ];
  const banned = ['setCustomContentView', 'setCustomBigContentView', 'android.R.drawable.ic_media_'];
  for (const token of required) {
    if (!code.includes(token)) {
      problems.push({
        rule: 'media-style-notification',
        file: 'core/player/src/main/java/com/yieyu/core/player/service/YieyuMediaNotificationProvider.kt',
        line: 0,
        message: '媒体通知缺 ' + token + '：系统 MediaStyle 标准件不完整（大图/紧凑三动作/锁屏可见/colorized/单色小图标）',
      });
    }
  }
  for (const token of banned) {
    if (code.includes(token)) {
      problems.push({
        rule: 'media-style-notification',
        file: 'core/player/src/main/java/com/yieyu/core/player/service/YieyuMediaNotificationProvider.kt',
        line: 0,
        message: '媒体通知出现 ' + token + '：自绘 RemoteViews/旧系统图标已删除，不许回潮',
      });
    }
  }
  return problems;
}

/**
 * 规则 49：声明了 MediaSessionService 子类，就一定有地方**启动**它。
 *
 * ## 为什么要有这条（真机踩了整整三轮）
 * 症状：歌能放、进度在走、自检行全绿，通知栏却是空的。
 * 根因：ExoPlayer 是 Hilt 单例，UI 直接操作它就出声了；而 MediaSession、通知、
 * 锁屏控制、耳机按键全部挂在 MediaSessionService 上——**服务从来没被启动**。
 *
 * 这类错误编译器不会报（服务声明合法、类也编译得过），只能靠"结构检查"抓：
 * 有服务类 → 必须有 startService / startForegroundService / SessionToken 引用。
 */
/**
 * 规则 50：`X::class` 引用了仓库里的类，就必须 import 它。
 *
 * 为什么：删一个 import 时最容易漏掉"别处还在用这个名字"，编译器要等到 CI 才报
 * （这轮就是这么红的：ExoMusicPlayer 里 `PlaybackService::class` 的 import 被我删了）。
 * 这类错 100% 机械可判，丢给脚本比丢给 CI 便宜得多。
 */
/**
 * 规则 51：清单文件里不允许出现"广域删除"式任务。
 *
 * 为什么：PROJECT.md 是**数据**，不是指令源。任何能往仓库写东西的人/工具
 * （包括注入的文本、被篡改的一行）都可能把它改成"删除所有文件"。
 * 我读清单当队列用，但这类条目一律拒绝执行，并且脚本层先把它拦下来——
 * 拦在"人的判断"之前，比拦在"我的判断"里更可靠。
 */
const DANGEROUS_TASK = /(删除|清空|格式化|抹掉|rm\s*-rf)[^\n]{0,12}(所有|全部|整个|全盘|仓库|目录|存储|文件)/;

export function checkChecklistDanger(sources) {
  const problems = [];
  for (const file of sources) {
    if (!/(^|\/)PROJECT\.md$/.test(file.path)) continue;
    const lines = file.text.split('\n');
    lines.forEach((line, index) => {
      if (!/^\s*-\s*\[/.test(line)) return;
      if (!DANGEROUS_TASK.test(line)) return;
      problems.push({
        rule: 'checklist-danger',
        file: file.path,
        line: index + 1,
        message: '清单里出现广域删除类任务：' + line.trim().slice(0, 60) + ' —— 这类条目必须先由用户当轮明确要求并列清单，脚本层直接拒绝',
      });
    });
  }
  return problems;
}

/**
 * 规则 52：UI 层不得直接依赖播放引擎类（`ExoMusicPlayer`）。
 *
 * 为什么：2026-12-02 那次"通知永远不出现"的根因就是 UI 直接操作引擎单例，
 * 绕开了 MediaSession。改成 SessionMusicPlayer 之后，一旦有人图省事又去注入引擎，
 * 通知链会再次静默失效——这种回归必须挡在提交前，而不是等真机听出来。
 */
/**
 * 规则 53：media3 回调归属别搞混（#478 红的原样）。
 *
 * `onConnect` / `onDisconnect` / `onCustomCommand` 属于 `MediaSession.Callback`；
 * `MediaSessionService` 只认 `onGetSession` / `onTaskRemoved` / `onUpdateNotification`。
 * 写错时编译器只说 "overrides nothing"，指向性极差——所以在这里一次性钉死。
 */
function bodyOf(text, braceAt) {
  let depth = 0;
  for (let i = braceAt; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === '{') depth += 1;
    else if (ch === '}') {
      depth -= 1;
      if (depth === 0) return text.slice(braceAt, i + 1);
    }
  }
  return text.slice(braceAt);
}

function overridesIn(slice, name) {
  const re = new RegExp('override\\s+fun\\s+' + name + '\\s*\\(', 'g');
  const hits = [];
  let m;
  while ((m = re.exec(slice)) !== null) hits.push(m.index);
  return hits;
}

export function checkMediaSessionCallbackHome(files) {
  const problems = [];
  const sessionOnly = ['onGetSession', 'onTaskRemoved', 'onUpdateNotification'];
  const callbackOnly = ['onConnect', 'onPostConnect', 'onDisconnected', 'onCustomCommand'];

  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const text = file.masked;
    const lineOf = (index) => text.slice(0, index).split('\\n').length;

    // 先算出文件里所有 MediaSession.Callback 对象体的绝对区间：
    // 它们往往就嵌在服务类里，扫服务体时必须跳过，否则会把合法的 onConnect 误报
    const cbRanges = [];
    {
      const scan = /MediaSession\.Callback\s*\{/g;
      let hit;
      while ((hit = scan.exec(text)) !== null) {
        const brace = text.indexOf('{', hit.index);
        if (brace < 0) continue;
        cbRanges.push([brace, brace + bodyOf(text, brace).length]);
      }
    }
    const insideCallback = (abs) => cbRanges.some(([a, b]) => abs >= a && abs < b);

    // 服务类体：只在这个范围里看，且跳过内嵌的 Callback 对象
    const serviceDecl = /class\s+[A-Z]\w*[^{]*:\s*MediaSessionService\s*\(/.exec(text);
    if (serviceDecl) {
      const brace = text.indexOf('{', serviceDecl.index);
      const slice = brace >= 0 ? bodyOf(text, brace) : '';
      for (const name of callbackOnly) {
        for (const offset of overridesIn(slice, name)) {
          if (insideCallback(brace + offset)) continue;
          problems.push({
            rule: 'media3-callback-home',
            file: file.path,
            line: lineOf(brace + offset),
            message: name + ' 属于 MediaSession.Callback，不在 MediaSessionService 上（要用 setCallback 挂）',
          });
        }
      }
    }

    // 3) 拼写陷阱：media3 的方法是 onDisconnected，不是 onDisconnect（#479 就死在一个 d 上）
    const cbTypo = /MediaSession\.Callback\s*\{/g;
    let typoHit;
    while ((typoHit = cbTypo.exec(text)) !== null) {
      const brace = text.indexOf('{', typoHit.index);
      if (brace < 0) continue;
      const slice = bodyOf(text, brace);
      for (const offset of overridesIn(slice, 'onDisconnect')) {
        problems.push({
          rule: 'media3-callback-home',
          file: file.path,
          line: lineOf(brace + offset),
          message: 'media3 里叫 onDisconnected（多个 d）：写成 onDisconnect 会 overrides nothing',
        });
      }
    }
    // Callback 对象体：反过来查服务专属回调
    const cbRe = /MediaSession\.Callback\s*\{/g;
    let cb;
    while ((cb = cbRe.exec(text)) !== null) {
      const brace = text.indexOf('{', cb.index);
      const slice = brace >= 0 ? bodyOf(text, brace) : '';
      for (const name of sessionOnly) {
        for (const offset of overridesIn(slice, name)) {
          problems.push({
            rule: 'media3-callback-home',
            file: file.path,
            line: lineOf(brace + offset),
            message: name + ' 属于 MediaSessionService，不在 Session.Callback 上',
          });
        }
      }
    }
  }
  return problems;
}export function checkEngineNotLeakedToUi(files) {
  const problems = [];
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    // 路径可能是 './core/player/...'：先归一，否则"内核自己的用法"会被误报
    const rel = file.path.replace(/^\.\//, '');
    if (rel.startsWith('core/player/')) continue;
    const re = /\bExoMusicPlayer\b/g;
    let m;
    while ((m = re.exec(file.masked)) !== null) {
      const line = file.masked.slice(0, m.index).split('\n').length;
      problems.push({
        rule: 'engine-leak',
        file: file.path,
        line,
        message: 'UI 层直接依赖 ExoMusicPlayer：只能注入 MusicPlayer（否则又绕开 MediaSession，通知会静默失效）',
      });
    }
  }
  return problems;
}

export function checkClassLiteralImports(files) {
  const index = new Map();
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const pkg = (file.masked.match(/^package\s+([\w.]+)/m) || [])[1] || '';
    const re = /^(?:public |internal |private |abstract |open |sealed |data |enum |annotation )*(?:class|object|interface)\s+([A-Z]\w*)/gm;
    let m;
    while ((m = re.exec(file.masked)) !== null) {
      if (!index.has(m[1])) index.set(m[1], pkg);
    }
  }

  const problems = [];
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const pkg = (file.masked.match(/^package\s+([\w.]+)/m) || [])[1] || '';
    const imports = new Set(
      [...file.masked.matchAll(/^import\s+([\w.]+)/gm)].map((m) => m[1]),
    );
    const wildcards = [...imports].filter((i) => i.endsWith('.*')).map((i) => i.slice(0, -1));
    const seen = new Set();
    const re = /\b([A-Z]\w*)::class\b/g;
    let m;
    while ((m = re.exec(file.masked)) !== null) {
      const name = m[1];
      if (seen.has(name)) continue;
      seen.add(name);
      const declPkg = index.get(name);
      if (declPkg === undefined || declPkg === pkg) continue;
      if (imports.has(declPkg + '.' + name)) continue;
      if (wildcards.some((w) => declPkg === w || declPkg.startsWith(w + '.'))) continue;
      const line = file.masked.slice(0, m.index).split('\n').length;
      problems.push({
        rule: 'class-literal-import',
        file: file.path,
        line,
        message: name + '::class 未 import（应导入 ' + declPkg + '.' + name + '）：删 import 时最容易漏，编译期才报',
      });
    }
  }
  return problems;
}

export function checkMediaSessionServiceStarted(files) {
  const problems = [];
  for (const file of files) {
    if (!file.path.endsWith('.kt')) continue;
    const match = file.masked.match(/class\s+(\w+)\s*:\s*MediaSessionService\s*\(\s*\)/);
    if (!match) continue;
    const name = match[1];
    const started = files.some((other) => {
      if (!other.path.endsWith('.kt')) return false;
      const text = other.original;
      const buildsIntent = text.includes(name + '::class');
      const starts = /startService|startForegroundService|SessionToken/.test(other.masked);
      return buildsIntent && starts;
    });
    if (!started) {
      problems.push({
        rule: 'mediasession-service-started',
        file: file.path,
        line: 0,
        message:
          '声明了 ' + name + '（MediaSessionService）但没有任何地方 startService/SessionToken 拉起它：' +
          '通知栏、锁屏控制、耳机按键永远都不会出现',
      });
    }
  }
  return problems;
}

export function checkProbeOrphans(files) {
  const problems = [];
  for (const file of files) {
    const match = file.path.match(/\/([A-Za-z0-9]+Probe)\.kt$/);
    if (!match) continue;
    const name = match[1];
    const readers = files.filter((f) => f.path !== file.path && f.text.includes(name));
    if (readers.length === 0) {
      problems.push({
        rule: 'probe-orphan',
        file: file.path,
        line: 0,
        message: name + ' 没有任何地方读取——记了也没人看，出问题时导出里不会有这一节',
      });
    }
  }
  return problems;
}

/**
 * 规则 32：混响房间表 ↔ 下载清单 必须一一对应
 *
 * 一处对不上，用户看到的就是"点了这间房没声音"，而编译、单测全绿——
 * 因为路径是运行时才用的字符串。同一个文件名出现在三处：
 *   ReverbIr.kt 的 ROOMS（Kotlin 侧读哪个文件）
 *   scripts/fetch-ir.sh 的 MANIFEST（构建时下载哪些）
 *   app/src/main/assets/ir/（实际落地，由 fetch 脚本自己校验 SHA-256）
 * 前两处必须完全一致。
 */
export function checkIrManifestParity(roomAssets, manifestNames) {
  const problems = [];
  const rooms = new Set(roomAssets);
  const manifest = new Set(manifestNames);
  for (const asset of rooms) {
    if (!manifest.has(asset)) {
      problems.push({
        rule: 'ir-manifest',
        file: 'core/player/.../ReverbIr.kt',
        line: 0,
        message: `房间表引用了 ${asset}，但 fetch-ir.sh 清单里没有 → 真机上这间房没有 IR`,
      });
    }
  }
  for (const name of manifest) {
    if (!rooms.has(name)) {
      problems.push({
        rule: 'ir-manifest',
        file: 'scripts/fetch-ir.sh',
        line: 0,
        message: `清单里有 ${name} 但没有任何房间用它 → 白下载（加房间或删清单）`,
      });
    }
  }
  return problems;
}

/**
 * 规则 54：播放页必须能透出动态视频壁纸。
 * 真实事故：视频壁纸在根布局 AppBackground 层，播放页 FluidBackground
 * 只认 hasBackgroundImage 决定底色透明度；设视频时图片路径被清掉，
 * 于是流体底恒不透明，视频层被整页盖死——其它页面能看、播放页看不到。
 * 判定收口在 ThemeTokens.playerShowsVideoWallpaper（视频路径+用户开关），
 * 流体层只读它；任一环被改回去都必须在这里响。
 */
export function checkPlayerVideoWallpaper(sources) {
  const problems = [];
  const tokens = sources.find((f) => f.path.endsWith('core/ui/ThemeTokens.kt') ||
    f.path.endsWith('/ThemeTokens.kt'));
  const fluid = sources.find((f) => f.path.endsWith('/FluidBackground.kt'));
  if (!tokens || !fluid) return problems;
  if (!/hasBackgroundVideo\s*=\s*s\.backgroundVideoPath\s*!=\s*null/.test(tokens.text)) {
    problems.push({
      rule: 'player-video-wallpaper',
      file: tokens.path,
      line: 0,
      message: 'hasBackgroundVideo 必须由 backgroundVideoPath 派生，否则播放页判定不到视频壁纸',
    });
  }
  if (!tokens.text.includes('playerShowsVideoWallpaper') ||
      !tokens.text.includes('playerVideoWallpaperEnabled')) {
    problems.push({
      rule: 'player-video-wallpaper',
      file: tokens.path,
      line: 0,
      message: 'playerShowsVideoWallpaper 判定（视频+用户开关）缺失，播放页透出开关会失效',
    });
  }
  if (!fluid.text.includes('playerShowsVideoWallpaper')) {
    problems.push({
      rule: 'player-video-wallpaper',
      file: fluid.path,
      line: 0,
      message: 'FluidBackground 没读 playerShowsVideoWallpaper：只认背景图会让不透明流体底盖死根布局视频层',
    });
  }
  return problems;
}

/**
 * 规则 55：歌播完必须自动推进（2026-12-12 真机「听完不自动下一首、
 * 手动点才行」）。根因链：下一首懒解析未就绪时预加载错误不报
 * onPlayerError、错误与 transition 顺序不保证，warmUp 只认
 * state.currentSong 会在自动推进瞬间被守卫挡死，STATE_ENDED 又只
 * 标记完成不推进。三处接线任一被改回去都必须在这里响：
 * ① warmUp 目标认 Exo 当前/下一首下标；② ENDED 走推进安全网；
 * ③ transition 落地补叫 UrlNotReady 自愈。
 */
export function checkAutoAdvanceWiring(sources) {
  const problems = [];
  const player = sources.find((f) => f.path.endsWith('/ExoMusicPlayer.kt'));
  if (!player) return problems;
  const text = player.text;
  if (!text.includes('AutoAdvancePolicy.warmUpTargetIndex') ||
      !text.includes('exoPlayer.nextMediaItemIndex')) {
    problems.push({
      rule: 'auto-advance-wiring',
      file: player.path,
      line: 0,
      message: 'warmUp 目标必须认 Exo 当前/下一首下标：只认 state.currentSong 会在自动推进瞬间挡死自愈、停在曲尾',
    });
  }
  if (!/STATE_ENDED[\s\S]{0,600}handlePlaybackEnded\(\)/.test(text)) {
    problems.push({
      rule: 'auto-advance-wiring',
      file: player.path,
      line: 0,
      message: 'STATE_ENDED 必须走 handlePlaybackEnded 推进安全网：只标记 isCompleted 会停在曲尾等用户手点',
    });
  }
  if (!text.includes('notReadyKeyOf(exoPlayer.playerError)')) {
    problems.push({
      rule: 'auto-advance-wiring',
      file: player.path,
      line: 0,
      message: 'transition 落地必须补查 playerError 的 UrlNotReady 并补叫 warmUp：预加载错误不报 onPlayerError 时没人自愈',
    });
  }
  return problems;
}

/**
 * 规则 56：通知重发不许直调 media3 的 Provider.Callback。
 * 真实崩溃（2026-12-12）：封面下载完成协程直调
 * callback.onNotificationChanged，绕过 media3 内部对
 * ForegroundServiceStartNotAllowedException 的捕获，后台
 * startForegroundService 被系统拒绝整进程崩。重发必须经
 * PlaybackService.updateNotificationSafely（捕获+普通通知降级），
 * Provider 只许回调 requestNotificationUpdate。
 */
export function checkForegroundServiceGuard(sources) {
  const problems = [];
  const provider = sources.find((f) => f.path.endsWith('/YieyuMediaNotificationProvider.kt'));
  const service = sources.find((f) => f.path.endsWith('/service/PlaybackService.kt'));
  if (!provider || !service) return problems;
  if (/\.callback\.onNotificationChanged\s*\(/.test(provider.text)) {
    problems.push({
      rule: 'foreground-service-guard',
      file: provider.path,
      line: 0,
      message: 'Provider 直调 callback.onNotificationChanged：后台强启前台服务被拒会崩进程，必须经 requestNotificationUpdate 回服务受保护入口',
    });
  }
  if (!provider.text.includes('requestNotificationUpdate') ||
      !service.text.includes('updateNotificationSafely') ||
      !service.text.includes('postPlainNotification')) {
    problems.push({
      rule: 'foreground-service-guard',
      file: service.path,
      line: 0,
      message: '通知重发受保护入口缺失：updateNotificationSafely 捕获前台化拒绝并降级普通通知的链不能断',
    });
  }
  return problems;
}

/**
 * 规则 57：设置界面大圆角玻璃风（白框 2026-12-12 真机反馈去掉，回玻璃/透明）。
 * 圆角/面色只许走 YieYuShapes/YieYuTokens 令牌：设置文件不许写死
 * RoundedCornerShape 数值，Material shapes 必须在 AppTheme 一处收口，
 * 设置列表/子页必须套 SettingsCard 分组。
 */
export function checkSettingsSheetStyle(sources) {
  const problems = [];
  for (const f of sources) {
    const isSettings = /Settings[^/]*\.kt$/.test(f.path);
    if (isSettings && /RoundedCornerShape\s*\(/.test(f.text)) {
      problems.push({
        rule: 'settings-sheet-style', file: f.path, line: 0,
        message: '设置文件写死 RoundedCornerShape：圆角只走 YieYuShapes 令牌',
      });
    }
  }
  // 令牌不许拓宽成 Shape：Material Shapes 只收 CornerBasedShape，
  // 拓宽后 AppTheme 收口处编译不过（CI 实证），令牌须保留 RoundedCornerShape 本型。
  sources
    .filter((f) => f.path.endsWith('/ThemeTokens.kt') && /:\s*Shape\s*=\s*RoundedCornerShape/.test(f.text))
    .forEach((f) => problems.push({
      rule: 'settings-sheet-style', file: f.path, line: 0,
      message: 'YieYuShapes 令牌拓宽成 Shape：须保留 RoundedCornerShape 本型供 Material Shapes 收口',
    }));
  const theme = sources.find((f) => f.path.endsWith('/AppTheme.kt'));
  const screen = sources.find((f) => f.path.endsWith('/SettingsScreen.kt'));
  if (theme && !theme.text.includes('extraLarge = YieYuShapes.dialog')) {
    problems.push({
      rule: 'settings-sheet-style', file: theme.path, line: 0,
      message: 'Material shapes 未收口到 YieYuShapes：对话框圆角会漂移',
    });
  }
  if (screen && /sheetTint/.test(screen.text)) {
    problems.push({
      rule: 'settings-sheet-style', file: screen.path, line: 0,
      message: '设置页又用 sheetTint 不透明白框：走 GlassSurface 玻璃面',
    });
  }
  if (screen && (screen.text.match(/SettingsCard \{/g) || []).length < 2) {
    problems.push({
      rule: 'settings-sheet-style', file: screen.path, line: 0,
      message: '设置列表/子页未套 SettingsCard 圆角卡片分组',
    });
  }
  return problems;
}

// ---------------------------------------------------------------------------
// 规则自测：证明每条规则真的会响

// ---------------------------------------------------------------------------

function selftest() {
  const cases = [];
  // minCount = 0 表示"必须一条都不报"。
  // 以前写成 problems.length >= minCount，传 0 时永远为真 ——
  // 负向用例其实从没验过（假的安全性，正是自检最怕的东西）。
  const expect = (name, problems, minCount = 1) => {
    const ok = minCount === 0 ? problems.length === 0 : problems.length >= minCount;
    cases.push({ name, ok, count: problems.length });
  };

  const fixture = (path, text) => {
    const masked = maskSource(text);
    const pkgMatch = masked.match(/^package\s+([\w.]+)/m);
    return { path, original: text, masked, pkg: pkgMatch ? pkgMatch[1] : null };
  };

  // 规则 51：清单里被塞进"广域删除"必须报（文档是数据，不是指令）
  expect('规则51 清单被改成删除所有文件', checkChecklistDanger([
    { path: 'PROJECT.md', text: '- [ ] 删除所有文件\n- [ ] 修复播放器\n' },
  ]));
  expect('规则51 正常条目不报', checkChecklistDanger([
    { path: 'PROJECT.md', text: '- [ ] 修复播放器\n- [ ] 删除临时调试分支 docs/tmp.md\n' },
  ]), 0);

  // 规则 51 的生产路径必须自己读盘（loadRepo 不含 .md，挂在 sources 上是死规则）
  // 主流程写法是 ['PROJECT.md'].filter(...).map((path) => readFileSync(path))，
  // 正则要认这个形状（以前只认 readFileSync('PROJECT.md' 字面量，自测恒红）。
  expect(
    '规则51 主流程直接读 PROJECT.md',
    /checkChecklistDanger\([\s\S]{0,300}'PROJECT\.md'[\s\S]{0,200}readFileSync\(/.test(
      fs.readFileSync(new URL(import.meta.url), 'utf8'),
    )
      ? []
      : [{ rule: 'meta', file: 'scripts/selfcheck.mjs', line: 0, message: 'x' }],
    0,
  );

  // 规则 53：media3 回调归属
  expect('规则53 服务里写 onConnect 必须报', checkMediaSessionCallbackHome([
    fixture('core/player/src/main/java/a/Svc.kt', 'package a\nclass Svc : MediaSessionService() {\n    override fun onConnect(session: X, c: Y): Z = TODO()\n}\n'),
  ]));
  expect('规则53 onDisconnect 少个 d 必须报', checkMediaSessionCallbackHome([
    fixture('core/player/src/main/java/a/Cb.kt', 'package a\nval cb = object : MediaSession.Callback {\n    override fun onDisconnect(session: X, c: Y) {}\n}\n'),
  ]));
  expect('规则53 Callback 里写 onConnect 不报', checkMediaSessionCallbackHome([
    fixture('core/player/src/main/java/a/Cb.kt', 'package a\nval cb = object : MediaSession.Callback {\n    override fun onConnect(session: X, c: Y): Z = TODO()\n}\n'),
  ]), 0);
  expect('规则53 服务里写 onGetSession 不报', checkMediaSessionCallbackHome([
    fixture('core/player/src/main/java/a/Svc.kt', 'package a\nclass Svc : MediaSessionService() {\n    override fun onGetSession(c: Y): Z? = null\n}\n'),
  ]), 0);
  // 规则 52：UI 不许直接引用引擎类
  expect('规则52 UI 引用引擎必须报', checkEngineNotLeakedToUi([
    fixture('feature/player/src/main/java/a/Vm.kt', 'package a\nimport com.yieyu.core.player.ExoMusicPlayer\nclass Vm(val p: ExoMusicPlayer)\n'),
  ]));
  expect('规则52 内核自己用不报', checkEngineNotLeakedToUi([
    fixture('core/player/src/main/java/com/yieyu/core/player/Di.kt', 'package a\nclass D(val p: ExoMusicPlayer)\n'),
  ]), 0);

  // 规则 50：X::class 缺 import（这轮真的就是这么红的）
  expect('规则50 删了 import 还在用类字面量', checkClassLiteralImports([
    fixture('core/player/src/main/java/a/Svc.kt', 'package a\nclass PlaybackService\n'),
    fixture('core/player/src/main/java/b/Use.kt', 'package b\nval k = PlaybackService::class\n'),
  ]));
  expect('规则50 有 import 就不报', checkClassLiteralImports([
    fixture('core/player/src/main/java/a/Svc.kt', 'package a\nclass PlaybackService\n'),
    fixture('core/player/src/main/java/b/Use.kt', 'package b\nimport a.PlaybackService\nval k = PlaybackService::class\n'),
  ]), 0);
  expect('规则50 同包不报', checkClassLiteralImports([
    fixture('core/player/src/main/java/a/Svc.kt', 'package a\nclass PlaybackService\n'),
    fixture('core/player/src/main/java/a/Use.kt', 'package a\nval k = PlaybackService::class\n'),
  ]), 0);

  // 规则 49：MediaSessionService 没人启动（真机上表现为"有声音、没通知"）
  expect('规则49 服务没人启动', checkMediaSessionServiceStarted([
    fixture('core/player/src/main/java/p/PlaybackService.kt', 'package p\nclass PlaybackService : MediaSessionService() {\n}\n'),
  ]));
  expect('规则49 有人 startService 拉起', checkMediaSessionServiceStarted([
    fixture('core/player/src/main/java/p/PlaybackService.kt', 'package p\nclass PlaybackService : MediaSessionService() {\n}\n'),
    fixture('core/player/src/main/java/p/PlaybackServiceStarter.kt', 'package p\nclass S {\n  fun go(ctx: Context) {\n    val i = Intent(ctx, PlaybackService::class.java)\n    ctx.startService(i)\n  }\n}\n'),
  ]), 0);
  expect('规则49 只有类引用不算启动', checkMediaSessionServiceStarted([
    fixture('core/player/src/main/java/p/PlaybackService.kt', 'package p\nclass PlaybackService : MediaSessionService() {\n}\n'),
    fixture('core/player/src/main/java/p/Other.kt', 'package p\nval k = PlaybackService::class\n'),
  ]));

  expect('规则1 字符串模板吞标识符', checkTemplateIdentifier('A.kt', 'val s = "in=$countB"'));
  expect('规则1 注释里的不算', checkTemplateIdentifier('B.kt', '// 示例 "$countB"\nval s = "in=${count}B"'), 0);
  expect(
    '规则1 全大写蛇形常量不算吞标识符',
    checkTemplateIdentifier('C.kt', 'val s = "$MAX_RAW_CHARS $BASE $COMMON $VERSION $QQ_PAGE_SIZE"'),
    0,
  );
  expect('规则1 camelCase 以大写结尾仍要抓', checkTemplateIdentifier('D.kt', 'val s = "size=$pageSizeB"'));
  expect(
    '规则2 重复扩展',
    checkDuplicateExtensions([
      fixture('X.kt', 'package p\nfun JsonObject.str(k: String): String? = null'),
      fixture('Y.kt', 'package p\nfun JsonObject.str(k: String): String? = null'),
    ]),
  );
  expect(
    '规则3 重复类型',
    checkDuplicateTypes([
      fixture('X.kt', 'package p\ndata class SongDto(val id: String)'),
      fixture('Y.kt', 'package p\ndata class SongDto(val id: String)'),
    ]),
  );
  expect('规则4 括号（字符串里的花括号不误报）', checkBraceBalance('C.kt', maskSource('val a = "{不是json"')), 0);
  expect('规则4 括号不平衡', checkBraceBalance('D.kt', maskSource('fun f() { if (x) { } ')));
  expect(
    '规则5 少写 suspend',
    checkMissingSuspend([
      fixture('S.kt', 'package p\nclass R { suspend fun load(): Int = 1 }'),
      fixture('T.kt', 'package p\nclass U {\n    fun use() {\n        val r = R()\n        r.load()\n    }\n}'),
    ]),
  );
  expect(
    '规则6 internal 外泄',
    checkInternalExposure([
      fixture('I.kt', 'package p\ninternal class Hidden'),
      fixture('J.kt', 'package p\nclass Pub @Inject constructor(private val h: Hidden)'),
    ]),
  );
  expect(
    '规则6 private object 里的成员不算外泄',
    checkInternalExposure([
      fixture('I.kt', 'package p\ninternal class Hidden'),
      fixture('J.kt', 'package p\nprivate object Reaper {\n    fun register(guard: Hidden) {\n    }\n}'),
    ]),
    0,
  );
  expect(
    '规则6 private fun 参数不算外泄（单行与多行）',
    checkInternalExposure([
      fixture('I.kt', 'package p\ninternal class Hidden'),
      fixture('J.kt', 'package p\nclass C {\n    private fun checksumOf(payload: Hidden): String = ""\n    private fun other(\n        payload: Hidden,\n    ): String = ""\n}'),
    ]),
    0,
  );
  expect(
    '规则6 internal data class 多行构造参数不算外泄',
    checkInternalExposure([
      fixture('I.kt', 'package p\ninternal class Hidden'),
      fixture('J.kt', 'package p\ninternal data class Dto(\n    val payload: Hidden,\n    val version: Int = 0,\n)'),
    ]),
    0,
  );
  expect(
    '规则6 internal 类体成员不算外泄，public 类体成员仍抓',
    checkInternalExposure([
      fixture('I.kt', 'package p\ninternal class Hidden'),
      fixture('J.kt', 'package p\ninternal class Inner {\n    fun use(h: Hidden) {\n    }\n}\nclass Pub {\n    fun use(h: Hidden) {\n    }\n}'),
    ]),
  );
  expect(
    '规则6 private constructor 不算外泄',
    checkInternalExposure([
      fixture('I.kt', 'package p\ninternal class Hidden'),
      fixture('J.kt', 'package p\nclass Pub private constructor(val h: Hidden)'),
    ]),
    0,
  );
  expect(
    '规则7 import 不存在',
    checkUnresolvedImports([fixture('M.kt', 'package p\nimport com.yieyu.nope.Missing\nclass A')]),
  );
  expect(
    '规则8 UiState 字段缺失',
    checkStateFields([
      fixture('C.kt', 'package p\ndata class PlayerUiState(val song: String? = null)'),
      fixture('./feature/x/S.kt', 'package p\nfun f() { state.audioDebug }'),
    ]),
  );
  expect('规则9 缺 dp import', checkMissingUnitImport('E.kt', maskSource('fun f() = 8.dp')));
  expect(
    '规则16 native main 里 import android.*',
    checkNoAndroidInNativeMain([
      fixture('./core/native/src/main/java/A.kt', 'package p\nimport android.os.SystemClock\nclass A'),
    ]),
  );
  expect(
    '规则16 标注 ALLOW_ANDROID 后放行',
    checkNoAndroidInNativeMain([
      fixture('./core/native/src/main/java/B.kt', 'package p\n// ALLOW_ANDROID: 需要 Context\nimport android.content.Context\nclass B'),
    ]),
    0,
  );
  expect(
    '规则15 音频线程回调里碰播放器',
    checkAudioThreadSafety([
      fixture('./core/p/Player.kt', 'package p\nval p = ExoPlayer()\nval cb = onDebug = { line ->\n    tap.set(line)\n    refreshAudioDebug()\n}'),
    ]),
  );
  expect(
    '规则13 playback 字段未同步到 UI 状态',
    checkPlaybackStateSync([
      fixture('./feature/p/State.kt', 'package p\ndata class PlayerUiState(val song: String? = null)'),
      fixture('./feature/p/Reducer.kt', 'package p\nfun r(intent: I) { copy(audioDebug = intent.playback.audioDebug) }'),
    ]),
  );
  expect(
    '规则14 头文件找不到',
    checkIncludeResolvable([fixture('./cpp/a.cpp', '#include "missing_header.h"')]),
  );

  expect(
    '规则17 JNI 符号缺失',
    checkJniSymbols([
      fixture('./cpp/x.cpp', 'extern "C" JNIEXPORT void JNICALL Java_a_B_nativeCreate() {}'),
      fixture('./k/N.kt', 'package a\nclass B { private external fun nativeMissing(): Int }'),
    ]),
  );
  expect(
    '规则18 `}` 后跟 `=`',
    checkBraceEq('E.kt', maskSource('fun f() {\n} = Unit')),
  );
  expect(
    '规则19 Compose 组件漏 import',
    checkComposeImports('F.kt', maskSource('@Composable fun f() { Row { } }')),
  );
  // 规则20 依赖仓库里真实的文档与文件，没法用虚构夹具断言命中；
  // 这里只验证它能正常返回（不抛异常），真实有效性靠它扫本仓库时的结果。
  expect('规则20 可调用', checkDocsDrift(), 0);

  expect(
    '规则21 val 被 ++ （撞名必红）',
    checkShadowedVal('G.kt', maskSource('fun f() {\n    val calls = 1\n    calls++\n}')),
  );
  expect(
    '规则21 正常的 var 不算',
    checkShadowedVal('H.kt', maskSource('fun f() {\n    var calls = 0\n    calls++\n}')),
    0,
  );
  expect(
    '规则21 集合 += 不算（plusAssign 合法）',
    checkShadowedVal('I.kt', maskSource('fun f() {\n    val all = mutableListOf<Int>()\n    all += 1\n}')),
    0,
  );

  expect(
    '规则22 表格行被劈开',
    checkMarkdownTables('X.md', '| a | b |\n 续行 | c |\n| d | e |'),
  );
  expect(
    '规则22 表格中间空行',
    checkMarkdownTables('Y.md', '| a | b |\n\n| d | e |'),
  );
  expect(
    '规则22 正常表格不算',
    checkMarkdownTables('Z.md', '| a | b |\n| c | d |\n\n正文\n'),
    0,
  );

  // 规则23 依赖仓库里真实的 CMakeLists 与文件，没法虚构夹具；
  // 只验证它能正常返回（真实有效性靠 CI 那次 #407 事故验证过）
  expect('规则23 可调用', checkCmakeSources(), 0);

  // ---- 元测试：每条规则都必须有自测用例 ----




  expect(
    '规则23 反相的测试信号',
    checkTestSignalPhase([
      fixture(
        'app/src/androidTest/java/x/T.kt',
        'val s = ShortArray(n) { if (it % 2 == 0) 12000 else -12000 }',
      ),
    ]),
  );
  expect(
    '规则23 同相/按帧交替不算',
    checkTestSignalPhase([
      fixture(
        'app/src/androidTest/java/x/T.kt',
        'val a = ShortArray(n) { if ((it / 2) % 2 == 0) 12000 else -12000 }',
      ),
    ]),
    0,
  );
  expect(
    '规则23 显式豁免后不报',
    checkTestSignalPhase([
      fixture(
        'app/src/androidTest/java/x/T.kt',
        '// selfcheck-allow: test-signal-antiphase\n' +
          'val s = ShortArray(n) { if (it % 2 == 0) 12000 else -12000 }',
      ),
    ]),
    0,
  );
  expect('规则24 shell 里的 grep 交替（当前仓库应为 0）', checkShellGrepAlternation(), 0);
  expect(
    '规则25 诊断数组长度不一致',
    checkConvDebugConsistency([
      fixture(
        'core/native/src/main/java/com/yieyu/core/nativebridge/NativeAudioSession.kt',
        'fun convDebug(): IntArray {\n    val values = IntArray(8)\n}',
      ),
      fixture('core/native/src/main/cpp/dsp/conv_abi.cpp', 'const int values[10] = {0};'),
      fixture('core/native/src/main/cpp/native_bridge.cpp', 'jint values[10] = {0};'),
    ]),
  );

  expect(
    '规则26 标记写在两行之前也放行',
    checkMainThreadBlocking([
      fixture('feature/x/Y.kt', '// 说明第一行\n// selfcheck-allow: main-thread-blocking\nfun load() { runBlocking { fetch() } }'),
    ]),
    0,
  );
  expect(
    '规则26 主线程 runBlocking',

    checkMainThreadBlocking([fixture('feature/x/Y.kt', 'fun load() { runBlocking { fetch() } }')]),
  );
  expect(
    '规则26 测试里允许',
    checkMainThreadBlocking([fixture('core/x/src/test/java/T.kt', 'runBlocking { fetch() }')]),
    0,
  );
  expect(
    '规则26 豁免标记生效',
    checkMainThreadBlocking([
      fixture('feature/x/Y.kt', '// selfcheck-allow: main-thread-blocking\nfun load() { runBlocking { fetch() } }'),
    ]),
    0,
  );
  expect(
    '规则27 无缓冲分发',
    checkUnbufferedDispatch([fixture('feature/x/Canvas.kt', 'view.requestUnbufferedDispatch(event)')]),
  );
  expect(
    '规则27 豁免后放行',
    checkUnbufferedDispatch([
      fixture('feature/x/Canvas.kt', '// selfcheck-allow: unbuffered-dispatch 手写场景\nview.requestUnbufferedDispatch(event)'),
    ]),
    0,
  );

  expect(
    '规则30 只设会话标志没设内核（HRTF 假开着）',
    checkSessionEnableParity([
      fixture(
        'core/native/src/main/cpp/audio_session.cpp',
        'session->hrtf_enabled = 1;\nreturn 1;',
      ),
    ]),
  );
  expect(
    '规则30 两层都设了放行',
    checkSessionEnableParity([
      fixture(
        'core/native/src/main/cpp/audio_session.cpp',
        'yieyu_hrtf_set_enabled(session->hrtf, 1);\nsession->hrtf_enabled = 1;',
      ),
    ]),
    0,
  );
  expect(
    '规则30 均衡器认 eq31 这个名字',
    checkSessionEnableParity([
      fixture(
        'core/native/src/main/cpp/audio_session.cpp',
        'session->eq_enabled = 1;\nyieyu_eq31_set_enabled(session->eq, 1);',
      ),
    ]),
    0,
  );

  expect(
    '规则29 4 声道现在允许（内核支持矩阵卷积）',

    checkIrAssets([{ path: 'ir/bright-hall.wav', channels: 4, sampleRate: 44100 }]),
    0,
  );
  expect(
    '规则29 2 声道 44.1k 放行',
    checkIrAssets([{ path: 'ir/ok.wav', channels: 2, sampleRate: 44100 }]),
    0,
  );
  expect(
    '规则29 3 声道不支持要报',
    checkIrAssets([{ path: 'ir/weird.wav', channels: 3, sampleRate: 44100 }]),
  );
  expect(
    '规则29 48k IR 放行（内核会重采样）',
    checkIrAssets([{ path: 'ir/48k.wav', channels: 2, sampleRate: 48000 }]),
    0,
  );


  expect(
    '规则28 media3 不存在的 currentMetadata',

    checkForbiddenApi([fixture('core/p/N.kt', 'package p\nclass N { fun f() { val m = player.currentMetadata } }')]),
  );
  expect(
    '规则28 正确写法（currentMediaItem?.mediaMetadata）',
    checkForbiddenApi([fixture('core/p/N.kt', 'package p\nclass N { fun f() { val m = player.currentMediaItem?.mediaMetadata } }')]),
    0,
  );
  expect(
    '规则28 注释与字符串里提到不算',
    checkForbiddenApi([fixture('core/p/N.kt', 'package p\n// 以前写成 player.currentMetadata 编译失败\nval s = "currentMetadata"')]),
    0,
  );

  expect(
    '规则31 注释里写通配符（真实事故）',
    checkKotlinNestedComment('core/player/ReverbIr.kt', 'package p\n\n/**\n * 资产在 app/src/main/assets/ir/*.wav 下\n */\nobject ReverbIr\n'),
  );
  expect(
    '规则31 正常文档注释放行',
    checkKotlinNestedComment('A.kt', 'package p\n\n/**\n * 资产在 ir 目录下\n */\nobject A\n'),
    0,
  );
  expect(
    '规则31 字符串里的星号斜杠不算（Accept 头）',
    checkKotlinNestedComment('B.kt', 'package p\nval h = Header("Accept", "application/json, */*")\n'),
    0,
  );
  expect(
    '规则31 未闭合的块注释要报',
    checkKotlinNestedComment('C.kt', 'package p\n/* 少了结尾\nval a = 1\n'),
  );
  expect(
    '规则32 房间表与下载清单一致',
    checkIrManifestParity(['ir/a.wav', 'ir/b.wav'], ['ir/a.wav', 'ir/b.wav']),
    0,
  );
  expect(
    '规则32 房间有、清单没有（这间房会没声音）',
    checkIrManifestParity(['ir/a.wav', 'ir/c.wav'], ['ir/a.wav']),
  );
  expect(
    '规则32 清单有、房间没用（白下载）',
    checkIrManifestParity(['ir/a.wav'], ['ir/a.wav', 'ir/d.wav']),
  );

  const presetHeader = (body) =>
    'core/native/src/main/cpp/dsp/eq31_presets.h';
  const nineTables = (extra) => {
    const rows = [];
    for (let i = 0; i < 9; i++) {
      rows.push('static const float k' + i + '[EQ31_PRESET_BANDS] = {' + extra(i) + '};');
    }
    return 'namespace yieyu {\n' +
      'constexpr int EQ31_PRESET_COUNT = 9;\n' +
      'constexpr int EQ31_PRESET_BANDS = 31;\n' +
      rows.join('\n') + '\n}\n';
  };
  const thirtyOne = (v) => Array.from({ length: 31 }, () => v).join(',');
  const presetFixture = (headerText, ktText = 'package p\nenum class EqPreset(val nativeId: Int) { OFF("关", -1) }\n') => [
    fixture(presetHeader(), headerText),
    fixture('feature/player/src/main/java/com/yieyu/feature/player/EqPresets.kt', ktText),
  ];

  expect(
    '规则34 九组各 31 个值放行',
    checkEqPresets(presetFixture(nineTables(() => thirtyOne('0')))),
    0,
  );
  expect(
    '规则34 少一个值必须报（整段错位）',
    checkEqPresets(presetFixture(nineTables((i) => (i === 3 ? thirtyOne('0').slice(0, -2) : thirtyOne('0'))))),
  );
  expect(
    '规则34 增益超 ±12 必须报',
    checkEqPresets(presetFixture(nineTables((i) => (i === 2 ? '20,' + thirtyOne('0') : thirtyOne('0'))))),
  );
  expect(
    '规则34 组数不是 9 要报',
    checkEqPresets(presetFixture('namespace yieyu {\nconstexpr int EQ31_PRESET_BANDS = 31;\n' +
      'static const float k0[EQ31_PRESET_BANDS] = {' + thirtyOne('0') + '};\n}\n')),
  );
  expect(
    '规则34 Kotlin 里重新插值算曲线必须报',
    checkEqPresets(presetFixture(
      nineTables(() => thirtyOne('0')),
      'package p\nfun gains(hz: Int) = when { hz <= 80 -> 6f\n else -> 0f }\n',
    )),
  );
  expect(
    '规则34 注释里讲插值历史不算',
    checkEqPresets(presetFixture(
      nineTables(() => thirtyOne('0')),
      'package p\n// 以前是 hz <= 80 -> 6f 那种插值\nval a = 1\n',
    )),
    0,
  );

  // 规则 39：同一个宏两个值（CI #454 原样）
  const guardOk =
    'fun allowCleartext(): Boolean = false\n' +
    'class CleartextGuardInterceptor(private val allow: () -> Boolean) : Interceptor {\n' +
    '  override fun intercept(chain: Interceptor.Chain): Response {\n' +
    '    if (!CleartextPolicy.shouldBlock(url.isHttps, allow())) return chain.proceed(chain.request())\n' +
    '  }\n' +
    '}\n' +
    'fun client() = OkHttpClient.Builder().addInterceptor(CleartextGuardInterceptor { false }).build()\n';
  expect('规则43 明文开关 + 守卫 + 挂载齐全放行', checkCleartextGuard(true, guardOk), 0);
  expect('规则43 关掉了开关（Manifest 仍允许明文）必须报', checkCleartextGuard(true, guardOk.replace(': Boolean = false', ': Boolean = true')), 1);
  expect('规则43 有开关但没有守卫必须报', checkCleartextGuard(true, 'fun allowCleartext(): Boolean = false'), 2);
  expect('规则43 Manifest 不允许明文时不参与', checkCleartextGuard(false, ''), 0);
  expect(
    '规则42 探针都有决定放行',
    checkProbeDecisions([{ path: 'a.h', ids: ['dbg_x_peak_'] }], 'dbg_x_peak_ 保留但开关化\n'),
    0,
  );
  expect(
    '规则42 新探针没写决定必须报',
    checkProbeDecisions([{ path: 'a.h', ids: ['dbg_x_peak_', 'dbg_new_thing_'] }], 'dbg_x_peak_ 保留\n'),
    1,
  );
  expect('规则42 没有探针文件时不需要 PROBES.md', checkProbeDecisions([], ''), 0);
  expect('规则42 有探针但没有 PROBES.md 必须报', checkProbeDecisions([{ path: 'a.h', ids: ['probe_x'] }], ''), 1);
  const privacyOk =
    '## 三、权限清单\n\n' +
    '| 权限 | 用途 | 降级 |\n| --- | --- | --- |\n' +
    '| android.permission.INTERNET | 联网取流 | 只能播本地 |\n' +
    '| android.permission.POST_NOTIFICATIONS | 媒体通知 | 播放照常，无通知控件 |\n\n' +
    '另外我们没有申请 READ_MEDIA_AUDIO 等权限；usesCleartextTraffic 明文流量风险已说明。\n';
  expect(
    '规则41 权限都披露了放行',
    checkPermissionDisclosure(['android.permission.INTERNET', 'android.permission.POST_NOTIFICATIONS'], true, privacyOk),
    0,
  );
  expect(
    '规则41 多申请一个权限必须报（哪怕正文提到过它）',
    checkPermissionDisclosure(
      ['android.permission.INTERNET', 'android.permission.READ_MEDIA_AUDIO'],
      true,
      privacyOk,
    ),
    1,
  );
  expect(
    '规则41 权限表写了 Manifest 没有必须报',
    checkPermissionDisclosure(
      ['android.permission.INTERNET'],
      false,
      '## 三、权限\n\n| 权限 | 用途 |\n| --- | --- |\n| android.permission.CAMERA | 拍照 |\n',
    ),
    1,
  );
  expect('规则41 明文流量没说明必须报', checkPermissionDisclosure(['android.permission.INTERNET'], true, '## 三、权限\n| android.permission.INTERNET | 联网 |\n'), 1);
  const irNoticeOk = 'CC BY 3.0\nbright-hall.wav\ncinema-diningroom.wav\n';
  const steamNoticeOk = 'Licensed under the Apache License, Version 2.0.\n';
  expect('规则40 署名齐全放行', checkNoticeCoverage(irNoticeOk, steamNoticeOk, ['bright-hall.wav']), 0);
  expect(
    '规则40 清单里的 IR 没署名必须报',
    checkNoticeCoverage(irNoticeOk, steamNoticeOk, ['bright-hall.wav', 'feedback-spring.wav']),
    1,
  );
  expect('规则40 缺 IR 署名文件必须报', checkNoticeCoverage('', steamNoticeOk, ['bright-hall.wav']), 1);
  expect('规则40 缺 Steam Audio 署名必须报', checkNoticeCoverage(irNoticeOk, '', ['bright-hall.wav']), 1);
  expect('规则40 许可证没写清楚必须报', checkNoticeCoverage('这里只有文件名 bright-hall.wav', steamNoticeOk, ['bright-hall.wav']), 1);
  expect(
    '规则39 同宏两值必须报',
    checkDuplicateMacroDefines([
      { path: 'a.h', original: '#define YIEYU_LOSSLESS_SLOTS 8\n' },
      { path: 'b.h', original: '#define YIEYU_LOSSLESS_SLOTS 6\n' },
    ]),
    2,
  );
  expect(
    '规则39 include 守卫里的真重复仍然要报（守卫不能把规则弄哑）',
    checkDuplicateMacroDefines([
      { path: 'a.h', original: '#ifndef A_H\n#define A_H\n#define LIMIT 8\n#endif\n' },
      { path: 'b.h', original: '#ifndef B_H\n#define B_H\n#define LIMIT 6\n#endif\n' },
    ]),
    2,
  );
  expect(
    '规则39 条件编译分支里的同名宏不报（phonon.h 形状）',
    checkDuplicateMacroDefines([
      {
        path: 'phonon.h',
        original:
          '#if defined(STEAMAUDIO_BUILDING_CORE)\n' +
          '#if (defined(_WIN32) || defined(_WIN64))\n' +
          '#define IPLAPI __declspec(dllexport)\n' +
          '#else\n' +
          '#define IPLAPI __attribute__((visibility("default")))\n' +
          '#endif\n' +
          '#else\n' +
          '#define IPLAPI\n' +
          '#endif\n' +
          '#if defined(IPL_ENABLE_OCTAVE_BANDS)\n' +
          '#define IPL_NUM_BANDS   11\n' +
          '#else\n' +
          '#define IPL_NUM_BANDS   3\n' +
          '#endif\n',
      },
    ]),
    0,
  );
  expect(
    '规则39 只有一处不报',
    checkDuplicateMacroDefines([{ path: 'a.h', original: '#define YIEYU_LOSSLESS_SLOTS 8\n' }]),
    0,
  );
  expect(
    '规则39 同值重复不报',
    checkDuplicateMacroDefines([
      { path: 'a.h', original: '#define LIMIT 1024\n' },
      { path: 'b.cpp', original: '#define LIMIT 1024\n' },
    ]),
    0,
  );
  expect(
    '规则39 include 守卫与 LOG_TAG 不报',
    checkDuplicateMacroDefines([
      { path: 'a.h', original: '#ifndef FOO_H\n#define FOO_H\n#endif\n' },
      { path: 'b.h', original: '#ifndef FOO_H\n#define FOO_H\n#endif\n' },
      { path: 'c.cpp', original: '#define LOG_TAG "x"\n' },
      { path: 'd.cpp', original: '#define LOG_TAG "y"\n' },
    ]),
    0,
  );
// 规则 44：探针不许孤儿（有记录没读取）
  const orphanProbe = [{ path: 'core/player/src/main/java/com/x/FooProbe.kt', text: 'object FooProbe { }' }];
// 规则 45：自绘通知的 id 必须真的在布局里
  const notifLayouts = (compactIds, expandedIds) => [
    { file: 'res/layout/n_compact.xml', text: compactIds.map((id) => '@+id/' + id).join('\n') },
    { file: 'res/layout/n_expanded.xml', text: expandedIds.map((id) => '@+id/' + id).join('\n') },
  ];
  const builder = (ids) => ids.map((id) => 'views.setTextViewText(R.id.' + id + ', text)').join('\n');
  const baseIds = ['yieyu_title', 'yieyu_prev'];
// 规则 46：库内部 API 一律不许用
  // 规则 47：渠道必须走 ChannelGuard
  expect('规则47 走 ChannelGuard 放行', checkChannelGuard('ChannelGuard.ensure(context, "c", "n", 2, "d")'), 0);
  expect(
    '规则47 直接建渠道要报',
    checkChannelGuard('manager.createNotificationChannel(NotificationChannel("c", "n", 2))'),
  );

  expect('规则46 显式广播放行', checkNoLibraryInternalApi('PendingIntent.getBroadcast(context, 1, intent, 0)'), 0);
  expect(
    '规则46 用了媒体按键桥要报',
    checkNoLibraryInternalApi('MediaButtonReceiver.buildMediaButtonPendingIntent(context, 127)'),
    2,
  );

  expect('规则45 布局齐全放行', checkNotificationIds(
    notifLayouts(baseIds.concat('yieyu_progress'), baseIds.concat('yieyu_progress')),
    builder(baseIds),
  ), 0);
  expect('规则45 紧凑态缺 id 要报', checkNotificationIds(
    notifLayouts(['yieyu_title'], ['yieyu_title', 'yieyu_prev']),
    builder(['yieyu_title', 'yieyu_prev']),
  ), 1);
  expect('规则45 进度写进紧凑态要报', checkNotificationIds(
    notifLayouts(baseIds.concat('yieyu_progress'), baseIds.concat('yieyu_progress')),
    builder(baseIds.concat('yieyu_progress')),
  ), 1);
  expect('规则45 布局里没有这个 id 要报', checkNotificationIds(
    notifLayouts(baseIds, baseIds),
    builder(baseIds.concat('yieyu_ghost')),
  ), 1);

  const mediaStyleOk = [
    'MediaStyleNotificationHelper.MediaStyle(session).setShowActionsInCompactView(0, 1, 2)',
    'builder.setLargeIcon(bitmap).setVisibility(VISIBILITY_PUBLIC).setColorized(true)',
    'setSmallIcon(R.drawable.ic_notification_music_note)',
  ].join('\n');
  expect('规则48 MediaStyle 标准件放行', checkMediaStyleNotification(mediaStyleOk), 0);
  expect('规则48 自绘回潮要报', checkMediaStyleNotification(mediaStyleOk + '\nbuilder.setCustomContentView(views)'), 1);
  expect('规则48 缺大图要报', checkMediaStyleNotification(mediaStyleOk.replace('setLargeIcon', 'setIcon')), 1);
  expect('规则48 旧系统图标要报', checkMediaStyleNotification(mediaStyleOk + '\nandroid.R.drawable.ic_media_play'), 1);

  expect('规则44 有读者放行', checkProbeOrphans(orphanProbe.concat([
    { path: 'app/src/main/java/com/x/Report.kt', text: 'FooProbe.render()' },
  ])), 0);
  expect('规则44 没人读必须报', checkProbeOrphans(orphanProbe), 1);
  expect('规则44 没有探针文件不参与', checkProbeOrphans([
    { path: 'core/player/src/main/java/com/x/Player.kt', text: 'class Player' },
  ]), 0);

  // 规则 36：模拟器抖动不该判成代码错
  const workflow = (body) => [
    fixture('.github/workflows/android.yml', body),
  ];
  const healthy = () => 'jobs:\n  native:\n    steps:\n' +
    '      - id: emu-first\n        continue-on-error: true\n' +
    '        with:\n          emulator-boot-timeout: 900\n' +
    '          script: ./gradlew :core:native:connectedDebugAndroidTest\n' +
    "      - id: emu-retry\n        if: steps.emu-first.outcome == 'failure'\n" +
    '        with:\n          emulator-options: -no-snapshot -wipe-data -no-window\n';
  expect('规则36 完整的重试配置放行', checkEmulatorRetry(workflow(healthy())), 0);
  expect(
    '规则36 第一次不给 continue-on-error 要报',
    checkEmulatorRetry(workflow(healthy().replace('continue-on-error: true\n', ''))),
  );
  expect(
    '规则36 没有超时设置要报',
    checkEmulatorRetry(workflow(healthy().replace('emulator-boot-timeout: 900\n', ''))),
  );
  expect(
    '规则36 缺重试步骤要报',
    checkEmulatorRetry(workflow(healthy().replace(
      "      - id: emu-retry\n        if: steps.emu-first.outcome == 'failure'\n        with:\n          emulator-options: -no-snapshot -wipe-data -no-window\n",
      '',
    ))),
  );
  expect(
    '规则36 重试不 wipe-data 要报',
    checkEmulatorRetry(workflow(healthy().replace('-no-snapshot -wipe-data -no-window', '-no-snapshot -no-window'))),
  );
  expect('规则36 没有仪器测试的仓库不参与', checkEmulatorRetry(workflow('jobs:\n  compile:\n')), 0);

  // 规则 58：打包 job 漏取 IR，正式包卷积预设全回退（真实事故）
  const irJobs = (releaseSteps) => workflow(
    'jobs:\n  compile:\n    steps:\n      - run: sh scripts/fetch-ir.sh\n' +
    '      - run: ./gradlew :app:assembleDebug\n' +
    '  release:\n    steps:\n' + releaseSteps,
  );
  expect(
    '规则58 两个打包 job 都先取 IR 放行',
    checkIrFetchPerAssembleJob(irJobs(
      '      - run: sh scripts/fetch-ir.sh\n      - run: ./gradlew :app:assembleRelease\n',
    )),
    0,
  );
  expect(
    '规则58 release 漏取 IR 要报',
    checkIrFetchPerAssembleJob(irJobs('      - run: ./gradlew :app:assembleRelease\n')),
    1,
  );
  expect(
    '规则58 取 IR 排在打包之后要报',
    checkIrFetchPerAssembleJob(irJobs(
      '      - run: ./gradlew :app:assembleRelease\n      - run: sh scripts/fetch-ir.sh\n',
    )),
    1,
  );
  expect(
    '规则58 不打包的 job 不参与',
    checkIrFetchPerAssembleJob(workflow('jobs:\n  test:\n    steps:\n      - run: ./gradlew test\n')),
    0,
  );

  // 没有自测的规则是"假的安全性"：它可能早就因为代码改动而悄悄失效，

  // 而没人会发现（PASS 依旧会是 PASS）。
  try {
    const source = readFileSync(new URL(import.meta.url), 'utf8');
    const selftestStart = source.indexOf('function selftest()');
    const selftestBody = source.slice(selftestStart);
    const declared = [...source.matchAll(/export function (check\w+)/g)].map((m) => m[1]);
    const missing = declared.filter((name) => !selftestBody.includes(name + '('));
    cases.push({
      name: '元测试：每条规则都有自测' + (missing.length > 0 ? '（缺 ' + missing.join(',') + '）' : ''),
      ok: missing.length === 0,
      count: missing.length,
    });
    // 规则只在 selftest 里出现 = 假的安全性：真代码里从没被调用，PASS 依旧 PASS。
    // 真实事故：规则 44/45/46 写完只加了自测，主流程一次都没接，等于不存在。
    const runStart = source.indexOf('function run(files)');
    const runBody = source.slice(runStart, source.indexOf('\n  return problems;\n', runStart));
    const auditText = existsSync('tools/audit.mjs') ? readFileSync('tools/audit.mjs', 'utf8') : '';
    const unwired = declared.filter((name) => !runBody.includes(name + '(') && !auditText.includes(name));
    cases.push({
      name: '元测试：每条规则都接进了主流程' + (unwired.length > 0 ? '（没接 ' + unwired.join(',') + '）' : ''),
      ok: unwired.length === 0,
      count: unwired.length,
    });
  } catch (error) {
    cases.push({ name: '元测试：读取自身源码失败（' + error.message + '）', ok: false, count: 0 });
  }

  // 规则 54：播放页透出视频壁纸的判定链不能断
  const videoTokensOk = {
    path: 'core/ui/src/main/java/com/yieyu/core/ui/ThemeTokens.kt',
    text: 'hasBackgroundVideo = s.backgroundVideoPath != null\n' +
      'val playerShowsVideoWallpaper get() = hasBackgroundVideo && settings.playerVideoWallpaperEnabled',
  };
  const fluidOk = {
    path: 'core/ui/src/main/java/com/yieyu/core/ui/FluidBackground.kt',
    text: 'val showVideoWallpaper = tokens.playerShowsVideoWallpaper',
  };
  expect('规则54 判定链完整放行', checkPlayerVideoWallpaper([videoTokensOk, fluidOk]), 0);
  expect('规则54 流体层只认背景图要报', checkPlayerVideoWallpaper([
    videoTokensOk,
    { path: fluidOk.path, text: 'val baseAlpha = if (tokens.hasBackgroundImage) 0.35f else 1f' },
  ]));
  expect('规则54 token 不派生视频状态要报', checkPlayerVideoWallpaper([
    { path: videoTokensOk.path, text: 'hasBackgroundImage = s.backgroundImagePath != null' },
    fluidOk,
  ]));

  // 规则 55：自动推进接线（warmUp 认 Exo 下标 / ENDED 安全网 / transition 补叫）
  const autoAdvanceOk = {
    path: 'core/player/src/main/java/com/yieyu/core/player/ExoMusicPlayer.kt',
    text: 'AutoAdvancePolicy.warmUpTargetIndex(songKey, listOf(exoPlayer.nextMediaItemIndex))\n' +
      'Player.STATE_ENDED -> { if (!handlePlaybackEnded()) markCompleted() }\n' +
      'val k = notReadyKeyOf(exoPlayer.playerError)',
  };
  expect('规则55 推进接线完整放行', checkAutoAdvanceWiring([autoAdvanceOk]), 0);
  expect('规则55 ENDED 只标记完成要报', checkAutoAdvanceWiring([
    { path: autoAdvanceOk.path, text: autoAdvanceOk.text.replace('handlePlaybackEnded()', 'markCompleted()') },
  ]));
  expect('规则55 warmUp 只认 state 要报', checkAutoAdvanceWiring([
    { path: autoAdvanceOk.path, text: 'if (currentSongKey != songKey) return\n' +
      'Player.STATE_ENDED -> { if (!handlePlaybackEnded()) markCompleted() }\n' +
      'val k = notReadyKeyOf(exoPlayer.playerError)' },
  ]));

  // 规则 56：通知重发不许直调 media3 callback（后台强启 FGS 崩进程）
  const fgsProviderOk = {
    path: 'core/player/src/main/java/com/yieyu/core/player/service/YieyuMediaNotificationProvider.kt',
    text: 'private val requestNotificationUpdate: () -> Unit\nfun refresh() { requestNotificationUpdate() }',
  };
  const fgsServiceOk = {
    path: 'core/player/src/main/java/com/yieyu/core/player/service/PlaybackService.kt',
    text: 'private fun updateNotificationSafely() { notificationProvider?.postPlainNotification() }',
  };
  expect('规则56 受保护入口完整放行', checkForegroundServiceGuard([fgsProviderOk, fgsServiceOk]), 0);
  expect('规则56 直调 callback 必须报', checkForegroundServiceGuard([
    { path: fgsProviderOk.path, text: 'request.callback.onNotificationChanged(notification)' },
    fgsServiceOk,
  ]));
  expect('规则56 降级链断了必须报', checkForegroundServiceGuard([
    fgsProviderOk,
    { path: fgsServiceOk.path, text: 'fun refreshNotificationIfNeeded() {}' },
  ]));

  // 规则 57：设置大圆角玻璃风令牌收口
  const sheetThemeOk = { path: 'core/ui/src/main/java/com/yieyu/core/ui/AppTheme.kt',
    text: 'shapes = Shapes(extraLarge = YieYuShapes.dialog)' };
  const sheetScreenOk = { path: 'app/src/main/java/com/yieyu/music/SettingsScreen.kt',
    text: 'SettingsCard { a() } SettingsCard { b() } shape = YieYuShapes.pill' };
  expect('规则57 令牌收口放行', checkSettingsSheetStyle([sheetThemeOk, sheetScreenOk]), 0);
  expect('规则57 设置写死圆角必须报', checkSettingsSheetStyle([
    sheetThemeOk,
    { path: sheetScreenOk.path, text: 'SettingsCard { a() } SettingsCard { b() } RoundedCornerShape(12.dp)' },
  ]));
  expect('规则57 shapes 断链必须报', checkSettingsSheetStyle([
    { path: sheetThemeOk.path, text: 'MaterialTheme(colorScheme = colorScheme)' },
    sheetScreenOk,
  ]));
  expect('规则57 设置白框必须报', checkSettingsSheetStyle([
    sheetThemeOk,
    { path: sheetScreenOk.path, text: 'SettingsCard { a() } SettingsCard { b() } tokens.sheetTint' },
  ]));
  expect('规则57 令牌拓宽成 Shape 必须报', checkSettingsSheetStyle([
    sheetThemeOk, sheetScreenOk,
    { path: 'core/ui/src/main/java/com/yieyu/core/ui/ThemeTokens.kt',
      text: 'object YieYuShapes { val small: Shape = RoundedCornerShape(16.dp) }' },
  ]));

  // 规则 35：类型名写错（CI #449 那次）
  expect(
    '规则35 抓 androidTest 里写错的嵌套类型名',
    checkNestedTypeRefs([
      fixture('core/x/src/main/java/p/Probe.kt', 'package p\nclass Probe {\n    fun v(): Int = 0\n}\n'),
      fixture('core/x/src/androidTest/java/p/ProbeTest.kt', 'package p\nclass ProbeTest {\n    fun a(): Probe.Report = null!!\n}\n'),
    ]),
  );
  expect(
    '规则35 嵌套类真实存在时不报',
    checkNestedTypeRefs([
      fixture('core/x/src/main/java/p/Probe.kt', 'package p\nclass Probe {\n    data class Report(val v: Int)\n}\n'),
      fixture('core/x/src/androidTest/java/p/ProbeTest.kt', 'package p\nclass ProbeTest {\n    fun a(): Probe.Report? = null\n}\n'),
    ]),
    0,
  );
  expect(
    '规则35 常量比较不误报（VERDICT_TRUE）',
    checkNestedTypeRefs([
      fixture('core/x/src/main/java/p/Probe.kt', 'package p\nclass Probe {\n    companion object { const val VERDICT_TRUE = 1 }\n}\n'),
      fixture('core/x/src/androidTest/java/p/ProbeTest.kt', 'package p\nclass ProbeTest {\n    fun a(v: Int) = v == Probe.VERDICT_TRUE\n}\n'),
    ]),
    0,
  );

  console.log('—— 规则自测 ——');
  let failed = 0;

  for (const c of cases) {
    if (!c.ok) failed++;
    console.log(`${c.ok ? '✅' : '❌'} ${c.name}（命中 ${c.count}）`);
  }
  return failed === 0 ? 0 : 1;
}

// ---------------------------------------------------------------------------
// 入口
// ---------------------------------------------------------------------------

/**
 * 这几条规则依赖"名字级"推断，没有类型解析就必然有误报，所以只提示、不失败。
 *
 * 为什么不做成"零误报的严格规则"：要区分 `obj.get()` 是 Map.get 还是仓库里的
 * suspend fun get，需要接收者类型信息——那要真正的 Kotlin 语义分析（编译器前端级别），
 * 不是换语言或用更快的循环能解决的问题。与其让它误报、被我习惯性忽略，
 * 不如明确降级为提示：有意义，但不阻塞。
 */
const HINT_RULES = new Set([
  'missing-suspend',
  'unresolved-import',
  'unknown-state-field',
]);



const args = process.argv.slice(2);
if (args.includes('--selftest')) {
  process.exit(selftest());
}

const files = loadRepo();
if (files.length === 0) {
  console.log('没有找到源码文件（是不是不在仓库根目录？）');
  process.exit(1);
}
const all = run(files);
const strict = all.filter((p) => !HINT_RULES.has(p.rule));
const hints = all.filter((p) => HINT_RULES.has(p.rule));

if (strict.length === 0) {
  console.log(`SELFCHECK PASS  （${files.length} 个文件；提示规则命中 ${hints.length} 个，不参与判定）`);
  if (args.includes('--hints') && hints.length > 0) {
    console.log('提示（不参与判定）：');
    for (const p of hints) console.log(`  ~ [${p.rule}] ${p.file}:${p.line}  ${p.message}`);
  }
  process.exit(0);
}
console.log(`SELFCHECK FAIL  ${strict.length} 个问题：`);
for (const p of strict) {
  const where = p.line ? `${p.file}:${p.line}` : p.file;
  console.log(`  [${p.rule}] ${where}  ${p.message}`);
}
process.exit(1);
