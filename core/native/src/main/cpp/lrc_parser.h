#ifndef YIEYU_LRC_PARSER_H
#define YIEYU_LRC_PARSER_H

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 上限（审查条目 18）：旧上限 LRC 256 行 / YRC 512 字块 / 行文本 191B /
 * 字块 63B 会静默截断正常长歌。现提高到：
 *   LRC 1024 行、行文本 511B；YRC 4096 字块、行文本 1023B、字块 255B、
 *   单行 256 字块。结果结构体只放在 thread_local（YRC 约 5.3MB BSS），
 *   不上栈；JNI 侧逐条 DeleteLocalRef，4096 条也不会溢出局部引用表。
 * 仍超限时 truncated 置 1（不再静默），截断一律回退到 UTF-8 字符边界，
 * 绝不把多字节字符切碎。
 */
#define YIEYU_YRC_MAX_ENTRIES 4096
#define YIEYU_YRC_MAX_LINE_TEXT 1024
#define YIEYU_YRC_MAX_WORD_TEXT 256
#define YIEYU_YRC_MAX_CHUNKS_PER_LINE 256

typedef struct {
    long line_start_ms;
    char line_text[YIEYU_YRC_MAX_LINE_TEXT];
    long word_start_ms;
    long word_dur_ms;
    char word_text[YIEYU_YRC_MAX_WORD_TEXT];
} yieyu_yrc_word;

typedef struct {
    int count;
    int truncated; /* 1 = 有内容因上限被截断/丢弃，调用方应知晓而非当完整歌词 */
    yieyu_yrc_word words[YIEYU_YRC_MAX_ENTRIES];
} yieyu_yrc_result;

#define YIEYU_LRC_MAX_LINES 1024
#define YIEYU_LRC_MAX_TEXT 512
#define YIEYU_LRC_MAX_TAGS_PER_LINE 32

typedef struct {
    long time_ms;
    char text[YIEYU_LRC_MAX_TEXT];
} yieyu_lrc_line;

typedef struct {
    int count;
    int truncated; /* 同上 */
    yieyu_lrc_line lines[YIEYU_LRC_MAX_LINES];
} yieyu_lrc_result;

/**
 * 解析 LRC 文本（支持一行多时间标签 [00:01][00:05]歌词）。
 * 结果按时间升序；返回写入行数，参数非法返回 0。
 * 空文本的时间行保留（间奏高亮）；[offset:] 只认独立标签行。
 */
int yieyu_parse_lrc(const char *raw, yieyu_lrc_result *out);

/**
 * 解析逐字歌词 yrc。
 *
 * 输入是同一条 `yrc.lyric` 字段，里面混着两类行：
 *   {"t":-250,"c":[{"tx":"制作人: "}]}      ← JSON 元信息，跳过
 *   [0,10250](0,1700,0)作(1700,1700,0)词    ← [行开始,行时长](字开始,字时长,保留)文本
 *
 * 输出按"字块"铺平：同一行产生多条记录，行文本在每条里重复一遍。
 * 这样 Kotlin 侧不用解析时间标签，只做机械的字段切分与分组。
 * 返回写入的字块数；参数非法返回 0。负时间钳到 0 而不是整行丢弃；
 * 空字块不消费下一个时间标签；普通左括号是歌词文本的一部分。
 */
int yieyu_parse_yrc(const char *raw, yieyu_yrc_result *out);

#ifdef __cplusplus
}
#endif
#endif
