// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_V23_H
#define CHIAKI_V23_H

/*
 * TAKION v23 EXPERIMENT -- PS Cloud only.
 *
 * WHY THIS EXISTS
 * ---------------
 * The PS Cloud audio channel set (audio_channel_type 0..9, including the four
 * mono pad-speaker lanes 6..9) is granted server-side and declared in
 * STREAMINFO at ~1.77 s. Everything the client sends after that point arrives
 * too late to influence it, and the only substantive thing it sends BEFORE it
 * -- the launch_spec in BIG -- is a sealed hybrid-encrypted envelope authored
 * by Sony's allocation service (RSA-2048 wrapped key + AES body; see
 * PROSPERO_CAPTURE_SPEC.md section 12.5). We can neither read nor forge it.
 *
 * That leaves exactly ONE client-controlled input that reaches the server
 * outside the seal: the negotiated Takion protocol version, agreed in
 * plaintext before BIG.
 *
 *   real PS5 : offers 9,10,11,13..21,23  -> server selects 23 -> 10 channels
 *   us       : offers [9]                -> pinned to 12      ->  5 channels
 *
 * Channel width must be validated by actually decoding the advertised
 * multistream layout. opus_packet_get_nb_channels() describes only the first
 * Opus substream (mono or stereo), not the total width of a multistream packet;
 * it cannot distinguish a stereo stream from a 6/8/12-channel multistream bed.
 *
 * WHAT SUCCESS LOOKS LIKE
 * -----------------------
 * We do NOT need a working v23 stream to answer the question. STREAMINFO is
 * plaintext and arrives before any AV packet must be parsed:
 *
 *   5 lanes  -> version is not the gate. Hypothesis dead. Set the flag to 0.
 *   10 lanes -> version IS the gate, and phase 2 (a real v23 AV parser,
 *               reversed from `another ps capture.pcapng`) becomes worth doing.
 *
 * A crash or garbage video immediately AFTER STREAMINFO is an EXPECTED outcome
 * of phase 1, not a failure -- v23 is aliased to the v12 AV parser below and
 * the AV header layout differs (v23 puts the channel discriminator in the low
 * nibble of offset 27, with the FEC class at offset 15). Read the log for the
 * channel table before judging the run.
 */

/*
 * RESULT (2026-08-29): THE ANSWER IS NO. Flag returned to 0.
 *
 * The experiment ran and succeeded as an experiment. The server accepted v23
 * with our EXISTING curve -- no P-521 needed to negotiate:
 *
 *     Takion config: protocol_version=23
 *     BANG received: server_version=23, encrypted_key_accepted=1,
 *                    version_accepted=1
 *
 * STREAMINFO arrived early, in plaintext, before the key exchange failed --
 * which is exactly what phase 1 was designed to capture. Decoded:
 *
 *     type 0   ch=12  48000  frame=480  fec=3  profileHeaders=[12, 8, 6, 2]
 *     type 2   ch=2    3000  frame=30   raw_pcm=1  fec=2
 *     type 3   ch=2    3000  frame=30   raw_pcm=1  fec=2
 *     type 4   ch=2    3000  frame=30   raw_pcm=1  fec=2
 *     type 5   ch=2    3000  frame=30   raw_pcm=1  fec=2
 *
 * FIVE lanes. No type 1, no types 6-9. Identical to what v12 grants.
 * The protocol version does NOT gate the pad-speaker lanes. Question closed.
 *
 * Two useful side results:
 *   - Type 0 is now byte-identical to the PS5's, ladder included. The claim
 *     elsewhere in this project that we only ever receive "one 2ch alternative"
 *     is STALE -- we get [12,8,6,2].
 *   - The whole difference between our grant and the PS5's is exactly five
 *     lanes: 1, 6, 7, 8, 9. Everything else matches.
 *
 * Why the session then died: the server's BANG carries a 133-byte ECDH key
 * (field 8, length 0x85) at v23, so v23 DOES use P-521 for key agreement even
 * though it negotiates without it. Our secp256k1 group cannot parse that point
 * -> "failed to derive secret from bang". Finishing that work is possible
 * (CHIAKI_V23_USE_P521 below) but pointless: it would buy the same five lanes.
 *
 * Leave this at 0. Turning it on breaks cloud streaming.
 */
