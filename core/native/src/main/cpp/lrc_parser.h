#ifndef YIEYU_LRC_PARSER_H
#define YIEYU_LRC_PARSER_H

#ifdef __cplusplus
extern "C" {
#endif

/* 逐字歌词（网易云 yrc）：每个"字块"一条记录，同一行的多个字块共享行文本 */
#define YIEYU_YRC_MAX_ENTRIES 512
#define YIEYU_YRC_MAX_LINE_TEXT 192
#define YIEYU_YRC_MAX_WORD_TEXT 64

typedef struct {
    long line_start_ms;
    char line_text[YIEYU_YRC_MAX_LINE_TEXT];
    long word_start_ms;
    long word_dur_ms;
    char word_text[YIEYU_YRC_MAX_WORD_TEXT];
} yieyu_yrc_word;

typedef struct {
    int count;
    yieyu_yrc_word words[YIEYU_YRC_MAX_ENTRIES];
} yieyu_yrc_result;

#define YIEYU_LRC_MAX_LINES 256
#define YIEYU_LRC_MAX_TEXT 192

typedef struct {
    long time_ms;
    char text[YIEYU_LRC_MAX_TEXT];
} yieyu_lrc_line;

typedef struct {
    int count;
    yieyu_lrc_line lines[YIEYU_LRC_MAX_LINES];
} yieyu_lrc_result;

/**
 * 解析 LRC 文本（支持一行多时间标签 [00:01][00:05]歌词）。
 * 结果按时间升序；返回写入行数，参数非法返回 0。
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
 * 返回写入的字块数；参数非法返回 0。
 */
int yieyu_parse_yrc(const char *raw, yieyu_yrc_result *out);

#ifdef __cplusplus
}
#endif
#endif
