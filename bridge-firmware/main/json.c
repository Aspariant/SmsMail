#include "json.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// ---- writing ----

static void put(jw_t *w, const char *s, size_t n)
{
    if (!w->ok) return;
    if (w->len + n + 1 > w->cap) {
        w->ok = false;
        return;
    }
    memcpy(w->buf + w->len, s, n);
    w->len += n;
    w->buf[w->len] = 0;
}

static void put_s(jw_t *w, const char *s) { put(w, s, strlen(s)); }

static void put_quoted(jw_t *w, const char *s)
{
    put(w, "\"", 1);
    for (const unsigned char *p = (const unsigned char *)s; *p; p++) {
        char esc[8];
        if (*p == '"' || *p == '\\') {
            esc[0] = '\\';
            esc[1] = (char)*p;
            put(w, esc, 2);
        } else if (*p < 0x20) {
            snprintf(esc, sizeof(esc), "\\u%04x", *p);
            put_s(w, esc);
        } else {
            put(w, (const char *)p, 1);
        }
    }
    put(w, "\"", 1);
}

static void key(jw_t *w, const char *k)
{
    if (!w->first) put(w, ",", 1);
    w->first = false;
    put_quoted(w, k);
    put(w, ":", 1);
}

void jw_begin(jw_t *w, char *buf, size_t cap)
{
    w->buf = buf;
    w->cap = cap;
    w->len = 0;
    w->ok = cap > 0;
    w->first = true;
    if (cap) buf[0] = 0;
    put(w, "{", 1);
}

void jw_str(jw_t *w, const char *k, const char *v)
{
    key(w, k);
    put_quoted(w, v ? v : "");
}

void jw_bool(jw_t *w, const char *k, bool v)
{
    key(w, k);
    put_s(w, v ? "true" : "false");
}

void jw_int(jw_t *w, const char *k, long long v)
{
    char n[24];
    snprintf(n, sizeof(n), "%lld", v);
    key(w, k);
    put_s(w, n);
}

const char *jw_end(jw_t *w)
{
    put(w, "}", 1);
    return w->ok ? w->buf : NULL;
}

// ---- reading ----

