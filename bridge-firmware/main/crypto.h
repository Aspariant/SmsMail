// HMAC-SHA256 and AES-256-GCM matching the app's SecureChannel exactly.
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "psa/crypto.h"

typedef struct {
    const void *p;
    size_t n;
} part_t;

#define PART(ptr, len) ((part_t){ (ptr), (len) })
#define PART_STR(s)    ((part_t){ (s), sizeof(s) - 1 })

typedef struct {
    psa_key_id_t id;
    bool set;
} gcm_key_t;

bool crypto_init(void);
void sm_hmac(const void *key, size_t klen, const part_t *parts, int nparts, uint8_t out[32]);
bool same_bytes(const uint8_t *a, const uint8_t *b, size_t n);  // constant time
void random_bytes(void *buf, size_t n);

bool gcm_key_set(gcm_key_t *k, const uint8_t key[32]);
void gcm_key_clear(gcm_key_t *k);
// The nonce is 4 zero bytes then the 64-bit counter, big-endian, as in the app.
// seal: out gets len + 16 bytes (ciphertext, then tag). open: in is len bytes
// including the tag, out gets len - 16 bytes.
bool gcm_seal(gcm_key_t *k, uint64_t ctr, const uint8_t *in, size_t len, uint8_t *out);
bool gcm_open(gcm_key_t *k, uint64_t ctr, const uint8_t *in, size_t len, uint8_t *out);