/*
 * REOPENED 2026-09-04. The v23 run above was read as "version is not the gate".
 * That conclusion does not follow, because 23 is OUT OF RANGE for the server.
 *
 * remoteplay_server validator @0x169910 opens with:
 *      add esi, -9 ; cmp esi, 0xb ; ja <fail>
 * so it only accepts categories 9..20. Version 23 falls straight through to
 * "false", and the padspk lane is then rejected by name @0x21C001. Version 12
 * fails too, via its mask 0xDF (rejects values >= 8). Feature id for the pad
 * speaker lane is 10.
 *
 * Categories that DO permit feature 10:
 *      15,16,17 -> threshold < 0xD      18 -> < 0x10   19 -> < 0x11   20 -> < 0x13
 *
 * We have tested 12 (rejects) and 23 (out of range). The entire 15..20 window
 * that actually permits it has never been tried. That is what this now selects.
 *
 * P-521 is NOT needed for this run: STREAMINFO arrives in plaintext before the
 * key exchange fails, which is exactly how the v23 lane list above was read.
 * Expect the session to die after STREAMINFO. Read the lane table, not the video.
 */
#define CHIAKI_CLOUD_TAKION_V23 1

/* Which version to offer/speak on PS Cloud. The cloud client accepts through 23. */
/*
 * 23 reproduces the PS5's own offer. The earlier STREAMINFO failure diagnosis
 * was wrong: a HEARTBEAT (08 03) and duplicate/reorder warning were immediately
 * followed by the real 679-byte STREAMINFO. Version 19 remains selected as the
 * controlled baseline. Before selecting 23 for a full stream, the outgoing
 * feature-17 extension must be limited to VIDEO/AUDIO packets; the receive and
 * MAC/key-position paths already use that scope.
 */
#define CHIAKI_CLOUD_TAKION_VER 19

/* PS5 GKP advertises category 14 and selects P-521 for v13+.  The allocator
 * launchspec must carry Sony's complete protocol-support object as well. */
#define CHIAKI_KRATOS_TAKION_VER 14

/*
 * CURVE, deliberately INDEPENDENT of the version above.
 *
 * The PS5 that negotiated v23 also used P-521 (its BIG carries a 133-byte
 * ecdh_pub_key = 1 + 66 + 66). That is an observation, NOT evidence that v23
 * requires P-521 -- the two merely co-occur in the same client.
 *
 * Against the idea that the version selects the curve: versions 9 and 12
 * interoperate fine with the 65-byte keys we send today, so the version has
 * never determined the curve before. The server accepts our current curve right
 * now. The PS5 may simply use a stronger curve because it is a PS5.
 *
 * So try the SMALL change first: v23 with the curve we already use. Only if the
 * server rejects our BIG (no BANG, or BANG with version_accepted = 0) is
 * P-521 worth switching on -- and note that turning it on also drags in the
 * unresolved 66 -> 32 KDF question below, which is the single riskiest unknown
 * in this whole experiment. Keep them apart.
 *
 *   0 = keep the existing curve (secp256k1, 65-byte keys)   <- try this first
 *   1 = P-521 (133-byte keys), matching the PS5
 */
/*
 * 2026-09-04: the curve IS version-gated, and the rule is now known exactly.
 * Takion feature 5 (client 0x240934 / server 0x06B904, "Initializing Crypt for
 * Stream"): permitted -> P-521 (field 0x42=66, point 0x85=133); denied ->
 * secp256k1 (32/65). Permitted for categories 10 and 13..20; DENIED for 9, 11, 12.
 * That is why v12 cloud works on 65-byte keys and v16 does not.
 * Any padspk-capable version (15..20) therefore requires P-521.
 */
#define CHIAKI_V23_USE_P521 1

/*
 * Takion category for REMOTE PLAY (PS5). 12 = upstream behaviour, no padspk;
 * 15..20 permit feature 10 so a declared "padspk" channel survives the server's
 * name filter. 19 verified working on local Remote Play with chiaki-ng.
 */
#define CHIAKI_RP_TAKION_VER 19

/*
 * ECDH KDF MODE -- the one genuine unknown in this experiment.
 *
 * v23 uses P-521: the PS5's BIG carries a 133-byte public key (1 + 2*66) and a
 * 64-byte signature, where v12 uses 65-byte keys. ECDH_compute_key on P-521
 * yields a 66-byte shared secret, but chiaki's gkcrypt HMAC path is built
 * around CHIAKI_ECDH_SECRET_SIZE == 32.
 *
 * How Sony reduces 66 -> 32 is NOT observable in the capture (it is internal to
 * key derivation), so it has to be brute-forced. Three candidates, one per run:
 *
 *   0 = first 32 bytes of the 66-byte secret   (try this first)
 *   1 = last  32 bytes of the 66-byte secret
 *   2 = SHA-256 over the whole 66-byte secret
 *
 * WRONG MODE => BANG is accepted but every subsequent GMAC fails and the
 * session dies shortly after. That failure is indistinguishable from several
 * other faults, so change ONE thing at a time and keep the logs.
 */
#define CHIAKI_V23_ECDH_KDF_MODE 2

#endif // CHIAKI_V23_H
