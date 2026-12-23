// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_ECDH_H
#define CHIAKI_ECDH_H

#include "common.h"

#include <stdlib.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#ifdef CHIAKI_LIB_ENABLE_MBEDTLS
#include "mbedtls/ecdh.h"
#include "mbedtls/ctr_drbg.h"
#endif


#define CHIAKI_ECDH_SECRET_SIZE 32
/*
 * P-521 yields a 66-byte shared secret and the console uses it WHOLE as the HMAC
 * key in generateKeyIV (gaikai-player 0x24D270 takes the secret AND its length;
 * see PS5_PROGRESS.md). There is no 66 -> 32 reduction. Buffers must therefore be
 * sized for the max and the real length carried alongside.
 */
#define CHIAKI_ECDH_SECRET_SIZE_MAX 66

typedef struct chiaki_ecdh_t
{
// the following lines may lead to memory corruption
// CHIAKI_LIB_ENABLE_MBEDTLS must be defined
// globally (whole project)
#ifdef CHIAKI_LIB_ENABLE_MBEDTLS
	// mbedtls ecdh context
	mbedtls_ecdh_context ctx;
	// deterministic random bit generator
	mbedtls_ctr_drbg_context drbg;
#else
	struct ec_group_st *group;
	struct ec_key_st *key_local;
#endif
	size_t secret_size;   /* 32 for secp256k1/P-256, 66 for P-521 */
} ChiakiECDH;

CHIAKI_EXPORT ChiakiErrorCode chiaki_ecdh_init(ChiakiECDH *ecdh);
CHIAKI_EXPORT ChiakiErrorCode chiaki_ecdh_init_p256(ChiakiECDH *ecdh); // Cloud Play: P-256 curve (65-byte keys)
/*
 * Takion v23: P-521 (secp521r1). Produces 133-byte uncompressed public keys,
 * matching the real PS5 client's BIG (1 + 2*66). The resulting 66-byte ECDH
 * secret is reduced to CHIAKI_ECDH_SECRET_SIZE inside chiaki_ecdh_derive_secret
 * according to CHIAKI_V23_ECDH_KDF_MODE. See chiaki/v23.h.
 */
CHIAKI_EXPORT ChiakiErrorCode chiaki_ecdh_init_p521(ChiakiECDH *ecdh);
CHIAKI_EXPORT void chiaki_ecdh_fini(ChiakiECDH *ecdh);
CHIAKI_EXPORT ChiakiErrorCode chiaki_ecdh_get_local_pub_key(ChiakiECDH *ecdh, uint8_t *key_out, size_t *key_out_size, const uint8_t *handshake_key, uint8_t *sig_out, size_t *sig_out_size);
CHIAKI_EXPORT size_t chiaki_ecdh_secret_size(ChiakiECDH *ecdh);
CHIAKI_EXPORT ChiakiErrorCode chiaki_ecdh_derive_secret(ChiakiECDH *ecdh, uint8_t *secret_out, const uint8_t *remote_key, size_t remote_key_size, const uint8_t *handshake_key, const uint8_t *remote_sig, size_t remote_sig_size);
CHIAKI_EXPORT ChiakiErrorCode chiaki_ecdh_set_local_key(ChiakiECDH *ecdh, const uint8_t *private_key, size_t private_key_size, const uint8_t *public_key, size_t public_key_size);

#ifdef __cplusplus
}
#endif

#endif // CHIAKI_ECDH_H
