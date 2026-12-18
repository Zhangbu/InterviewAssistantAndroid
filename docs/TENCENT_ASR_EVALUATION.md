# Tencent Cloud Standard Realtime ASR Evaluation (AI-16 / LIVE-17)

## Scope

Evaluate Tencent Cloud's standard realtime speech recognition service
(`wss://asr.cloud.tencent.com/asr/v2/{appid}`) as an optional **online** ASR provider in
Interview Assistant. The integration is opt-in, uses independent Tencent Cloud ASR credentials,
and never changes the text-answer LLM provider/model selection.

## Endpoint and protocol

- WebSocket endpoint: `wss://asr.cloud.tencent.com/asr/v2/{appid}`
- Audio: 16 kHz, mono, signed 16-bit little-endian PCM, sent as binary WebSocket frames.
- End of stream: best-effort JSON text frame `{"type":"end"}` followed by a clean WebSocket close.
- Server responses are JSON with `code` and `message`; successful recognition responses include a
  `result` object:
  - `result.slice_type == 1`: partial transcript (`result.voice_text_str`) for the current slice.
  - `result.slice_type == 2`: finalized sentence (`result.voice_text_str`) for `result.index`.
    Each finalized `result.index` is emitted at most once per connection.

## Engine models

| Engine model | Language coverage | App auto-selection |
| --- | --- | --- |
| `16k_zh` | Mandarin Chinese | Interview language `ZH_CN` (default fallback) |
| `16k_en` | English | Interview language `EN_US` |
| `16k_zh_en` | Chinese-English mixed / code-switching | Interview language `AUTO` |

`tencentAsrEngineModel` is an optional explicit override. When blank, the session selects the
engine from the interview language as shown above. Only these three engine models are accepted;
any other value fails configuration validation in Settings.

## Free-tier eligibility and limits

Tencent Cloud's realtime ASR billing depends on the account, region, engine model, and current
promotions:

- **Monthly free tier / resource packages.** Tencent Cloud commonly provides a monthly free
  quota or prepaid resource package for standard realtime recognition. Exact hours, validity,
  and whether a specific engine model (`16k_zh`, `16k_en`, `16k_zh_en`) is covered vary by
  account and can change over time. **Users must verify free-tier and resource-package
  eligibility for their account and selected engine model in the Tencent Cloud console before
  relying on it.**
- **Postpaid billing.** Once a free quota or resource package is exhausted (or if the selected
  engine is not covered), usage may be billed as postpaid. The app **never** automatically
  enables postpaid billing and **never** automatically switches or falls back to another paid
  ASR provider.
- **Quota exhaustion behavior.** When Tencent Cloud returns a quota/balance/resource-package
  error (for example code `4003`, `4004`, `4008`, or a message containing `quota`, `balance`,
  `insufficient`, `欠费`, `额度`, `资源包`, or `未开通`), the session stops immediately and shows
  a clear notice telling the user to check quota and billing in the Tencent Cloud console. No
  reconnect loop and no provider fallback are attempted.

## Security and signing notes

- **HMAC-SHA1 query signature.** The WebSocket URL is signed locally:
  1. Build query parameters `engine_model_type`, `expired`, `needvad=1`, `nonce`, `secretid`,
     `timestamp`, `voice_format=1`, and `voice_id`.
  2. Sort them by ASCII key order and join as `key=value&...`.
  3. Sign `asr.cloud.tencent.com/asr/v2/{appid}?{sortedQuery}` with `HmacSHA1` using
     `SecretKey`, Base64-encode the digest, URL-encode it, and append `&signature=...`.
- **Secret handling.**
  - `SecretId` is part of the signed query, as required by the protocol.
  - `SecretKey` is used only as the HMAC key and is **never** placed in the URL.
  - `tencentAsrAppId`, `tencentAsrSecretId`, and `tencentAsrSecretKey` are stored only through
    the app's `CredentialStore`, which encrypts credentials with AES/GCM using a key held in the
    Android Keystore. They are redacted in `Credentials.toString()`.
  - `SecretKey`, `SecretId`, and the generated `signature` are never written to `TranscriptStore`
    status/error messages, logs, diagnostics, history, exports, or crash reports. Error messages
    emitted by the session contain only fixed text or the numeric Tencent error code, never the
    server-supplied raw message that could echo request details.
- **Clock skew.** `timestamp` and `expired` are Unix seconds generated from the device clock.
  Tencent Cloud rejects requests whose `timestamp` is too far from server time (typically a few
  minutes of skew) and limits how far ahead `expired` may be. The app signs with `timestamp` and
  `expired = timestamp + 86400`; users should keep automatic date/time synchronization enabled
  on the device. A skewed clock manifests as an authentication/signature failure (code `4002`),
  which stops cleanly with a credential notice and does not loop.

## Error classification

| Condition | Behavior |
| --- | --- |
| Code `4002`, or auth/signature keywords (`signature`, `auth`, `secret`, `unauthorized`, `forbidden`, `签名`, `鉴权`, `密钥`, `凭证`, `appid`) | Terminal credential error; no reconnect |
| Code `4003`, `4004`, `4008`, or quota keywords (`quota`, `balance`, `insufficient`, `欠费`, `额度`, `资源包`, `未开通`) | Terminal quota-exhausted notice; no reconnect; no auto-switch to another paid provider |
| Codes `5000`–`5999` or transient server keywords, network drops, socket failures | Bounded single-socket reconnect with generation/socket-identity guards |
| HTTP `401`/`403` | Terminal credential error |
| HTTP `429` | Rate-limited notice; no reconnect |
| Other non-zero codes | Terminal failure with the numeric code only |

## Recommendation

Integrate Tencent Cloud standard realtime ASR as an optional online provider (`tencent_realtime`)
with its own credentials and engine selection. Default behavior remains unchanged: local offline
ASR stays available, online providers are opt-in, and no paid provider is enabled or selected
automatically.
