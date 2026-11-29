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
