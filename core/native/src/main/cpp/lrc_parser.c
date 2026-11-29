/* 纯 C11：LRC 时间轴解析，替代 Kotlin 侧正则 */
#include "lrc_parser.h"

#include <string.h>

static int parse_timestamp(const char *p, long *out_ms, const char **end) {
    long minutes = 0;
    long seconds = 0;
    long fraction = 0;
    int digits = 0;
    int fdigits = 0;

    if (*p != '[') return 0;
    p++;

    while (*p >= '0' && *p <= '9') { minutes = minutes * 10 + (*p - '0'); p++; digits++; }
    if (digits == 0 || *p != ':') return 0;
    p++;

    digits = 0;
    while (*p >= '0' && *p <= '9') { seconds = seconds * 10 + (*p - '0'); p++; digits++; }
    if (digits == 0) return 0;

    if (*p == '.' || *p == ':') {
        p++;
        while (*p >= '0' && *p <= '9' && fdigits < 3) {
            fraction = fraction * 10 + (*p - '0');
            p++;
            fdigits++;
        }
        while (fdigits < 3) { fraction *= 10; fdigits++; }
    }

    if (*p != ']') return 0;

    *out_ms = minutes * 60000L + seconds * 1000L + fraction;
    *end = p + 1;
    return 1;
}

/** 找 `[offset:±ms]` 标签并解析（网易云/QQ 歌词常见；给整首歌词加时间偏移） */
static long parse_offset_ms(const char *raw) {
    const char *p = raw;
    static const char kTag[] = "[offset:";
    const int tag_len = (int) (sizeof(kTag) - 1);

    while (*p != '\0') {
        if (strncmp(p, kTag, (size_t) tag_len) == 0) {
            const char *q = p + tag_len;
            int negative = 0;
            long value = 0;
            int digits = 0;
            while (*q == ' ') q++;
            if (*q == '+' || *q == '-') {
                negative = (*q == '-');
                q++;
            }
            while (*q >= '0' && *q <= '9') {
                value = value * 10 + (*q - '0');
                q++;
                digits++;
            }
            if (digits == 0) return 0;
            return negative ? -value : value;
        }
        p++;
    }
    return 0;
}

int yieyu_parse_lrc(const char *raw, yieyu_lrc_result *out) {
    const char *line;
    int i;

    if (raw == 0 || out == 0) return 0;
    out->count = 0;
    line = raw;

    while (*line != '\0' && out->count < YIEYU_LRC_MAX_LINES) {
        const char *line_end = strchr(line, '\n');
        size_t len = line_end ? (size_t) (line_end - line) : strlen(line);
        const char *cursor = line;
        long times[8];
        int time_count = 0;

        while (time_count < 8 && cursor < line + len) {
            long ts;
            const char *after;
            if (!parse_timestamp(cursor, &ts, &after)) break;
            times[time_count++] = ts;
            cursor = after;
        }

        if (time_count > 0) {
            const char *text = cursor;
            size_t text_len = (size_t) ((line + len) - cursor);

            while (text_len > 0 &&
                   (text[text_len - 1] == '\r' || text[text_len - 1] == ' ' || text[text_len - 1] == '\t')) {
                text_len--;
            }
            while (text_len > 0 && (*text == ' ' || *text == '\t')) { text++; text_len--; }

            if (text_len > 0) {
                int k;
                for (k = 0; k < time_count && out->count < YIEYU_LRC_MAX_LINES; ++k) {
                    yieyu_lrc_line *dst = &out->lines[out->count];
                    size_t copy = text_len < (sizeof(dst->text) - 1) ? text_len : (sizeof(dst->text) - 1);
                    dst->time_ms = times[k];
                    memcpy(dst->text, text, copy);
                    dst->text[copy] = '\0';
                    out->count++;
                }
            }
        }

        if (line_end == 0) break;
        line = line_end + 1;
    }

    {
        const long offset = parse_offset_ms(raw);
        if (offset != 0) {
            for (i = 0; i < out->count; ++i) {
                long t = out->lines[i].time_ms + offset;
                out->lines[i].time_ms = t > 0 ? t : 0;
            }
        }
    }

    for (i = 1; i < out->count; ++i) {
        yieyu_lrc_line key = out->lines[i];
        int j = i - 1;
        while (j >= 0 && out->lines[j].time_ms > key.time_ms) {
            out->lines[j + 1] = out->lines[j];
            j--;
        }
        out->lines[j + 1] = key;
    }
    return out->count;
}

/* ------------------------------------------------------------------------- */
/* 逐字歌词（网易云 yrc）                                                      */
/*                                                                            */
/* yrc 是同一个字段里混两种行：                                                 */
/*   {"t":-250,"c":[{"tx":"制作人: "}]}   ← JSON 元信息，丢掉                       */
/*   [0,10250](0,1700,0)作(1700,1700,0)词  ← [行开始,行时长](字开始,字时长,保留)字    */
/* 解析完按"字块"铺平输出，每个字块都带完整行文本，Kotlin 侧只做字段切分。          */
/* ------------------------------------------------------------------------- */