static const char *ws(const char *p, const char *e)
{
    while (p < e && (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r')) p++;
    return p;
}

// p at the opening quote; returns just past the closing one, or NULL.
static const char *skip_string(const char *p, const char *e)
{
    for (p++; p < e; p++) {
        if (*p == '\\') {
            p++;
        } else if (*p == '"') {
            return p + 1;
        }
    }
    return NULL;
}

static const char *skip_value(const char *p, const char *e)
{
    p = ws(p, e);
    if (p >= e) return NULL;
    if (*p == '"') return skip_string(p, e);
    if (*p == '{' || *p == '[') {
        int depth = 0;
        while (p < e) {
            if (*p == '"') {
                p = skip_string(p, e);
                if (!p) return NULL;
                continue;
            }
            if (*p == '{' || *p == '[') depth++;
            else if (*p == '}' || *p == ']') {
                if (--depth == 0) return p + 1;
            }
            p++;
        }
        return NULL;
    }
    const char *s = p;
    while (p < e && *p != ',' && *p != '}' && *p != ']' && *p != ' ' && *p != '\t' &&
           *p != '\n' && *p != '\r') {
        p++;
    }
    return p > s ? p : NULL;
}

static bool find(const char *js, size_t len, const char *k, const char **vs, const char **ve)
{
    const char *p = js, *e = js + len;
    size_t klen = strlen(k);
    p = ws(p, e);
    if (p >= e || *p != '{') return false;
    p++;
    for (;;) {
        p = ws(p, e);
        if (p >= e || *p != '"') return false;
        const char *ks = p + 1;
        const char *kend = skip_string(p, e);
        if (!kend) return false;
        bool match = (size_t)(kend - 1 - ks) == klen && memcmp(ks, k, klen) == 0;
        p = ws(kend, e);
        if (p >= e || *p != ':') return false;
        p = ws(p + 1, e);
        const char *v = p;
        const char *vend = skip_value(p, e);
        if (!vend) return false;
        if (match) {
            *vs = v;
            *ve = vend;
            return true;
        }
        p = ws(vend, e);
        if (p < e && *p == ',') {
            p++;
            continue;
        }
        return false;
    }
}

static int hex4(const char *p)
{
    int v = 0;
    for (int i = 0; i < 4; i++) {
        char c = p[i];
        v <<= 4;
        if (c >= '0' && c <= '9') v |= c - '0';
        else if (c >= 'a' && c <= 'f') v |= c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') v |= c - 'A' + 10;
        else return -1;
    }
    return v;
}

static size_t utf8(unsigned cp, char *o)
{
    if (cp < 0x80) { o[0] = (char)cp; return 1; }
    if (cp < 0x800) { o[0] = (char)(0xC0 | (cp >> 6)); o[1] = (char)(0x80 | (cp & 0x3F)); return 2; }
    if (cp < 0x10000) {
        o[0] = (char)(0xE0 | (cp >> 12));
        o[1] = (char)(0x80 | ((cp >> 6) & 0x3F));
        o[2] = (char)(0x80 | (cp & 0x3F));
        return 3;
    }
    o[0] = (char)(0xF0 | (cp >> 18));
    o[1] = (char)(0x80 | ((cp >> 12) & 0x3F));
    o[2] = (char)(0x80 | ((cp >> 6) & 0x3F));
    o[3] = (char)(0x80 | (cp & 0x3F));
    return 4;
}

bool js_str(const char *js, size_t len, const char *k, char *out, size_t cap)
{
    const char *v, *ve;
    if (!cap || !find(js, len, k, &v, &ve) || *v != '"') return false;
    const char *p = v + 1, *e = ve - 1;  // between the quotes
    size_t n = 0;
    while (p < e) {
        char tmp[4];
        size_t tl = 1;
        if (*p != '\\') {
            tmp[0] = *p++;
        } else {
            p++;
            if (p >= e) return false;
            char c = *p++;
            switch (c) {
            case 'n': tmp[0] = '\n'; break;
            case 't': tmp[0] = '\t'; break;
            case 'r': tmp[0] = '\r'; break;
            case 'b': tmp[0] = '\b'; break;
            case 'f': tmp[0] = '\f'; break;
            case 'u': {
                if (e - p < 4) return false;
                int cp = hex4(p);
                if (cp < 0) return false;
                p += 4;
                if (cp >= 0xD800 && cp <= 0xDBFF && e - p >= 6 && p[0] == '\\' && p[1] == 'u') {
                    int lo = hex4(p + 2);
                    if (lo >= 0xDC00 && lo <= 0xDFFF) {
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                        p += 6;
                    }
                }
                tl = utf8((unsigned)cp, tmp);
                break;
            }
            default: tmp[0] = c; break;  // \" \\ \/
            }
        }
        if (n + tl + 1 > cap) return false;
        memcpy(out + n, tmp, tl);
        n += tl;
    }
    out[n] = 0;
    return true;
}

bool js_bool(const char *js, size_t len, const char *k, bool *out)
{
    const char *v, *ve;
    if (!find(js, len, k, &v, &ve)) return false;
    if (ve - v == 4 && memcmp(v, "true", 4) == 0) { *out = true; return true; }
    if (ve - v == 5 && memcmp(v, "false", 5) == 0) { *out = false; return true; }
    return false;
}

bool js_int(const char *js, size_t len, const char *k, long long *out)
{
    const char *v, *ve;
    if (!find(js, len, k, &v, &ve) || ve - v > 30) return false;
    char n[32];
    memcpy(n, v, ve - v);
    n[ve - v] = 0;
    char *end;
    long long x = strtoll(n, &end, 10);
    if (end == n) return false;
    *out = x;
    return true;
}
