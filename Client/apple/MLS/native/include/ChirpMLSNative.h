#ifndef CHIRP_MLS_NATIVE_H
#define CHIRP_MLS_NATIVE_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct ChirpMLSContext ChirpMLSContext;
typedef struct { const uint8_t *ptr; size_t len; } ChirpBytes;
typedef struct { uint8_t *ptr; size_t len; size_t capacity; } ChirpBuffer;

/* One context per site/session. Inputs are borrowed for this call only.
 * Binary IDs are 32 bytes, hashes 48 bytes, scalar arguments unsigned big-endian
 * uint64. Strings are exact UTF-8 bytes. Brackets denote deterministic CBOR
 * arrays. A device bundle is [account_id, pinned_account_public_key, [COSE bytes...]].
 * The host supplies the expected account/root, checks revocation and selects
 * the locally trusted peer bundle for each room link. Never trust a relay's
 * choice of bundle. SAS exchanges the hashes of these already supplied certs.
 * The first flight includes the temporary public key and a commitment to
 * the initiator ciphertext. The reply commits to both responder ciphertexts
 * before the initiator reveals its nonce. A mismatch consumes the exchange.
 * Signed payloads start with [6, kind, sid, origin, ...]. The suffixes are
 * delegation [generation, not_before, not_after, online_key], manifest
 * [generation, H(delegation)], device [account, device, H(parent), sig,
 * login, peer], and revoke [account, H(issuer_cert), device, H(target_cert)].
 * H is SHA-384 of the exact tagged bytes, or the raw root for a first device.
 * Wipe caller-owned secret copies. Do not log inputs or outputs.
 */
enum ChirpOperation {
  CHIRP_ACCOUNT_NEW=1, /* () -> root seed (32) || sync key (32) || account ID (32) */
  CHIRP_DEVICE_NEW=2, /* () -> signing seed (32) || login seed (64) || peer seed (64) */
  CHIRP_SIGN_PUBLIC=3, /* signing seed -> public key */
  CHIRP_KEM_PUBLIC=4, /* KEM seed -> public key */
  CHIRP_ISSUE=5, /* parent bundle (empty chain for root), issuer seed, device ID, sig, login, peer public keys -> COSE */
  CHIRP_VERIFY_DEVICE=6, /* bundle -> [account, device, sig, login, peer, certificate hash] */
  CHIRP_REVOKE=7, /* signer bundle, signer seed, target bundle -> COSE */
  CHIRP_VERIFY_REVOKE=8, /* signer bundle, target bundle, COSE */
  CHIRP_DELEGATE=9, /* root seed, generation, start, end (Unix seconds), online public key -> COSE */
  CHIRP_MANIFEST=10, /* online seed, generation, delegation -> COSE */
  /* v2 plaintext: CHIRP_ACCOUNT_NEW output for "chirpkey", root seed (32) for "chirproot". */
  CHIRP_BACKUP=11, /* kind, password, plaintext -> file */
  CHIRP_RESTORE=12, /* kind, password, file -> plaintext */

  CHIRP_TLS_START=20, /* root pin, root public key, root DER, delegation, manifest, minimum generation -> verified generation */
  CHIRP_TLS_FEED=21, /* TLS bytes (arbitrary fragmentation) -> plaintext. Drain after each feed. */
  CHIRP_TLS_DRAIN=22, /* () -> queued TLS bytes, including initial ClientHello */
  CHIRP_TLS_SEND=23, /* plaintext -> TLS bytes */
  CHIRP_TLS_BINDING=24, /* () -> 48 bytes, only after authenticated handshake */
  CHIRP_LOGIN=25, /* own bundle, login seed, challenge -> MAC bound to this context's TLS */
  CHIRP_TLS_CLOSE=26,
  /* Requires a completed TLS handshake. Pass the COSE bytes extracted from
   * /status, expected account ID, device ID, pinned account public key, fresh
   * 32-byte nonce, and minimum account revision (uint64). The device-status
   * signed suffix is [generation, nonce, issued, refresh, expires, revision,
   * account, root, device, chain, account_banned, device_revoked, evidence].
   * Evidence is [statement, signer_chain] for a member revocation, else null.
   * Result: [generation, revision, issued, refresh, expires, account_banned,
   *          device_revoked, device_bundle, revoker_cert_hash_or_null].
   * Times are Unix seconds. Issuance permits 5 seconds of clock skew. Persist
   * the revision even on denial. Success authenticates the status only. Deny
   * access if either flag is true or expiry has passed. Refresh with a new nonce. */
  CHIRP_VERIFY_STATUS=27,
  CHIRP_TLS_ONLINE_EXPIRY=28, /* () -> root-signed delegation expiry (uint64 big-endian Unix seconds), after authenticated handshake */