#define YIEYU_YRC_MAX_CHUNKS_PER_LINE 64

typedef struct {
    long start_ms;
    long dur_ms;
    char text[YIEYU_YRC_MAX_WORD_TEXT];
} yrc_chunk;

static long yrc_read_number(const char **cursor, const char *end) {
    long value = 0;
    int digits = 0;
    const char *p = *cursor;

    while (p < end && *p >= '0' && *p <= '9') {
        value = value * 10 + (*p - '0');
        p++;
        digits++;
    }
    if (digits == 0) return -1;
    *cursor = p;
    return value;
}

static void yrc_copy(char *dst, size_t capacity, const char *src, int len) {
    size_t n;
    if (capacity == 0) return;
    n = (size_t) len;
    if (n >= capacity) n = capacity - 1;
    memcpy(dst, src, n);
    dst[n] = '\0';
}

int yieyu_parse_yrc(const char *raw, yieyu_yrc_result *out) {
    const char *p;

    if (raw == NULL || out == NULL) return 0;
    out->count = 0;

    p = raw;
    while (*p != '\0' && out->count < YIEYU_YRC_MAX_ENTRIES) {
        const char *line_begin = p;
        const char *line_end;
        const char *q;
        long line_ms;
        long line_dur;
        yrc_chunk chunks[YIEYU_YRC_MAX_CHUNKS_PER_LINE];
        int chunk_count = 0;
        char line_text[YIEYU_YRC_MAX_LINE_TEXT];
        int line_len = 0;
        int i;

        while (*p != '\0' && *p != '\n' && *p != '\r') p++;
        line_end = p;
        while (*p == '\n' || *p == '\r') p++;

        if (line_begin == line_end) continue;
        /* JSON 元信息行（作词/作曲/制作人…）和空行一律跳过 */
        if (*line_begin != '[') continue;

        q = line_begin + 1;
        line_ms = yrc_read_number(&q, line_end);
        if (line_ms < 0 || q >= line_end || *q != ',') continue;
        q++;
        line_dur = yrc_read_number(&q, line_end);
        if (line_dur < 0 || q >= line_end || *q != ']') continue;
        q++;
        (void) line_dur; /* 行时长用不上：UI 按首字与末字推 */

        line_text[0] = '\0';
        while (q < line_end && chunk_count < YIEYU_YRC_MAX_CHUNKS_PER_LINE) {
            long word_ms = line_ms;
            long word_dur = 0;
            const char *text_begin;
            const char *text_end;
            int text_len;

            if (*q == '(') {
                const char *r = q + 1;
                long a = yrc_read_number(&r, line_end);
                long b = -1;
                long c = -1;
                if (a >= 0 && r < line_end && *r == ',') {
                    r++;
                    b = yrc_read_number(&r, line_end);
                }
                if (b >= 0 && r < line_end && *r == ',') {
                    r++;
                    c = yrc_read_number(&r, line_end);
                }
                if (c >= 0 && r < line_end && *r == ')') {
                    word_ms = a;
                    word_dur = b;
                    q = r + 1;
                }
            }

            text_begin = q;
            text_end = text_begin;
            while (text_end < line_end && *text_end != '(') text_end++;
            text_len = (int) (text_end - text_begin);

            if (text_len > 0) {
                yrc_chunk *chunk = &chunks[chunk_count++];
                chunk->start_ms = word_ms;
                chunk->dur_ms = word_dur;
                yrc_copy(chunk->text, sizeof(chunk->text), text_begin, text_len);
                if (line_len + text_len < (int) sizeof(line_text)) {
                    memcpy(line_text + line_len, text_begin, (size_t) text_len);
                    line_len += text_len;
                    line_text[line_len] = '\0';
                }
            }

            q = text_end;
            /* 文本为空又停在 '(' 上：这个括号不是时间标签，吃一个字符避免死循环 */
            if (q < line_end && *q == '(' && text_len == 0) {
                if (line_len + 1 < (int) sizeof(line_text)) {
                    line_text[line_len++] = '(';
                    line_text[line_len] = '\0';
                }
                q++;
            }
        }

        for (i = 0; i < chunk_count && out->count < YIEYU_YRC_MAX_ENTRIES; ++i) {
            yieyu_yrc_word *entry = &out->words[out->count++];
            entry->line_start_ms = line_ms;
            yrc_copy(entry->line_text, sizeof(entry->line_text), line_text, line_len);
            entry->word_start_ms = chunks[i].start_ms;
            entry->word_dur_ms = chunks[i].dur_ms;
            memcpy(entry->word_text, chunks[i].text, sizeof(entry->word_text));
            entry->word_text[sizeof(entry->word_text) - 1] = '\0';
        }
    }
    return out->count;
}
