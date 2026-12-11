/* 纯 C11：LRC / YRC 时间轴解析，替代 Kotlin 侧正则 */
#include "lrc_parser.h"

#include <string.h>

/* 时间戳上限：一周。超过视为畸形标签拒绝，防 minutes*60000 溢出（条目 12） */
#define YIEYU_MAX_TIME_MS 604800000L
#define YIEYU_MAX_OFFSET_MS 3600000L

static int is_digit(char c) { return c >= '0' && c <= '9'; }

/*
 * 带钳制的十进制累积：累积前查界，value 永不超过 cap，
 * 因此任意长的数字串都不会 signed overflow（UB）。
 * 返回消费的数字个数；*out 为钳制后的值，*clamped 标记是否钳过。
 */
static int read_clamped(const char **cursor, const char *end, long cap,
                        long *out, int *clamped) {
    const char *p = *cursor;
    long value = 0;
    int digits = 0;
    if (clamped) *clamped = 0;
    while (p < end && is_digit(*p)) {
        const int d = *p - '0';
        if (value > (cap - d) / 10) {
            value = cap;
            if (clamped) *clamped = 1;
        } else if (value < cap) {
            value = value * 10 + d;
        }
        p++;
        digits++;
    }
    *cursor = p;
    *out = value;
    return digits;
}

/*
 * UTF-8 安全拷贝：最多写 capacity-1 字节；若截断点落在多字节字符中间，
 * 回退到该字符的起始字节之前，绝不输出半个字符。返回实际写入字节数。
 */
static size_t copy_utf8_trunc(char *dst, size_t capacity, const char *src,
                              size_t len, int *truncated) {
    size_t n;
    if (capacity == 0) return 0;
    n = len < capacity - 1 ? len : capacity - 1;
    if (n < len) {
        if (truncated) *truncated = 1;
        /* src[n] 是续字节说明截断点在字符中间：退到字符起始处 */
        while (n > 0 && ((unsigned char) src[n] & 0xC0) == 0x80) n--;
    }
    memcpy(dst, src, n);
    dst[n] = '\0';
    return n;
}

/* 向定长缓冲追加一段文本（同样 UTF-8 安全截断），返回新长度 */
static size_t append_utf8_trunc(char *dst, size_t capacity, size_t cur_len,
                                const char *src, size_t len, int *truncated) {
    size_t room;
    size_t n;
    if (capacity == 0 || cur_len >= capacity - 1) {
        if (len > 0 && truncated) *truncated = 1;
        return cur_len;
    }
    room = capacity - 1 - cur_len;
    n = len < room ? len : room;
    if (n < len) {
        if (truncated) *truncated = 1;
        while (n > 0 && ((unsigned char) src[n] & 0xC0) == 0x80) n--;
    }
    memcpy(dst + cur_len, src, n);
    cur_len += n;
    dst[cur_len] = '\0';
    return cur_len;
}

static int parse_timestamp(const char *p, const char *end, long *out_ms,
                           const char **after) {
    long minutes = 0;
    long seconds = 0;
    long fraction = 0;
    int clamped = 0;

    if (p >= end || *p != '[') return 0;
    p++;

    if (read_clamped(&p, end, 100000L, &minutes, &clamped) == 0) return 0;
    if (clamped || p >= end || *p != ':') return 0;
    p++;

    if (read_clamped(&p, end, 359999L, &seconds, &clamped) == 0) return 0;
    if (clamped) return 0;

    if (p < end && (*p == '.' || *p == ':')) {
        int fdigits = 0;
        p++;
        /* 小数位任意多（4 位以上以前整行被拒）：取前 3 位为毫秒，其余消费掉 */
        while (p < end && is_digit(*p)) {
            if (fdigits < 3) fraction = fraction * 10 + (*p - '0');
            p++;
            fdigits++;
        }
        if (fdigits == 0) return 0;
        while (fdigits < 3) { fraction *= 10; fdigits++; }
    }

    if (p >= end || *p != ']') return 0;

    {
        /* minutes<=100000, seconds<=359999：乘积远在 long 范围内，再查总上限 */
        const long total = minutes * 60000L + seconds * 1000L + fraction;
        if (total > YIEYU_MAX_TIME_MS) return 0;
        *out_ms = total;
    }
    *after = p + 1;
    return 1;
}

/*
 * [offset:±ms] 只认独立标签行（条目 30）：整行（去首尾空白）恰好是该标签。
 * 正文里出现的 "[offset:..." 是歌词文本，不当标签；畸形的 offset 行不挡
 * 后面的合法 offset；第一个合法值生效。值钳制到 ±1 小时。
 */