  /* I sends start, R sends reply, I sends opening, R sends ciphertexts,
   * I receives them. Both compare the displayed ASCII dddd-dddd-dddd,
   * explicitly confirm locally and then verify the opposite direction. */
  CHIRP_SAS_START=30, /* own bundle, peer bundle, own peer seed -> first */
  CHIRP_SAS_REPLY=31, /* same args, first -> reply */
  CHIRP_SAS_RECEIVE=32, /* message -> next message or empty */
  CHIRP_SAS_CODE=33,
  CHIRP_SAS_CONFIRM=34, /* locally compared code -> outbound tag */
  CHIRP_SAS_FINISH=35, /* inbound tag -> 48-byte peer hash; candidate mode appends a one-use 32-byte box key */
  CHIRP_SAS_CANCEL=36,
  /* Candidate = CBOR [6, "pair-candidate", sid, origin, device_id, sig, login, peer].
   * Only this mode of SAS_FINISH returns peer hash (48) || one-use box key (32).
   * Seal the account sync key with AES-256-GCM, random 12-byte nonce, AAD device_id.
   * FINISH consumes the verified exchange. No key export before both tags match. */
  CHIRP_CANDIDATE_START=37, /* candidate, issuer bundle, candidate peer seed, relay session ID */
  CHIRP_CANDIDATE_REPLY=38, /* issuer bundle, candidate, issuer peer seed, first, session ID */

  /* Supply the locally selected room_id (case-sensitive ASCII [A-Za-z0-9_-]{1,64}).
   * Each round binds its CBOR text encoding in the consent digest / MLS group ID. */
  CHIRP_ROOM_ENTER=40, /* room_id, room session, own entry, own bundle */
  /* After ROUND_START, run pqKK once per new pair of entries in this room
   * session. The round argument guards against stale calls. Matching retries
   * return the original response. Conflicts cannot replace an established pair. */
  CHIRP_PAIR_START=41, /* round, peer entry, trusted peer bundle, own peer seed -> first (smaller device ID initiates) */
  CHIRP_PAIR_REPLY=42, /* same args, first -> second */
  CHIRP_PAIR_FINISH=43, /* round, peer entry, second or third -> third or empty */
  CHIRP_REMOVE=44, /* entry. Erase its link and discard any candidate or active round containing it.
                      Removing the local entry closes the admission and erases all links. */
  CHIRP_ROOM_LEAVE=45,
  CHIRP_RETIRE=46, /* discard active, dependent candidate and grace, invalidate bindings */

