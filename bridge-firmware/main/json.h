// Just enough JSON for the app's flat messages: {"t":"dial","number":"..."}.
#pragma once

#include <stdbool.h>
#include <stddef.h>

typedef struct {
    char *buf;
    size_t cap, len;
    bool ok, first;
} jw_t;

void jw_begin(jw_t *w, char *buf, size_t cap);
void jw_str(jw_t *w, const char *key, const char *val);
void jw_bool(jw_t *w, const char *key, bool val);
void jw_int(jw_t *w, const char *key, long long val);
const char *jw_end(jw_t *w);   // NULL if it didn't fit

// Top-level fields of an object. False if missing or of another type.
bool js_str(const char *js, size_t len, const char *key, char *out, size_t cap);
bool js_bool(const char *js, size_t len, const char *key, bool *out);
bool js_int(const char *js, size_t len, const char *key, long long *out);