static long parse_offset_ms(const char *raw) {
    static const char kTag[] = "[offset:";
    const size_t tag_len = sizeof(kTag) - 1;
    const char *line = raw;

    while (*line != '\0') {
        const char *line_end = strchr(line, '\n');
        const char *begin = line;
        const char *end = line_end ? line_end : line + strlen(line);
        const char *p;
        const char *q;
        int negative = 0;
        int clamped = 0;
        long value = 0;

        while (begin < end && (*begin == ' ' || *begin == '\t' || *begin == '\r')) begin++;
        while (end > begin && (end[-1] == ' ' || end[-1] == '\t' || end[-1] == '\r')) end--;

        if ((size_t) (end - begin) > tag_len &&
            strncmp(begin, kTag, tag_len) == 0) {
            p = begin + tag_len;
            while (p < end && (*p == ' ' || *p == '\t')) p++;
            if (p < end && (*p == '+' || *p == '-')) {
                negative = (*p == '-');
                p++;
            }
            q = p;
            if (read_clamped(&q, end, YIEYU_MAX_OFFSET_MS, &value, &clamped) > 0) {
                while (q < end && (*q == ' ' || *q == '\t')) q++;
                if (q < end && *q == ']' && q + 1 == end) {
                    return negative ? -value : value;
                }
            }
            /* 畸形 offset 行：继续找下一行，不返回 0 挡路 */
        }

        if (line_end == 0) break;
        line = line_end + 1;
    }
    return 0;
}