  /* All lists are sorted by entry bytes. Outbound tag rows concatenate
   * one 32-byte tag per other recipient. Inbound rows concatenate the tags
   * addressed to this entry, one per other sender in the same order. */
  /* offer = [entry, challenge, leaf signing key, MLS KeyPackageRef or empty]. */
  CHIRP_PREPARE=50, /* round, creator entry -> [offer, package bytes (empty for creator)] */
  CHIRP_CONSENT=51, /* round, [all offers] -> outbound consent row */
  CHIRP_BUILD=52, /* round, inbound consent row, [noncreator package bytes] (creator) or Welcome bytes (joiner)
                    -> [Welcome bytes or empty, confirmation hash, outbound ready row] */
  CHIRP_ACTIVATE=53, /* first/add/rebuild only. round, confirmation hash, inbound ready row,
                       remaining grace ms (0..1000), after TRUST_CHECK, ordered switch and SWITCH_BEGIN.
                       Only previous members may receive delayed voice. Obtain a new permit. */
  CHIRP_DISCARD=54, /* round, drop matching candidate and unfinished handshakes. Keep established pairs.
                       Also REMOVE tentative peers when both endpoints cannot prove completion. */
  /* 55 and 56 retired permanently. */
  CHIRP_CHAT_TEXT=57, /* UTF-8 text -> packet */
  CHIRP_CHAT_FILE=58, /* file descriptor -> packet */
  CHIRP_CHAT_OPEN=59, /* packet -> sender entry || kind byte (0 text, 1 descriptor) || plaintext */
  CHIRP_VERIFY_READY=60, /* round, confirmation hash, inbound ready row, [inbound 26-byte trust boxes] */
  /* 61 and 62 retired permanently. No standalone host-supplied progress. */
  CHIRP_ROUND_START=63, /* round, CBOR(R), CBOR(T). R = [[entry, account, device, certificate hash], ...].
                           Include self. Entry order is strictly increasing, each ID column unique.
                           T = [kind, base, roster_revision] (exactly three items).
                           Only rotate has a base (active round), first/add/rebuild use null.
                           Existing members check the actual add base in state and switch.
                           Authorize first. Only this frozen list selects pairs and tag order.
                           An unchanged or single-addition roster keeps the valid active round.
                           Use REMOVE immediately on loss of peer trust. The 120 s hard deadline
                           starts here. Repeats, readiness and activation never reset it. */
  CHIRP_PERMIT_BEGIN=64, /* round, state byte (0..4) -> [single-use ticket, audio_boxes, trust_boxes].
                           Trust boxes are 42 bytes even before the first grant.
                           After a grant from 76, the first 64 already sends 37-byte audio boxes.
                           Audio sequence exhaustion repeats that peer's final audio packet.
                           Trust sequence exhaustion stops generation and requires a new round. */
  CHIRP_PERMIT_FINISH=65, /* verified response round, ticket, ttl_ms, refresh_ms, encoded audio_boxes, encoded trust_boxes
                           -> [[null or [state, remaining_ms], ...], false, []].
                           Echo freshness limits UI only. Authenticated monotone progress prunes Rx.
                           The last two positions are reserved and constant. */
  CHIRP_AUTH_BEGIN=66, /* sample before measuring remaining verified identity authorization */
  CHIRP_AUTH_FINISH=67, /* remaining milliseconds, rounded down. Required before ROUND_START. */
  CHIRP_SWITCH_BEGIN=68, /* round. Anchor once before measuring grace and ages for 53 or 76. */
  CHIRP_SUSPEND=69, /* active round, keep existing audio receive grant (one byte, 0 or 1).
                     Permanently stop sending and renewing this base. Keep ordered chat input. */

  /* chirp-room-security-v1. All box arrays omit self, in R order, [] for solo.
   * Inbound permit audio and trust boxes allow null slots. Outbound audio boxes
   * are all null before the first grant. Outbound trust boxes are never null.
   * No report key leaves the core. */
  CHIRP_TRUST_SET=70, /* round, two-byte big-endian verified mask -> uint64 row revision.
                        Bit i refers to R[i]. Self and unused bits must be zero. */
  CHIRP_TRUST_READY=71, /* round -> [26-byte boxes], after BUILD and TRUST_SET. Cached across retries. */
  CHIRP_TRUST_CHECK=72, /* round, after VERIFY_READY, immediately before accept */
  CHIRP_TRUST_VIEW=73, /* active round -> [roster_revision, roster_hash,
                       [[max_seen, mask or null, remaining_ms, local/fresh/pending/conflict], ...]].
                       Includes self. Never conveys media permission. */
  CHIRP_ROTATE_CHALLENGE=74, /* rotate round -> raw 32-byte Q, after TRUST_READY and verify_ready. */
  CHIRP_ROTATE_REPORT=75, /* round, [all Q in roster order], state byte (0..4) -> [35-byte boxes].
                            After VERIFY_READY, TRUST_SET and TRUST_CHECK. Serialize the actual
                            switch sample through 64/75 with controls. Retries reuse frozen bytes. */
  CHIRP_ROTATE_ACTIVATE=76 /* All rotates after 75, ordered switch and 68. round, confirmation,
                             inbound ready tags, remaining grace ms (0..1000), CBOR init
                             -> [grant_left_ms, proof_left_ms, [null or state 1..4, ...]].
                             init = [own entry, own Q, [inbound 35-byte boxes], null or
                             [ttl_ms, 1000], q_age_ms, a_age_ms, s_age_ms, cap_ms, continuous].
                             Ages at first 68, descending 120000..0. Cap 1..3000. Continuous 0/1.
                             Keep Tx gated until host checks finish. Zero grant requires ordinary 64. */
};
ChirpMLSContext *chirp_mls_new(ChirpBytes sid, ChirpBytes origin);
/* Permit and chat calls may run concurrently with room preparation on the same context.
 * The host sequences each exchange and checks admission and round on completion.
 * Returns 0 on success, -1 on rejection, -2 on internal voice failure or panic.
 * On -2 stop using the admission and clean up. A nonempty output
 * (including a static-description error message) is always owned. Return
 * it unmodified exactly once for wiping and release. Empty is {NULL,0,0}. */
