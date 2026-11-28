#ifndef YIEYU_LRC_PARSER_H
#define YIEYU_LRC_PARSER_H

#ifdef __cplusplus
extern "C" {
#endif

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

#ifdef __cplusplus
}
#endif
#endif