int yieyu_parse_lrc(const char *raw, yieyu_lrc_result *out) {
    const char *line;
    int i;

    if (raw == 0 || out == 0) return 0;
    out->count = 0;
    out->truncated = 0;
    line = raw;
    /* UTF-8 BOM 跳过，否则首行时间标签认不出来 */
    if ((unsigned char) line[0] == 0xEF && (unsigned char) line[1] == 0xBB &&
        (unsigned char) line[2] == 0xBF) {
        line += 3;
    }

    while (*line != '\0') {
        const char *line_end = strchr(line, '\n');
        size_t len = line_end ? (size_t) (line_end - line) : strlen(line);
        const char *cursor = line;
        const char *end = line + len;
        long times[YIEYU_LRC_MAX_TAGS_PER_LINE];
        int time_count = 0;
        int extra_tags = 0;

        while (cursor < end && (*cursor == ' ' || *cursor == '\t')) cursor++;
        for (;;) {
            long ts;
            const char *after;
            if (!parse_timestamp(cursor, end, &ts, &after)) break;
            if (time_count < YIEYU_LRC_MAX_TAGS_PER_LINE) {
                times[time_count++] = ts;
            } else {
                /* 第 9 个（现 33 个）起的时间标签仍要消费，不能漏进歌词文本 */
                extra_tags = 1;
            }
            cursor = after;
        }
        if (extra_tags) out->truncated = 1;

        if (time_count > 0) {
            const char *text = cursor;
            size_t text_len = (size_t) (end - cursor);
            int k;

            while (text_len > 0 &&
                   (text[text_len - 1] == '\r' || text[text_len - 1] == ' ' ||
                    text[text_len - 1] == '\t')) {
                text_len--;
            }
            while (text_len > 0 && (*text == ' ' || *text == '\t')) { text++; text_len--; }

            /* 空文本时间行保留（间奏/前奏高亮），以前被丢弃 */
            for (k = 0; k < time_count; ++k) {
                yieyu_lrc_line *dst;
                if (out->count >= YIEYU_LRC_MAX_LINES) {
                    out->truncated = 1;
                    break;
                }
                dst = &out->lines[out->count];
                dst->time_ms = times[k];
                copy_utf8_trunc(dst->text, sizeof(dst->text), text, text_len,
                                &out->truncated);
                out->count++;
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
                if (t < 0) t = 0;
                if (t > YIEYU_MAX_TIME_MS) t = YIEYU_MAX_TIME_MS;
                out->lines[i].time_ms = t;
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

typedef struct {
    long start_ms;
    long dur_ms;
    char text[YIEYU_YRC_MAX_WORD_TEXT];
} yrc_chunk;

/* 有符号数：负值钳到 0（负时间行以前整行被跳），幅度钳制防溢出 */
static int yrc_read_signed(const char **cursor, const char *end, long *out) {
    const char *p = *cursor;
    int negative = 0;
    int clamped = 0;
    long value = 0;
    if (p < end && (*p == '+' || *p == '-')) {
        negative = (*p == '-');
        p++;
    }
    if (read_clamped(&p, end, YIEYU_MAX_TIME_MS, &value, &clamped) == 0) return 0;
    *cursor = p;
    *out = negative ? 0 : value;
    return 1;
}

/* 在 p 处尝试解析 "(start,dur,reserved)" 字块标签；成功返回 1 并推进 cursor */
static int yrc_parse_word_tag(const char *p, const char *end, long *start_ms,
                              long *dur_ms, const char **after) {
    const char *r = p;
    long a, b, c;
    if (r >= end || *r != '(') return 0;
    r++;
    if (!yrc_read_signed(&r, end, &a)) return 0;
    if (r >= end || *r != ',') return 0;
    r++;
    if (!yrc_read_signed(&r, end, &b)) return 0;
    if (r >= end || *r != ',') return 0;
    r++;
    if (!yrc_read_signed(&r, end, &c)) return 0;
    if (r >= end || *r != ')') return 0;
    *start_ms = a;
    *dur_ms = b;
    *after = r + 1;
    return 1;
}

int yieyu_parse_yrc(const char *raw, yieyu_yrc_result *out) {
    const char *p;

    if (raw == NULL || out == NULL) return 0;
    out->count = 0;
    out->truncated = 0;

    p = raw;
    if ((unsigned char) p[0] == 0xEF && (unsigned char) p[1] == 0xBB &&
        (unsigned char) p[2] == 0xBF) {
        p += 3;
    }
    while (*p != '\0') {
        const char *line_begin = p;
        const char *line_end;
        const char *q;
        long line_ms;
        long line_dur;
        /* 256 字块 * ~272B ≈ 70KB：不能放栈上。thread_local 保证并发解析
         * 互不踩（与 JNI 侧 thread_local 结果结构体同一约定）。 */
        static _Thread_local yrc_chunk chunks[YIEYU_YRC_MAX_CHUNKS_PER_LINE];
        int chunk_count = 0;
        char line_text[YIEYU_YRC_MAX_LINE_TEXT];
        size_t line_len = 0;
        int i;

        while (*p != '\0' && *p != '\n' && *p != '\r') p++;
        line_end = p;
        while (*p == '\n' || *p == '\r') p++;

        while (line_begin < line_end &&
               (*line_begin == ' ' || *line_begin == '\t')) line_begin++;
        if (line_begin == line_end) continue;
        /* JSON 元信息行（作词/作曲/制作人…）和空行一律跳过 */
        if (*line_begin != '[') continue;

        q = line_begin + 1;
        if (!yrc_read_signed(&q, line_end, &line_ms)) continue;
        if (q >= line_end || *q != ',') continue;
        q++;
        if (!yrc_read_signed(&q, line_end, &line_dur)) continue;
        if (q >= line_end || *q != ']') continue;
        q++;

        line_text[0] = '\0';
        while (q < line_end) {
            long word_ms = line_ms;
            long word_dur = 0;
            const char *text_begin;
            const char *text_end;

            if (*q == '(') {
                const char *after;
                if (yrc_parse_word_tag(q, line_end, &word_ms, &word_dur, &after)) {
                    q = after;
                    if (q >= line_end || *q == '(') {
                        /* 空字块 (0,100,0)(100,100,0)字：不生成空字块，
                         * 更不能把下一个标签的 '(' 当字面文本吃掉导致错位 */
                        continue;
                    }
                }
                /* 不是合法标签的 '(' 是歌词文本（普通左括号），落到文本扫描 */
            }

            text_begin = q;
            text_end = text_begin;
            while (text_end < line_end) {
                if (*text_end == '(') {
                    long s, d;
                    const char *after;
                    /* 只在合法字块标签处断开；普通括号留在文本里，
                     * 且同时进 word_text 与 line_text，两边拼接一致 */
                    if (yrc_parse_word_tag(text_end, line_end, &s, &d, &after)) break;
                }
                text_end++;
            }

            if (text_end > text_begin) {
                const size_t text_len = (size_t) (text_end - text_begin);
                if (chunk_count < YIEYU_YRC_MAX_CHUNKS_PER_LINE) {
                    yrc_chunk *chunk = &chunks[chunk_count++];
                    chunk->start_ms = word_ms;
                    chunk->dur_ms = word_dur;
                    copy_utf8_trunc(chunk->text, sizeof(chunk->text),
                                    text_begin, text_len, &out->truncated);
                } else {
                    out->truncated = 1;
                }
                /* 行文本超限时截断追加（UTF-8 边界），不再整块丢弃 */
                line_len = append_utf8_trunc(line_text, sizeof(line_text),
                                             line_len, text_begin, text_len,
                                             &out->truncated);
            }
            q = text_end;
        }

        if (chunk_count == 0) {
            /* 有时间头但无字块（间奏行）：发一条空字块保留行高亮 */
            yieyu_yrc_word *entry;
            if (out->count >= YIEYU_YRC_MAX_ENTRIES) {
                out->truncated = 1;
                continue;
            }
            entry = &out->words[out->count++];
            entry->line_start_ms = line_ms;
            entry->line_text[0] = '\0';
            entry->word_start_ms = line_ms;
            entry->word_dur_ms = line_dur;
            entry->word_text[0] = '\0';
            continue;
        }

        for (i = 0; i < chunk_count; ++i) {
            yieyu_yrc_word *entry;
            if (out->count >= YIEYU_YRC_MAX_ENTRIES) {
                out->truncated = 1;
                break;
            }
            entry = &out->words[out->count++];
            entry->line_start_ms = line_ms;
            copy_utf8_trunc(entry->line_text, sizeof(entry->line_text),
                            line_text, line_len, &out->truncated);
            entry->word_start_ms = chunks[i].start_ms;
            entry->word_dur_ms = chunks[i].dur_ms;
            memcpy(entry->word_text, chunks[i].text, sizeof(entry->word_text));
            entry->word_text[sizeof(entry->word_text) - 1] = '\0';
        }
    }
    return out->count;
}