int32_t chirp_mls_call(ChirpMLSContext *, uint32_t op, const ChirpBytes *args,
                       size_t count, ChirpBuffer *out);
void chirp_mls_buffer_free(ChirpBuffer value);
/* Free only when no calls are outstanding. */
void chirp_mls_free(ChirpMLSContext *);

/* Voice ABI v2. One library instance per process. Never persist handles.
 * Acquire returns an owned reference, without granting permission. Hold one
 * reference through every call. Unbind, stop and drain callbacks before the
 * final release. Rebinding invalidates the preceding binding for that entry.
 * Both intents default off. Revoke permanently closes this admission. */
#define CHIRP_FRAME_ABI 2
typedef struct ChirpVoiceSession ChirpVoiceSession;
typedef struct ChirpVoiceBinding ChirpVoiceBinding;
typedef struct { uint64_t generation, until; } ChirpFrameReceipt;
enum ChirpFrameResult {
  CHIRP_FRAME_OK=0, CHIRP_FRAME_STALE=1, CHIRP_FRAME_DENIED=2,
  CHIRP_FRAME_AUTH=3, CHIRP_FRAME_BUFFER=4,
  CHIRP_FRAME_TX_EXHAUSTED=5, /* 65536 frames allocated. Stop Tx until the next regular round. */
  CHIRP_FRAME_INTERNAL=6, /* Rust has closed and wiped the voice session. Stop and clean up immediately. */
  CHIRP_FRAME_BUSY=7
};
ChirpVoiceSession *chirp_voice_acquire(const ChirpMLSContext *);
void chirp_voice_retain(ChirpVoiceSession *);
void chirp_voice_release(ChirpVoiceSession *);
void chirp_voice_revoke(ChirpVoiceSession *);
int32_t chirp_voice_intent(ChirpVoiceSession *, uint8_t microphone, uint8_t listen);
ChirpVoiceBinding *chirp_voice_bind(ChirpVoiceSession *, const uint8_t entry[32], uint8_t transmit);
void chirp_voice_binding_retain(ChirpVoiceBinding *);
void chirp_voice_binding_release(ChirpVoiceBinding *);
void chirp_voice_unbind(ChirpVoiceBinding *);
/* Nonoverlapping borrowed buffers. Exclusive output, written and receipt.
 * Tx seals 1..4096 bytes (+30), Rx opens 31..4126 (-30). On error written
 * is zero and no output is supplied. Drop on every failure. Recheck the
 * opaque local receipt and platform binding immediately before handoff.
 * Tx requires its proven capture round (32 bytes). Rx requires NULL. The library checks
 * the supplied round before allocating a leaf. Never transmit the receipt. */
int32_t chirp_voice_frame(ChirpVoiceBinding *, const uint8_t *captured_round, const uint8_t *input, size_t len,
                          uint8_t *output, size_t capacity, size_t *written, ChirpFrameReceipt *);
int32_t chirp_voice_permitted(const ChirpVoiceBinding *);
int32_t chirp_voice_valid(const ChirpVoiceBinding *, ChirpFrameReceipt);
/* Rx only. Returns CHIRP_FRAME_OK and the actual current or previous round
 * with positive whole milliseconds left. Never renews or consumes a receipt.
 * Outputs are exclusive, aligned and disjoint. Failure zeros writable outputs.
 * Drop the frame on any failure. Recheck before handoff. */
int32_t chirp_voice_valid_source(const ChirpVoiceBinding *binding, ChirpFrameReceipt receipt,
                                 uint8_t source_round[32], uint64_t *remaining_ms);
/* With diagnostic consent only. Drain the previous interval and set counting
 * for the next (1 on, otherwise off, initially off). Counts rejected inbound
 * frame attempts during staging, including early arrivals. The wire carries
 * no round ID. Never interpret this count as authenticated sender activity. */
uint64_t chirp_voice_take_switch_drops(const ChirpVoiceSession *, uint8_t enable);
#ifdef __cplusplus
}
#endif
#endif
