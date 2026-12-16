#include "crypto.h"

#include <string.h>
#include "esp_log.h"
#include "esp_random.h"

static const char *TAG = "crypto";

bool crypto_init(void)
{
    psa_status_t st = psa_crypto_init();
    if (st != PSA_SUCCESS) {
        ESP_LOGE(TAG, "psa_crypto_init failed: %d", (int)st);
        return false;
    }
    return true;
}

void sm_hmac(const void *key, size_t klen, const part_t *parts, int nparts, uint8_t out[32])
{
    memset(out, 0, 32);
    psa_key_attributes_t a = PSA_KEY_ATTRIBUTES_INIT;
    psa_set_key_type(&a, PSA_KEY_TYPE_HMAC);
    psa_set_key_usage_flags(&a, PSA_KEY_USAGE_SIGN_MESSAGE);
    psa_set_key_algorithm(&a, PSA_ALG_HMAC(PSA_ALG_SHA_256));
    psa_key_id_t id;
    if (psa_import_key(&a, key, klen, &id) != PSA_SUCCESS) {
        ESP_LOGE(TAG, "hmac key import failed");
        return;
    }
    psa_mac_operation_t op = PSA_MAC_OPERATION_INIT;
    size_t olen = 0;
    bool ok = psa_mac_sign_setup(&op, id, PSA_ALG_HMAC(PSA_ALG_SHA_256)) == PSA_SUCCESS;
    for (int i = 0; ok && i < nparts; i++) {
        ok = psa_mac_update(&op, parts[i].p, parts[i].n) == PSA_SUCCESS;
    }
    ok = ok && psa_mac_sign_finish(&op, out, 32, &olen) == PSA_SUCCESS && olen == 32;
    if (!ok) {
        psa_mac_abort(&op);
        memset(out, 0, 32);
        ESP_LOGE(TAG, "hmac failed");
    }
    psa_destroy_key(id);
}

bool same_bytes(const uint8_t *a, const uint8_t *b, size_t n)
{
    uint8_t d = 0;
    for (size_t i = 0; i < n; i++) d |= a[i] ^ b[i];
    return d == 0;
}

void random_bytes(void *buf, size_t n)
{
    // The radio is on (Wi-Fi and Bluetooth), so this is the hardware RNG.
    esp_fill_random(buf, n);
}

bool gcm_key_set(gcm_key_t *k, const uint8_t key[32])
{
    gcm_key_clear(k);
    psa_key_attributes_t a = PSA_KEY_ATTRIBUTES_INIT;
    psa_set_key_type(&a, PSA_KEY_TYPE_AES);
    psa_set_key_bits(&a, 256);
    psa_set_key_usage_flags(&a, PSA_KEY_USAGE_ENCRYPT | PSA_KEY_USAGE_DECRYPT);
    psa_set_key_algorithm(&a, PSA_ALG_GCM);
    if (psa_import_key(&a, key, 32, &k->id) != PSA_SUCCESS) return false;
    k->set = true;
    return true;
}

void gcm_key_clear(gcm_key_t *k)
{
    if (k->set) psa_destroy_key(k->id);
    k->set = false;
}

static void nonce_for(uint64_t ctr, uint8_t n[12])
{
    memset(n, 0, 12);
    for (int i = 0; i < 8; i++) n[11 - i] = (uint8_t)(ctr >> (8 * i));
}

bool gcm_seal(gcm_key_t *k, uint64_t ctr, const uint8_t *in, size_t len, uint8_t *out)
{
    if (!k->set) return false;
    uint8_t n[12];
    nonce_for(ctr, n);
    size_t olen = 0;
    return psa_aead_encrypt(k->id, PSA_ALG_GCM, n, sizeof(n), NULL, 0, in, len,
                            out, len + 16, &olen) == PSA_SUCCESS && olen == len + 16;
}

bool gcm_open(gcm_key_t *k, uint64_t ctr, const uint8_t *in, size_t len, uint8_t *out)
{
    if (!k->set || len < 16) return false;
    uint8_t n[12];
    nonce_for(ctr, n);
    size_t olen = 0;
    return psa_aead_decrypt(k->id, PSA_ALG_GCM, n, sizeof(n), NULL, 0, in, len,
                            out, len - 16, &olen) == PSA_SUCCESS && olen == len - 16;
}
