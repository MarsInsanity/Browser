# Zen Browser ⇄ Android (WebView) Sync — Implementation Spec

Mozilla accounts (FxA) sign-in over the OAuth WebChannel, Firefox Sync 1.5 storage, the record formats that
Zen/Firefox desktop write, and Zen's own `spaces` engine. The spec assumes a pure-Kotlin client using `javax.crypto`
and no GeckoView or application-services binaries.

Every statement below comes from source code read on 2026-11-28 at these revisions (shallow clones in
`/home/user/research/`):

| Repo | Commit | Used for |
|---|---|---|
| `mozilla/application-services` (AS) | `b2d45f1` (2026-11-27) | fxa-client, sync15, jwcrypto, rc_crypto, tabs, places, logins |
| `mozilla-firefox/firefox` (sparse) | `ac1fc475` (2026-11-27) | Fenix config, android-components WebChannel, desktop `services/sync` + `services/fxaccounts` |
| `mozilla/fxa` (sparse) | `48ce047` (2026-11-25) | content-server (fxa-settings) WebChannel, auth-server routes |
| `mozilla-services/syncstorage-rs` | `d065a6b` (2026-11-25) | tokenserver, storage server, Hawk verification, API docs |
| `zen-browser/desktop` | `7d9d1e5d` (2026-11-27, Firefox 161 base) | Zen's custom `spaces` sync engine |

Paths in `[brackets]` are relative to the repo named in front of them. Statements marked **(verified)** were
re-computed in this session with independent Python (`cryptography`) and Java (`javax.crypto`) code. Note: the live
`accounts.firefox.com` endpoints were **not** reachable from the build container (proxy 403), so production base URLs
come from source fixtures and must be discovered at runtime (§1.1).

---

## 0. Key facts (read first)

1. **Client identity.** The Sync key (`oldsync` scope + `keys_jwe`) is only released to Mozilla's own native clients. The
   auth server keeps an allowlist (`OAUTH_NATIVE_CLIENT_IDS`), and each client registration carries
   `allowedScopes`. A browser that is not Firefox must therefore present Firefox for Android's identity:
   `client_id=a2270f727f45f648`, WebChannel redirect `urn:ietf:wg:oauth:2.0:oob:oauth-redirect-webchannel`. On the
   wire this redirect is **not** sent as `redirect_uri`; the client sends `context=oauth_webchannel_v1` instead.
   See §9 for the policy risk.
2. **Zen has a custom sync engine.** It is named **`Spaces`**, uses collection **`spaces`**, has meta/global engine
   **version 3**, and is controlled by the pref `services.sync.engine.spaces`. It syncs containers, spaces
   (workspaces), pinned tabs, essentials, folders (including live folders), split views, and a layout/order record.
   Normal tabs are included only if `zen.spaces-sync.normal-tabs=true`. The engine is **on by default only in Twilight
   builds**; release users must turn on "Sync Spaces". An older `workspaces` engine was removed on 2025-12-22. See §5.8.
3. Zen uses **stock Firefox engines** for clients, tabs, bookmarks, history, passwords, prefs, addons, forms,
   addresses, and creditcards. Zen does not patch them. Zen-specific prefs sync through the standard `prefs` engine.
4. **The Android tablet appears in Zen's "tabs from other devices" only if all of these hold:**
   - an FxA device is registered (`POST /v1/account/device`);
   - a `clients` record with `fxaDeviceId` equal to that device id was re-uploaded within the last 7 days;
   - a `tabs` record exists whose BSO id equals the `clients` record id (§5.2, §5.3).
5. **Send-tab works without push.** Devices poll `GET /v1/account/device/commands`. A push endpoint must be a Mozilla
   autopush URL (`*.services.mozilla.com`), so a third-party app effectively cannot use push (§6).
6. **Never "fresh start".** A fresh start means wiping the server, writing a new `meta/global`, or writing new
   `crypto/keys`. If any of those look wrong, abort and let Zen or desktop repair them (§7).

---

## 1. Sign-in from an Android WebView (OAuth WebChannel)

### 1.1 Server discovery

AS reads two documents at runtime: `[AS] components/fxa-client/src/internal/config.rs`, functions
`remote_config()`, `client_config_url()` and `openid_config_url()`.

```
GET https://accounts.firefox.com/.well-known/fxa-client-configuration
GET https://accounts.firefox.com/.well-known/openid-configuration
```

Expected production values (from AS state-migration fixtures, desktop defaults in
`[firefox] services/fxaccounts/tests/xpcshell/test_accounts_config.js`, and the fxa pairing config). **Confirm them at
runtime.**

```json
// fxa-client-configuration (fields AS reads: config.rs ClientConfigurationResponse)
{ "auth_server_base_url":   "https://api.accounts.firefox.com",
  "oauth_server_base_url":  "https://oauth.accounts.firefox.com",
  "profile_server_base_url":"https://profile.accounts.firefox.com",
  "sync_tokenserver_base_url":"https://token.services.mozilla.com",
  "pairing_server_base_uri":"wss://channelserver.services.mozilla.com" }
// openid-configuration (fields AS reads)
{ "authorization_endpoint": "https://accounts.firefox.com/authorization",
  "token_endpoint":         "https://oauth.accounts.firefox.com/v1/token",
  "introspection_endpoint": "https://oauth.accounts.firefox.com/v1/introspect",
  "userinfo_endpoint":      "https://profile.accounts.firefox.com/v1/profile",
  "jwks_uri":               "https://oauth.accounts.firefox.com/v1/jwks",
  "issuer":                 "https://accounts.firefox.com" }
```

Endpoints are derived exactly as AS derives them. `AUTH` = `auth_server_base_url` + `/`, and `OAUTH` =
`oauth_server_base_url` + `/`. AS deliberately does **not** use the openid `token_endpoint`; see the TODO in
`config.rs`.

| Purpose | URL |
|---|---|
| Authorization page | `authorization_endpoint`. For re-auth use `https://accounts.firefox.com/oauth/force_auth` |
| Pairing supplicant page | `https://accounts.firefox.com/pair/supp` |
| Token (all grants) | `AUTH` + `v1/oauth/token` → `https://api.accounts.firefox.com/v1/oauth/token` |
| Authorization code using a session token | `AUTH` + `v1/oauth/authorization` |
| Scoped-key metadata | `AUTH` + `v1/account/scoped-key-data` |
| Devices | `AUTH` + `v1/account/device`, `v1/account/devices`, `v1/account/device/commands`, `v1/account/devices/invoke_command`, `v1/account/device/destroy` |
| Attached clients | `AUTH` + `v1/account/attached_clients` |
| Destroy token | `OAUTH` + `v1/destroy` |
| Introspect | `introspection_endpoint` |
| Profile | `userinfo_endpoint` |
| Tokenserver | `sync_tokenserver_base_url` + `/1.0/sync/1.5` (see `fixup_server_url`, `[AS] components/sync15/src/client/token.rs`) |

### 1.2 Client identity (what Firefox for Android uses)

`[firefox] mobile/android/fenix/app/src/main/java/org/mozilla/fenix/components/FxaServer.kt`:

```kotlin
private const val CLIENT_ID = "a2270f727f45f648"
const val REDIRECT_URL = "urn:ietf:wg:oauth:2.0:oob:oauth-redirect-webchannel"
```

The full native allowlist is in `[fxa] libs/accounts/oauth/src/lib/oauth.ts`:

| Client | client_id |
|---|---|
| FirefoxIOS | `1b1a3e44c54fbb58` |
| FirefoxDesktop | `5882386c6d801776` |
| Fenix (Firefox for Android) | `a2270f727f45f648` |
| Fennec | `3332a18d142636cb` |
| ReferenceBrowser (Android testing) | `3c49430b43dfba77` |
| Thunderbird | `8269bacd7bbc7f80` |

`MOBILE_OAUTH_NATIVE_CLIENT_IDS` contains iOS, Fenix, Fennec and ReferenceBrowser.

- The content server treats a flow as "OAuth native" (WebChannel on, Sync keys allowed) only when `client_id` is in
  this list. See `isFirefoxMobileClient()` and `isSync()` in
  `[fxa] packages/fxa-settings/src/models/integrations/oauth-native-integration.ts`.
- Per-client `allowedScopes` include `https://identity.mozilla.com/apps/oldsync` and
  `https://identity.mozilla.com/tokens/session` for these clients (dev registrations in
  `[fxa] packages/fxa-auth-server/config/dev.json`).

**Scopes** (`[firefox] .../service/fxa/manager/FxaAccountManager.kt`):

```
SCOPE_PROFILE = "profile"
SCOPE_SYNC    = "https://identity.mozilla.com/apps/oldsync"
SCOPE_SESSION = "https://identity.mozilla.com/tokens/session"   // only requested for pairing (see 1.7)
```

- For a normal sign-in Fenix requests `profile` and `https://identity.mozilla.com/apps/oldsync` (`scopes` and
  `applicationScopes` in `BackgroundServices.kt`).
- `service=sync` (`[firefox] .../service/fxa/FxaService.kt`: `Sync(identifier = "sync", requiredScopes = {SYNC, PROFILE})`).
- When "sync decoupling" is on, Fenix instead sends no `scope` at all and lets the server resolve scopes from
  `service=sync`. This is ADR 0049; see `beginAuthentication` and `config/index.ts`
  `oauthServer.authorization.serviceScopes.sync = [oldsync, profile]`. Sending explicit scopes is still supported and
  simpler.

### 1.3 Authorization URL: every parameter

The exact construction is in `[AS] components/fxa-client/src/internal/oauth.rs`, functions `_begin_oauth_flow()` and
`oauth_flow()`. Parameters are appended in this order:

| # | Param | Value | Notes |
|---|---|---|---|
| 1 | `action` | `email` | Shows the email-first screen. |
| 2 | `response_type` | `code` | |
| 3 | `entrypoint` | metrics string, e.g. `settings-menu` | Fenix values: `FenixFxAEntryPoint.kt` (`home-menu`, `settings-menu`, `synced-tabs-menu`, ...). For pairing Fenix uses `webchannel-pairing`. |
| 4 | `service` | `sync` | Omitted only if empty. |
| 5 | `email` | cached profile email | Only when re-authenticating. In that case the base URL becomes `/oauth/force_auth`. |
| 6 | `client_id` | `a2270f727f45f648` | |
| 7 | `state` | `base64url_nopad(16 random bytes)`, 22 chars | Echoed back in `oauth_login`. Keep a map `state → {code_verifier, ECDH private key}`. |
| 8 | `code_challenge_method` | `S256` | |
| 9 | `code_challenge` | `base64url_nopad(SHA-256(ASCII(code_verifier)))`, 43 chars | |
| 10 | `access_type` | `offline` | Required to receive a refresh token. |
| 11 | `keys_jwk` | `base64url_nopad(UTF-8(JWK JSON))`, 168 chars | See below. |
| 12 | `scope` | `profile https://identity.mozilla.com/apps/oldsync` | Space separated, form-URL-encoded (`+` or `%20` both work). |
| 13 | `context` | `oauth_webchannel_v1` | Sent **instead of** `redirect_uri` when the redirect is the WebChannel URN. |

**Generating the values:**

- **PKCE `code_verifier`.** AS uses `base64url_nopad(43 random bytes)`, which is 58 chars. The server validates
  `^[A-Za-z0-9-._~]{43,128}$` (`[fxa] packages/fxa-auth-server/lib/routes/validators.js`, `PKCE_CODE_VERIFIER`).
- **Ephemeral key.** Generate a P-256 (`secp256r1`) key pair for each flow (`ScopedKeysFlow::with_random_key`,
  `[AS] .../internal/scoped_keys.rs`).
- **`keys_jwk`** is the base64url (no padding) of exactly this compact JSON. Key order is the one AS serializes:

  ```json
  {"kty":"EC","crv":"P-256","x":"<b64url_nopad(32-byte X, big-endian, left-padded)>","y":"<b64url_nopad(32-byte Y)>"}
  ```

  The JSON is 126 bytes, so `keys_jwk` is 168 chars (AS test `test_oauth_flow_url`). `x` and `y` are the raw affine
  coordinates of the uncompressed point `04||X||Y` (`extract_pub_key_jwk`, `[AS] components/support/jwcrypto/src/ec.rs`).

Example. Line breaks are for display only. This `keys_jwk` is the JWK of the §8 test key **(verified)**:

```
https://accounts.firefox.com/authorization?action=email&response_type=code&entrypoint=settings-menu&service=sync
 &client_id=a2270f727f45f648&state=<22 chars>&code_challenge_method=S256&code_challenge=<43 chars>
 &access_type=offline
 &keys_jwk=eyJrdHkiOiJFQyIsImNydiI6IlAtMjU2IiwieCI6IkFSdkdJUEo1ZUlGZHA2WVRNLUlOVkRxd2Z1bjJSOUZmQ1V2WGJIN1FDSVUiLCJ5IjoiaGs4Z1AwUG84bkJoLVdTaVRzdnN5ZXNDNWMxTDZmR09FVnVYOEZIc3ZUcyJ9
 &scope=profile+https%3A%2F%2Fidentity.mozilla.com%2Fapps%2Foldsync&context=oauth_webchannel_v1
```

**Password requirement.** Because `scope` contains oldsync, the content server enforces `requiresKeys()` and asks for
the account password. That password entry is what lets the content wrap the scoped keys into `keys_jwe`. Accounts that
were created through passwordless or third-party sign-in must set a password before Sync can work.

### 1.4 WebChannel transport (Android WebView edition)

**Protocol** (`[fxa] packages/fxa-settings/src/lib/channels/firefox.ts`, class `Firefox`):

- **Channel id:** `"account_updates"`. Messages whose `detail.id` is anything else are ignored.
- **Page → browser.** The page calls
  `window.dispatchEvent(new CustomEvent("WebChannelMessageToChrome", {detail}))`.
  - `detail` is a **JSON string**: `JSON.stringify({id:"account_updates", message:{command, data, messageId}})`.
  - The only exception is a user agent containing `fxios`, which gets an object (`formatEventDetail`).
- **Browser → page.** The browser dispatches `window`
  `CustomEvent("WebChannelMessageToContent", {detail})`.
  - `detail` may be a JSON string **or** an object; the page does
    `typeof event.detail === 'string' ? JSON.parse(...) : event.detail`.
  - The android-components extension sends a JSON string:
    `[firefox] mobile/android/android-components/components/feature/accounts/src/main/assets/extensions/fxawebchannel/fxawebchannel.js`.
- **Response correlation** is by the `command` field. The page listens for the event named after the command.
  Always echo `command` and `messageId`. `messageId` is a string such as `"17642880001231"`.
- **Errors.** If `message.error` or `message.data.error` is present, the page raises `fxError`. The error shape the
  page expects is `data:{error:{message:"..."}}`.

**Android WebView implementation.** This mirrors `fxawebchannel.js`, but uses
`androidx.webkit.WebViewCompat.addWebMessageListener` plus `addDocumentStartJavaScript`, both restricted to the FxA
origin:

```kotlin
val FXA_ORIGIN = "https://accounts.firefox.com"
val SHIM = """
(function () {
  if (window.__fxaShimInstalled) return; window.__fxaShimInstalled = true;
  var bridge = window.fxaWebChannelBridge;           // injected by addWebMessageListener
  if (!bridge) return;                               // WEB_MESSAGE_LISTENER unsupported or wrong origin
  bridge.onmessage = function (ev) {                 // native -> page
    window.dispatchEvent(new CustomEvent("WebChannelMessageToContent", { detail: ev.data })); // ev.data = JSON string
  };
  window.addEventListener("WebChannelMessageToChrome", function (e) {   // page -> native
    bridge.postMessage(typeof e.detail === "string" ? e.detail : JSON.stringify(e.detail));
  });
})();
""".trimIndent()
WebViewCompat.addDocumentStartJavaScript(webView, SHIM, setOf(FXA_ORIGIN))
WebViewCompat.addWebMessageListener(webView, "fxaWebChannelBridge", setOf(FXA_ORIGIN)) { _, msg, origin, isMainFrame, reply ->
    if (!isMainFrame || origin.toString().trimEnd('/') != FXA_ORIGIN) return@addWebMessageListener
    val detail = JSONObject(msg.data ?: return@addWebMessageListener)
    if (detail.optString("id") != "account_updates") return@addWebMessageListener
    handle(detail.getJSONObject("message"))?.let { reply.postMessage(it.toString()) }  // full {id, message:{...}} JSON
}
```

Gate both calls on `WebViewFeature.isFeatureSupported(WEB_MESSAGE_LISTENER)` and `DOCUMENT_START_SCRIPT`. If either
is missing, a fallback is `@JavascriptInterface` plus `evaluateJavascript` in `onPageStarted`, but that has weaker
origin isolation.

Security rules from `FxaWebChannelFeature.isCommunicationAllowed`:

- Accept messages only from the configured content origin.
- Accept only `https:`, and only URLs without `user:pass@`.
- Never answer `fxa_status` with a `sessionToken` for any other origin.

**Response envelope**, which every reply uses (`webChannelResponse()` in
`[firefox] .../feature/accounts/FxaWebChannelFeature.kt`):

```json
{"id":"account_updates","message":{"command":"<same command>","messageId":"<same messageId>","data":{ ... }}}
```

### 1.5 Commands: what the page sends and what to reply

Command constants are in `[fxa] .../lib/channels/firefox.ts` (`FirefoxCommand`) and
`[firefox] services/fxaccounts/FxAccountsCommon.sys.mjs`. Android handling is in `FxaWebChannelFeature.kt`; desktop
handling is in `[firefox] services/fxaccounts/FxAccountsWebChannel.sys.mjs`.

| Command | `data` sent by the page | Reply? | What to do |
|---|---|---|---|
| `fxaccounts:loaded` | anything | no | Ignore. |
| `fxaccounts:fxa_status` | `{service:"sync", isPairing:bool, context:"oauth_webchannel_v1"}` | **yes**, within 1 s. The page retries 3× with a 1 s timeout (`FXA_STATUS_ATTEMPTS`). | Reply with status (below). **Note:** the page only sends this command when `navigator.userAgent` contains `firefox` or `fxios` (`isProbablyFirefox()`, `[fxa] .../lib/hooks/useFxAStatus/index.tsx`). With a stock WebView UA it is never sent and the page falls back to defaults, which is harmless. Implement it anyway. |
| `fxaccounts:can_link_account` | `{email, uid?}` | **yes, mandatory.** The page awaits it with **no timeout** (`fxaCanLinkAccount`). | Reply `{"ok":true}` when nobody is signed in. If someone is signed in, compare `uid` (or `email` when there is no uid) with the stored profile. |
| `fxaccounts:login` | `{email, sessionToken(64 hex), uid(32 hex), verified, services?:{sync:{}}}`. OAuth flows never include `keyFetchToken`/`unwrapBKey` (`sendFxaLogin`, `[fxa] .../pages/Signin/utils.ts`). | no | Store `sessionToken`. It is used for attached clients and for the code exchange `Authorization` header. AS: `handle_web_channel_login`. |
| `fxaccounts:oauth_login` | `{action:"signin"\|"signup"\|"pairing", code(64 hex), state, redirect:"urn:ietf:wg:oauth:2.0:oob:oauth-redirect-webchannel", scope?:"<granted scopes>", services?, declinedSyncEngines?:[...], offeredSyncEngines?:[...]}` | no | Look up `state`, exchange `code` (§2.1), then close the WebView. |
| `fxaccounts:change_password` | `{email, uid, sessionToken, verified, keyFetchToken?, unwrapBKey?}` | no | Swap the session token for a new refresh token and re-register the device (§2.6). |
| `fxaccounts:logout` / `fxaccounts:delete` | `{uid}` | no | Sign out locally (§6.7). |
| `profile:change` | `{uid}` or `{metricsEnabled}` | no | Re-fetch the profile. |
| `fxaccounts:sync_preferences` | `{ok:true}` | Fenix replies `{"id":"account_updates","message":{"data":{"ok":<signedIn>}}}`, with no command | Open your sync settings. |
| `fxaccounts:oauth_flow_is_active` | `{}` | optional (500 ms timeout; on timeout the page assumes `{isActive:false}`) | Reply `{"isActive":true}` if a `state` is pending. |
| `fxaccounts:oauth_flow_begin` | `{scopes:[...]}` | optional (500 ms) | Only used for recovery when the UA is Firefox-like. Reply `{action:"email", response_type:"code", access_type:"offline", scope, client_id, state, code_challenge, code_challenge_method:"S256", keys_jwk}` for a **new** flow. |
| `fxaccounts:pair_oauth_start` | `{}` (page may pass `scopes`) | yes (10 s) if you advertise `pairingVersion:2` | Reply `{state, scope, code_challenge, code_challenge_method, keys_jwk}`. See §1.7; it is easier to put the params in the URL so this command is never sent. |
| `fxaccounts:pair_heartbeat`, `pair_supplicant_metadata`, `pair_authorize`, `pair_decline`, `pair_complete`, `pair_preferences`, `pair_oauth_finish` | — | — | Only for a pairing **authority** (desktop). Do not implement. Do not advertise `capabilities.pairing`. |
| `fxError` / unknown | — | Fenix replies `{"id":"account_updates","message":{"data":{"error":"Unrecognized FxAccountsWebChannel command: <cmd>"}}}` | |

**`fxa_status` reply.** This is the Fenix form. `signedInUser` is `null` before sign-in. Fields come from
`processFxaStatusCommand` and the `FxAStatusResponse` type in `firefox.ts`:

```json
{"id":"account_updates","message":{"command":"fxaccounts:fxa_status","messageId":"<echo>","data":{
  "capabilities":{
    "engines":["history","bookmarks","passwords","tabs","creditcards","addresses"],
    "choose_what_to_sync":true,
    "can_link_account_uid":true,
    "pairingVersion":2
  },
  "signedInUser":{"sessionToken":"<hex>","email":"a@b.c","uid":"<hex>","verified":true}
}}}
```

- Omit `pairingVersion` unless you implement `pair_oauth_start`.
- **Never** send `pairing:true`. That flag means "I can act as a pairing authority".
- Desktop also sends `multiService:true`, `keys_optional:true` and `clientId`. They are not needed.
- `engines` should list only what you support. The content server dropped choose-what-to-sync in June 2025, so the
  list has little effect (comment on `FxAOAuthLogin` in `firefox.ts`).

### 1.6 Typical sign-in sequence

```
App                         WebView (accounts.firefox.com)              FxA servers
 | build URL (1.3), store state->{verifier, ECDH priv}
 |--load authorization URL-->|
 |<--fxa_status (only if Firefox-ish UA)--| reply status
 |                           | user enters email
 |<--can_link_account {email,uid}--|      reply {ok:true}
 |                           | user enters password (+ 2FA / email code)
 |<--login {sessionToken,uid,email,verified}--| store sessionToken
 |                           | content POSTs /v1/oauth/authorization with keys_jwe (wrapped with our keys_jwk)
 |<--oauth_login {action,code,state,redirect,scope}--|
 |--POST /v1/oauth/token (code + code_verifier)-------------------------------->|
 |<--{refresh_token, access_token, keys_jwe, scope, session_token?}-------------|
 | decrypt keys_jwe (2.4) -> kSync, kid; destroy the returned access token (optional)
 | register FxA device (6.1); first sync (7)
```

### 1.7 QR-code pairing (desktop "Connect another device")

This flow is feasible: the WebView acts as the pairing **supplicant**.

- **QR content.** Zen/desktop at `https://accounts.firefox.com/pair` shows a QR code encoding
  `https://accounts.firefox.com/pair#channel_id=<id>&channel_key=<key>&v=2`. Older v1 codes have no `v`.
  See `buildPairUrl` and `parsePairingHash`, `[fxa] packages/fxa-settings/src/lib/pairing/pair-url.ts`.
- **What the app does** (AS `_begin_pairing_flow`, `[AS] .../internal/oauth.rs`):
  1. Reject the scanned URL unless its host equals the configured content host.
  2. Build `https://accounts.firefox.com/pair/supp?entrypoint=webchannel-pairing&service=sync` plus the same OAuth
     params as §1.3 (params 6–13).
  3. Use **scope** `profile https://identity.mozilla.com/apps/oldsync https://identity.mozilla.com/tokens/session`
     (Fenix `PAIRING_OAUTH_SCOPES`). The session scope is needed because "a paired client never receives a
     `fxaccounts:login` message".
  4. Copy the **fragment** (`#channel_id=...&channel_key=...&v=2`) verbatim from the scanned URL.
  5. Load the result in the WebView with the same shim.
- **What happens next** (`[fxa] .../models/integrations/pairing-supplicant-integration.ts`):
  1. The page opens a WebSocket to the channel server (`wss://channelserver.services.mozilla.com`).
  2. It sends `pair:supp:request` with the OAuth params from the URL.
  3. The user approves on both devices.
  4. The page then sends `fxaccounts:oauth_login` with
     `{code, state, redirect:"urn:ietf:wg:oauth:2.0:oob:oauth-redirect-webchannel", action:"pairing"}`.
  5. Exchange the code as in §2.1. The token response includes `session_token`.
- **Always pass the full OAuth params in the URL.** Without them the page sends `fxaccounts:pair_oauth_start`, and in
  that path it has to guess `client_id` from the UA (`getClientId()`). That fails for non-Firefox UAs ("Could not
  determine clientId").
- **No authority role.** Android cannot act as a pairing authority, and neither should this app.

---

## 2. Tokens and keys

### 2.1 Exchanging the authorization code (PKCE)

`create_refresh_token_using_authorization_code` and `OAauthTokenRequest::UsingCode` are in
`[AS] .../internal/http_client.rs`. The server schema is in `[fxa] packages/fxa-auth-server/lib/routes/oauth/token.js`,
route `/oauth/token`.

```
POST https://api.accounts.firefox.com/v1/oauth/token
Content-Type: application/json
Authorization: Bearer fxs_<tokenIdHex>        <- OPTIONAL; AS sends it if it holds a sessionToken (from fxaccounts:login). §2.3
{"grant_type":"authorization_code","client_id":"a2270f727f45f648","code":"<64 hex>","code_verifier":"<verifier>"}
```

AS serializes exactly
`{"grant_type":"authorization_code","client_id":"bar","code":"foo","code_verifier":"bobo"}` (unit test). `client_secret`
and `code_verifier` are mutually exclusive (`.xor`). An optional `ttl` may be added.

**Response 200:**

```json
{"access_token":"<token>","refresh_token":"<64 hex>","session_token":"<64 hex, only if tokens/session scope granted>",
 "scope":"profile https://identity.mozilla.com/apps/oldsync","token_type":"bearer","expires_in":21600,
 "auth_at":1764288000,"keys_jwe":"<compact JWE>"}
```

- Persist `refresh_token` together with its scope set, which is `scope.split(' ')`.
- AS then destroys the returned access token: `POST https://oauth.accounts.firefox.com/v1/destroy`
  `{"token":"<access_token>"}`. This is optional.
- **Errors** are JSON `{code, errno, error, message, info}` (`default_handle_response_error`). A `429` carries
  `Retry-After`; back off for that path.

### 2.2 Access tokens from the refresh token

```
POST https://api.accounts.firefox.com/v1/oauth/token
Content-Type: application/json
{"grant_type":"refresh_token","client_id":"a2270f727f45f648","refresh_token":"<rt>","scope":"https://identity.mozilla.com/apps/oldsync"}
-> {"access_token":"...","scope":"https://identity.mozilla.com/apps/oldsync","token_type":"bearer","expires_in":<s>}
```

- Request **one scope per token**: `https://identity.mozilla.com/apps/oldsync` for the tokenserver and `profile` for
  the profile server.
- Cache until `now + expires_in - 60 s` (`OAUTH_MIN_TIME_LEFT = 60`, `[AS] .../internal/oauth/access_token.rs`).
- The server maximum is 365 minutes (`oauthServer.expiration.accessToken`, `[fxa] .../fxa-auth-server/config/index.ts`).

Other grants used by AS:

- **`fxa-credentials`**, used to re-mint a refresh token from a session token (password change or scope merge):
  `{"client_id":..., "scope":"<space list>", "grant_type":"fxa-credentials", "access_type":"offline"}` with
  `Authorization: Bearer fxs_<tokenId>`.
- **Token exchange (RFC 8693):**
  `{"grant_type":"urn:ietf:params:oauth:grant-type:token-exchange","subject_token":"<rt>","subject_token_type":"urn:ietf:params:oauth:token-type:refresh_token","scope":"<extra scope>"}`.
  Sync is in `denySilentForServices`, so this grant cannot add oldsync.
- **Introspect:** `POST https://oauth.accounts.firefox.com/v1/introspect`
  `{"token_type_hint":"refresh_token","token":"<rt>"}` → `{"active":bool,...}`. This is AS
  `check_authorization_status`. AS rate-limits it to 5 per burst, refilled at 3 per minute.
- **Destroy refresh token** (sign-out): `POST https://oauth.accounts.firefox.com/v1/destroy` `{"refresh_token":"<rt>"}`.
  This also destroys the device record bound to that refresh token.

### 2.3 Session-token "typed bearer" (`fxs_`)

From `derive_bearer_token_from_session_token`, `[AS] .../internal/http_client.rs`, and
`[fxa] .../lib/routes/auth-schemes/bearer-fxa-token.js`:

```
okm      = HKDF-SHA256(IKM = hexDecode(sessionToken) [32 bytes], salt = 32 x 0x00,
                       info = "identity.mozilla.com/picl/v1/sessionToken", L = 64)
tokenId  = okm[0:32]
header   = "Authorization: Bearer fxs_" + lowercaseHex(tokenId)     (regex ^Bearer fxs_([0-9a-f]{64})$)
```

- The older Hawk scheme used `id=hex(tokenId)` with the key `okm[32:64]`. It is no longer needed.
- Test vector: §8.6.

### 2.4 Decrypting `keys_jwe`

Sources: `decrypt_jwe`, `derive_shared_secret` and `get_secret_from_ikm` in `[AS] components/support/jwcrypto/src/ec.rs`,
plus `aes_gcm_decrypt` in `.../jwcrypto/src/aes.rs`.

1. **Split.** Split the compact JWE on `.` into five segments `[H, EK, IV, CT, TAG]`. `EK` **must be empty**
   (direct ECDH-ES).
2. **Header.** `hdr = JSON(b64url_decode(H))`. Check that `hdr.alg == "ECDH-ES"` and `hdr.enc == "A256GCM"`.
   `hdr.epk` is `{"kty":"EC","crv":"P-256","x":..,"y":..}`; `x` and `y` must each be 32 bytes.
   FxA sends a `kid` but no `apu`/`apv`.
3. **Shared secret.** `Z = ECDH(ourEphemeralPriv, epkPublic)`, the 32-byte X coordinate
   (`KeyAgreement("ECDH").generateSecret()`).
4. **Concat KDF** (RFC 7518 §4.6, one SHA-256 round, keydatalen = 256 bits). All length prefixes are 32-bit big-endian.

   ```
   CEK = SHA-256( 00 00 00 01 || Z || 00 00 00 07 || "A256GCM" || 00 00 00 00 (apu len) || 00 00 00 00 (apv len) || 00 00 01 00 )
   ```

   - The `AlgorithmID` is the `enc` value, because this is direct key agreement.
   - `apu`/`apv` are empty. If ever present, RFC 7518 says to use their base64url-**decoded** bytes. AS appends the
     encoded string's bytes instead; that difference is moot for FxA, which never sends them.
5. **AES-256-GCM decrypt.**
   - key = `CEK`, nonce = `b64url_decode(IV)` (12 bytes), tag = `b64url_decode(TAG)` (16 bytes, 128-bit).
   - **AAD = the ASCII bytes of segment `H` exactly as received**, which is the base64url string and not decoded JSON.
   - Ciphertext = `b64url_decode(CT)`.
6. **Result.** The plaintext is UTF-8 JSON (scoped keys, §2.5). Delete the ephemeral private key after use.

### 2.5 Scoped key, kSync, kid and X-KeyID

The decrypted JSON (from the AS test `test_flow` in `scoped_keys.rs`) **(verified)**:

```json
{"https://identity.mozilla.com/apps/oldsync":{"kty":"oct","scope":"https://identity.mozilla.com/apps/oldsync",
  "k":"8ek1VNk4sjrNP0DhGC4crzQtwmpoR64zHuFMHb4Tw-exR70Z2SSIfMSrJDTLEZid9lD05-hbA3n2Q4Esjlu1tA",
  "kid":"1526414944666-zgTjf5oXmPmBjxwXWFsDWg"}}
```

- **kSync** = `b64url_decode(k)`, which is **64 bytes**. It is the "Sync Key Bundle" (`KeyBundle::from_ksync_bytes`,
  `[AS] components/sync15/src/key_bundle.rs`):
  - `encKey = kSync[0:32]` (AES-256)
  - `hmacKey = kSync[32:64]` (HMAC-SHA256)
- **What kSync is.** Desktop derives the same value as
  `HKDF-SHA256(IKM=kB, salt=32x00, info="identity.mozilla.com/picl/v1/oldsync", L=64)`
  (`_deriveSyncKey`, `[firefox] services/fxaccounts/FxAccountsKeys.sys.mjs`). The OAuth client never sees kB.
- **kid** = `"<keyRotationTimestamp in ms>-<b64url_nopad(SHA-256(kB)[0:16])>"`
  (`_formatLegacyScopedKey`, `_deriveXClientState`). Split it at the **first** `-`, because the fingerprint itself can
  contain `-` (`kidAsHex`).
- **`X-KeyID`** header for the tokenserver = `kid` verbatim. The tokenserver parses it as
  `<keys_changed_at>-<base64url client_state>` (`KeyId::from_request`,
  `[syncstorage-rs] syncserver/src/tokenserver/extractors.rs`).
- **`X-Client-State`** (optional, legacy) = lowercase hex of `b64url_decode(kid after first '-')`, which is 32 hex
  chars. If sent, it must equal the value in X-KeyID.
- **kidHex** (needed for send-tab, §6.4) is the same hex string.

Persist the refresh token, kSync, kid, the session token (if any) and the FxA device id in Android Keystore-backed
encrypted storage.

### 2.6 Password change and reset

- **Password change** (`fxaccounts:change_password`). AS calls `handle_session_token_change` and then
  `replace_device`:
  1. `POST /v1/oauth/token` with the `fxa-credentials` grant, using the **new** session token and the old scopes.
     This returns a new refresh token.
  2. The old refresh token and its device are destroyed server-side, so re-register the device (§6.1) using the
     **same** name, type and availableCommands.
  3. kB is unchanged, so kSync and kid are unchanged.
- **Password reset or account recovery.** kB changes: a new kid, and crypto/keys can no longer be decrypted. The
  tokenserver returns `401 invalid-client-state` (old X-KeyID) or `invalid-keysChangedAt`. The user must sign in again
  to get the new kSync. Desktop/Zen will have re-uploaded crypto/keys. Reset all local sync state (§7.4).

---

## 3. Tokenserver and Hawk

### 3.1 Tokenserver request and response

Sources: `TokenServerFetcher::fetch_token`, `[AS] components/sync15/src/client/token.rs`;
`[syncstorage-rs] syncserver/src/tokenserver/handlers.rs` (`TokenserverResult`);
`[syncstorage-rs] docs/src/tokenserver/tokenserver-api.md`.

```
GET https://token.services.mozilla.com/1.0/sync/1.5
Authorization: Bearer <OAuth access token, scope https://identity.mozilla.com/apps/oldsync>
X-KeyID: 1526414944666-zgTjf5oXmPmBjxwXWFsDWg
Accept: application/json
```

**200 response** (header `X-Timestamp: <unix seconds>`):

```json
{"id":"<opaque url-safe-base64 signed token>","key":"<url-safe-base64 string, padded>","uid":123456789,
 "api_endpoint":"https://sync-1-us-west1-g.sync.services.mozilla.com/1.5/123456789","duration":3600,
 "hashed_fxa_uid":"<hex>","hashalg":"sha256","node_type":"<spanner|mysql|...>"}
```

- `api_endpoint` is formatted as `"{node}/1.5/{uid}"`.
- `duration` is in seconds. The settings default is 3600; the docs example shows 300. Use the value you receive.

**Errors:**

- **401** with body `{"status":"invalid-credentials"|"invalid-generation"|"invalid-client-state"|"invalid-keysChangedAt"|"invalid-timestamp"|"new-users-disabled","errors":[{"location":..,"name":..,"description":..}]}`
  (`[syncstorage-rs] tokenserver-common/src/error.rs`).
- **503** with `Retry-After`. Any response may carry `X-Backoff`.

Handling (as AS does):

| Situation | Action |
|---|---|
| 401 `invalid-credentials` | Get a fresh OAuth access token (`use_cache=false`) and retry once. If it fails again, the user must re-authenticate. |
| 401 `invalid-client-state` or `invalid-keysChangedAt` | Keys changed (§2.6): re-authenticate. |
| `Retry-After` | Back off for that many seconds; default 10 s (`RETRY_AFTER_DEFAULT_MS`). |
| Token expiry | Token is valid until `fetch_time + duration`. Refetch when expired, or when storage returns **401**. |
| `api_endpoint` differs from the previous one | **Node reassignment.** AS enters the terminal `NodeReassigned` state and raises `StorageResetError`. Reset all local sync state (lastSync=0 for every engine, forget cached meta/global and keys) and start a new first sync against the new endpoint. |

### 3.2 Hawk for storage requests

Sources: client side in `TokenContext::authorization` (`[AS] .../sync15/src/client/token.rs`) and `computeHAWK`
(`[firefox] services/crypto/modules/utils.sys.mjs`); server side in `HawkPayload::new` / `extrude`
(`[syncstorage-rs] syncserver/src/web/auth.rs`).

**Credentials:**

- `id` = `token.id` (string).
- **key = the UTF-8 bytes of the `token.key` string itself.** Do *not* base64-decode it: AS uses
  `hawk::Key::new(token.key.as_bytes(), SHA256)`, and the server verifies with
  `Key::new(token_secret_base64.as_bytes())`.
- Algorithm: HMAC-SHA256.

**Normalized string** (every line ends with `\n`, including the last):

```
hawk.1.header\n
<ts>\n                      (integer seconds since epoch, decimal)
<nonce>\n                   (random; desktop = base64(8 random bytes))
<METHOD>\n                  (uppercase: GET, POST, PUT, DELETE)
<resource>\n                (path + "?" + query exactly as sent on the wire, e.g. /1.5/123/storage/tabs?full=1&newer=1764288000.12)
<host>\n                    (lowercase ASCII/punycode host from the URL, without port)
<port>\n                    (443 for https unless explicit)
<hash>\n                    (payload hash or empty)
<ext>\n                     (ext with "\" -> "\\" and "\n" -> "\\n", or empty)
```

- **MAC** = `base64_std_padded(HMAC-SHA256(key, UTF-8(normalized)))`.
- **Header** (desktop field order):

  ```
  Authorization: Hawk id="<id>", ts="<ts>", nonce="<nonce>", mac="<mac>"
  ```

  If `hash` or `ext` is used, insert `hash="<b64>", ` and `ext="<escaped>", ` before `mac`. Inside the quoted values,
  escape `\` as `\\` and `"` as `\"`.
- **Payload hash** is optional. Neither AS nor desktop Sync sends one, and the server does not require it. If you do
  send one: `hash = base64_std(SHA-256("hawk.1.payload\n" + <content-type without params> + "\n" + body + "\n"))`.
- **`ext` is unused.**
- **Clock skew.** syncstorage-rs validates with a **52-week** skew window, and it still accepts an *expired* token for
  `GET .../info/collections` (expiry check disabled for that path in `extrude`). Every other path rejects expired
  tokens. Keep `ts` close to server time anyway; desktop applies `localtimeOffsetMsec` derived from
  `X-Weave-Timestamp`. The server does not check nonces for replay.
- **Host and port** must match what the server sees (`ConnectionInfo.host()`), so sign the exact URL you send. Do not
  rewrite the host.
- Test vectors: §8.3 and §8.4.

Also send `Accept: application/json` (AS `build_request`). syncstorage only rejects old iOS user agents
(`rejectua.rs`), so any User-Agent is acceptable.

---

## 4. Sync 1.5 storage API and crypto

`E` = `api_endpoint` (no trailing slash). Sources: `[syncstorage-rs] docs/src/syncstorage/api-1.5.md`;
`[AS] components/sync15/src/client/storage_client.rs` and `request.rs`.

### 4.1 Endpoints used

| Request | Purpose |
|---|---|
| `GET E/info/collections` | `{"<collection>": <last-modified float seconds>, ...}`. Send `X-If-Modified-Since: <ts>` to get **304** when nothing changed. |
| `GET E/info/configuration` | Upload limits: `max_request_bytes` (default 260 KiB), `max_record_payload_bytes` (256 KiB), `max_post_records`, `max_post_bytes`, `max_total_records`, `max_total_bytes`. AS defaults are unlimited when absent; the server's default is 100 records per POST. |
| `GET E/storage/meta/global` | Plaintext BSO `{id:"global", modified, payload:"<JSON string>"}` (§5.1). **404** means no meta/global. |
| `GET E/storage/meta/syncids` | Optional per-device sync-ID registry (§5.1). 404 is normal. |
| `GET E/storage/crypto/keys` | Encrypted BSO (§4.4). |
| `GET E/storage/<coll>?full=1&newer=<ts>` | Incoming changes. Other params: `older=<ts>`, `ids=a,b,c` (max 100), `limit=N` together with `sort=newest`/`oldest`/`index`, and `offset=<X-Weave-Next-Offset value>`. Without `full` only ids are returned. `Accept: application/newlines` streams one JSON BSO per line. |
| `POST E/storage/<coll>[?batch=true \| ?batch=<id>][&commit=true]` | `Content-Type: application/json`, `X-If-Unmodified-Since: <coll last-modified>`, body `[BSO,...]`. Response `{"modified":..,"success":[ids],"failed":{id:reason}}`. Ids in neither list count as failed. |
| `PUT E/storage/<coll>/<id>` | Single record with `X-If-Unmodified-Since`. AS uses this only for meta/global, meta/syncids and crypto/keys. |
| `DELETE E/storage/<coll>`, `DELETE E` | **Do not use.** These wipe data. |

The query format is shown by AS tests:
`.../storage/specific?full=1&older=9876.54&newer=1234.56&sort=oldest&limit=10`,
`.../storage/bar?batch=true` and `.../storage/asdf?batch=1234abc&commit=true`.

### 4.2 Headers, timestamps and status codes

- **Timestamps** are decimal seconds with 2 decimals (`1388635807.41`). AS stores them as integer ms and prints
  `ms/1000.0` (`[AS] .../sync15/src/server_timestamp.rs`). Prefer keeping the exact string the server sent. `newer` is
  **strictly greater than**.
- **`X-Last-Modified`** (on every response) is the last-modified time of the resource or collection. Use it for
  `newer=` and `X-If-Unmodified-Since`.
- **`X-Weave-Timestamp`** is the current server time. Use it for clock offset only, **never** for conflict logic.
- **`X-Weave-Records`** and **`X-Weave-Next-Offset`**: page with `offset`.
- **`X-If-Unmodified-Since: <ts>`** → **412 Precondition Failed** if the target changed after `<ts>`.
  - On POST to a collection: discard the upload, re-download with `newer=`, re-merge and retry.
  - On meta/global or syncids: restart the whole sync (`SyncIdsConflict`, `[AS] .../client/sync_ids.rs`).
  - Within a batch, send the same XIUS on every POST of the batch.
- **`X-Weave-Backoff: <s>`** (any status) and **`Retry-After: <s>`** (503, 409, and also honored on success by AS):
  stop syncing for that long (`BackoffListener`).
- **401:** refetch the tokenserver token and retry once. A second 401 means re-authenticate.
- **409:** concurrent write; retry later. **400** body `17`: size limit exceeded. **413:** request too large; split it.
- **513:** service decommissioned; read the JSON in `X-Weave-Alert`.

### 4.3 BSO envelope

- **Incoming:**
  `{"id":"<<=64 printable ASCII, normally 12 b64url chars>","modified":1764288000.12,"sortindex":<int>?,"payload":"<string>"}`.
  `ttl` is never returned.
- **Outgoing** (AS `OutgoingEnvelope`): `{"id":"...","payload":"<string>","sortindex":<int>?,"ttl":<seconds>?}`.
  The server ignores `modified`.
- **Encrypted payload string:** `{"ciphertext":"<b64>","IV":"<b64>","hmac":"<hex>"}`. Note the uppercase **`IV`**
  (`EncryptedPayload`, `[AS] components/sync15/src/enc_payload.rs`).
- **Tombstones** are encrypted cleartext `{"id":"<id>","deleted":true}`.

### 4.4 Record encryption (byte-level)

Sources: `KeyBundle::encrypt_bytes_with_iv` and `decrypt` (`[AS] .../sync15/src/key_bundle.rs`);
`[AS] components/support/rc_crypto/src/aead/aes_cbc.rs`; `ciphertextHMAC`
(`[firefox] services/sync/modules/record.sys.mjs`).

**Encrypt:**

```
cleartext   = UTF-8(JSON object), MUST contain "id" equal to the BSO id
IV          = 16 random bytes
ct          = AES-256-CBC-PKCS7(encKey, IV, cleartext)          (javax: "AES/CBC/PKCS5Padding")
ciphertextB64 = Base64.standard(ct) WITH padding
hmac        = lowercaseHex( HMAC-SHA256(hmacKey, ASCII(ciphertextB64)) )   <- HMAC over the BASE64 STRING, not raw ct
payload     = {"ciphertext":ciphertextB64,"IV":Base64.standard(IV),"hmac":hmac}
```

**Decrypt:**

1. Parse the payload JSON.
2. Compute `HMAC-SHA256(hmacKey, ASCII(payload.ciphertext))` and compare it in **constant time** with
   `hexDecode(payload.hmac)`. On mismatch, **do not decrypt**.
3. AES-CBC decrypt.
4. Parse the JSON. If it contains `id`, it **must** equal the BSO id; desktop throws `Record id mismatch`.

Requirements and pitfalls:

- `hmac` must be **lowercase** hex. Desktop compares hex strings with `!=`.
- `[syncstorage-rs] docs/src/sync-client/global-storage-v5.md` shows `base64(hmac)` in an example. That is wrong;
  every implementation uses hex.

### 4.5 crypto/keys: default and per-collection keys

The `crypto/keys` BSO (id `keys`) is encrypted with the **kSync bundle** (§2.5). Its cleartext is the
`CryptoKeysRecord` (`[AS] .../sync15/src/record_types.rs`, `collection_keys.rs`):

```json
{"id":"keys","collection":"crypto","default":["<b64 32-byte encKey>","<b64 32-byte hmacKey>"],
 "collections":{"<collection>":["<b64 enc>","<b64 hmac>"]}}
```

Key selection for collection `C` is `collections[C]` if present, otherwise `default` (`key_for_collection`). Base64 here
is standard with padding.

- **The timestamp must be cached.** Store `crypto/keys` together with its `modified` value. If
  `info/collections["crypto"]` ever differs from the cached value, re-fetch the keys.
- **HMAC failure on crypto/keys means kSync is wrong** (keys were reset). **Never regenerate keys.** AS only does that
  in `FreshStartRequired`, which first wipes the server. Abort and re-authenticate.

### 4.6 meta/global semantics: how a new client avoids wiping anything

`meta/global` cleartext (`MetaGlobalRecord`, `[AS] .../sync15/src/record_types.rs`):

```json
{"syncID":"<12-char guid>","storageVersion":5,
 "engines":{"clients":{"version":1,"syncID":"..."},"bookmarks":{"version":2,"syncID":"..."},
            "history":{"version":1,"syncID":"..."},"passwords":{"version":1,"syncID":"..."},
            "tabs":{"version":1,"syncID":"..."},"prefs":{"version":2,"syncID":"..."},
            "addons":{"version":1,"syncID":"..."},"forms":{"version":1,"syncID":"..."},
            "addresses":{"version":1,"syncID":"..."},"creditcards":{"version":1,"syncID":"..."},
            "spaces":{"version":3,"syncID":"..."}},
 "declined":["<engine names the user turned off account-wide>"]}
```

**Engine versions.** AS `DEFAULT_ENGINES` (`[AS] .../sync15/src/client/state.rs`) and desktop engines agree:

| Engine | Version |
|---|---|
| passwords | 1 |
| clients | 1 |
| addons | 1 |
| addresses | 1 |
| **bookmarks** | **2** |
| creditcards | 1 |
| forms | 1 |
| history | 1 |
| **prefs** | **2** |
| tabs | 1 |
| **spaces** (Zen) | **3** (`ZenSpacesSyncEngine.version`) |

`STORAGE_VERSION = 5`.

**What AS does when something is missing or mismatched** (`SetupStateMachine::advance`):

| Condition | AS action |
|---|---|
| `meta/global` 404 | **FreshStartRequired**: wipe server, new meta/global, new crypto/keys |
| `storageVersion < 5` | **FreshStartRequired** |
| `storageVersion > 5` | `ClientUpgradeRequired` |
| `crypto/keys` 404 | **FreshStartRequired** |
| `meta/syncids` with `version > 1` | `ClientUpgradeRequired` |

**What desktop does per engine** (`_resolveEngineMetaLegacy` / `_reconcileEngineData`,
`[firefox] services/sync/modules/engines.sys.mjs`):

| Server entry vs. local engine | Desktop action |
|---|---|
| Engine entry missing (and not adoptable from meta/syncids) | `resetSyncID()` = new syncID **plus `wipeServer()` of that collection**; then updates meta/global |
| Entry version **<** local version | Same: reset and wipe |
| Entry version **>** local version | Refuse (`VERSION_OUT_OF_DATE`) |
| Entry syncID ≠ local syncID | Local reset (`resetClient`, lastSync=0); keep server data |

**Rules for this client (read-mostly, never destructive):**

1. **Never** PUT `meta/global`, PUT `crypto/keys`, PUT `meta/syncids`, or issue any `DELETE`. If `meta/global` or
   `crypto/keys` is missing, has the wrong version, or fails to decrypt: **stop** and show "Open Zen to finish setting
   up Sync". Zen/desktop will repair or fresh-start.
2. Treat an engine as enabled only if `meta/global.engines[name]` exists, its `version` equals the version you
   implement, and `name ∉ declined`.
   - If an entry is missing, check `meta/syncids` (below) before giving up.
   - Never add an entry yourself. AS's `fixup_meta_global` would add one, and in desktop terms that would force other
     clients to reset.
3. **Persist per engine** `{globalSyncID, engineSyncID, lastSync}`. If either syncID changes:
   - set lastSync=0 and drop your cached copy of that collection;
   - re-download everything;
   - re-upload your own records (clients and tabs);
   - do **not** re-upload other data.
4. For a `version` higher than yours, skip that engine.

**`meta/syncids`** applies to per-device engine choices (`services.sync.perDeviceEngineChoices`; default **false** on
desktop and Zen, see `[firefox] services/sync/modules/main.sys.mjs`). Sources: `SyncIdsRecord`
(`[AS] .../record_types.rs`), `[AS] .../client/sync_ids.rs`, and `_resolveEngineMetaPerDevice` (desktop).

```json
{"version":1,"globalSyncID":"<meta/global syncID>","engines":{"<name>":{"version":<n>,"syncID":"<id>"}}, ...unknownFieldsPreserved}
```

An entry is usable only if `version == 1`, `globalSyncID == meta/global.syncID`, and the engine's `syncID` is
non-empty. Read it only; adopt such an entry when `meta/global` lacks the engine.

---

## 5. Record formats

All of these are the decrypted cleartext of the BSO payload. Desktop record field lists come from `Utils.deferGetSet(...)`
in `[firefox] services/sync/modules/engines/*.sys.mjs`. Always **round-trip unknown fields** when you rewrite a record
you did not create; AS keeps `unknown_fields` for exactly this reason.

### 5.1 Meta records

See §4.5 and §4.6.

### 5.2 `clients` (registers this device in Zen's device list)

Sources: `ClientRecord` and `CommandRecord` (`[AS] components/sync15/src/clients_engine/record.rs`); `Engine::sync`,
`current_client_record` (`.../clients_engine/engine.rs`); `ClientsRec`, stale-client logic and `getClientType`
(`[firefox] services/sync/modules/engines/clients.sys.mjs`).

Your own record. **BSO id = record id = your FxA device id** (32 hex chars), as AS does. Desktop uses a random
`services.sync.client.GUID`; either works.

```json
{"id":"<fxaDeviceId>","name":"Zen Tablet on Pixel Tablet","type":"mobile","formfactor":"tablet",
 "fxaDeviceId":"<fxaDeviceId>","protocols":["1.5"],"version":"1.0.0","os":"Android",
 "application":"<Your Browser>","appPackage":"<your.package.name>","device":"Pixel Tablet","commands":[]}
```

**Fields:**

- **`type`:** `desktop` | `mobile` | `tablet` | `vr` | `tv` (AS `DeviceType`; `"phone"` is read as mobile).
  - Desktop's icon logic: `type=="desktop"` → desktop; else if `formfactor` contains `"tablet"` → **tablet**; else phone.
  - So send `formfactor:"tablet"` to get the tablet icon.
- **`commands`:** `[{"command":"<name>","args":[...],"flowID":"<opt>"}]`. Known names:
  - `resetAll` (0 args): reset local sync state for all engines.
  - `resetEngine` (1 arg): reset local sync state for one engine.
  - `wipeEngine` (1 arg): delete local data of that engine. A read-mostly client may treat it as a reset.
  - `logout` (0 args).
  - Legacy `displayURI` (old send-tab) is obsolete.
- **Removing handled commands.** Re-upload your own record without the commands you handled. Keep commands you do not
  understand (AS behavior).
- **BSO `ttl` = 15552000** (180 days, `CLIENTS_TTL`).

**Rules desktop/Zen applies before showing a client** (`_processIncoming` / `updateKnownStaleClients`):

- A client is **hidden as stale** if `serverTime - record.modified > 604800` s (`STALE_CLIENT_REMOTE_AGE`, 7 days).
  Re-upload your own record at least every ~6 days. Once a day is a safe choice; AS refreshes after 7 days
  (`CLIENTS_TTL_REFRESH`) or on any change.
- A client is **hidden** if its `fxaDeviceId` is not in the FxA device list (`recentDeviceList` from
  `GET /v1/account/devices`). That is why §6.1 is mandatory.
- If two records share an `fxaDeviceId`, all but one are hidden.

**Sync procedure** (AS):

1. Always fetch the **whole** collection: `GET storage/clients?full=1`.
2. Apply commands addressed to you.
3. Upload your record with `X-If-Unmodified-Since = info/collections.clients`.

Reading other clients gives the device list for the "tabs from other devices" UI: `id`, `name`, `type`,
`fxaDeviceId`, `formfactor`, `os`, `application`.

### 5.3 `tabs` (show this tablet's tabs in Zen; read Zen's tabs)

Sources: `TabsRecord`, `TabsRecordTab`, `TabsRecordWindow`, `TabsRecordTabGroup` (`[AS] components/tabs/src/sync/record.rs`);
`prepare_for_upload` (`[AS] .../tabs/src/sync/mod.rs`); desktop `getAllTabsWithEstimatedMax` and `getAllClients`
(`[firefox] services/sync/modules/engines/tabs.sys.mjs`). One record per device.

**Record shape:**

```json
{"id":"<YOUR clients-record id>","clientName":"Zen Tablet on Pixel Tablet",
 "tabs":[{"title":"Example","urlHistory":["https://example.com/"],"icon":"https://example.com/favicon.ico",
          "lastUsed":1764287000,"inactive":false,"pinned":false,"index":0,"tabGroupId":"","windowId":"window-0"}],
 "windows":{"window-0":{"id":"window-0","lastUsed":0,"index":1,"windowType":0}},
 "tabGroups":{"<groupId>":{"id":"<groupId>","name":"Work","color":"blue","collapsed":false}},
 "tabsDisabled":false}
```

**Fields:**

- **`lastUsed`** in a tab is **seconds** since epoch; desktop stores ms internally and Rust divides by 1000.
- **Optional fields** that may be omitted when false/0/empty: `inactive`, `pinned`, `index`, `tabGroupId`, `windowId`,
  `windows`, `tabGroups`, `tabsDisabled`.
- **`urlHistory`:** at most 5 entries; element 0 is the current URL. Max URL length 65536.
- **Unsyncable schemes:** drop tabs whose current URL starts with `about:`, `resource:`, `chrome:`, `wyciwyg:`,
  `blob:`, `file:`, `moz-extension:` or `data:`.
- **`title`:** at most 512 bytes, truncated with `…`.
- **Order:** sort by `lastUsed` descending, then trim to a 2 MB payload (`MAX_PAYLOAD_SIZE`).
  Respect `info/configuration.max_record_payload_bytes`.

**Upload:** BSO `ttl` = **15552000** (`TABS_CLIENT_TTL`). Upload after each local change, debounced, and on every
sync.

**Display requirements on Zen/desktop** (`getAllClients`). Desktop joins on:

```
tabs BSO id == clients record id  ->  clients.fxaDeviceId  ->  non-stale FxA device
```

Records from unknown clients are dropped ("Dropping tabs from an unknown client", `[AS] .../tabs/src/storage.rs`).

**Reading Zen's tabs:**

- `GET storage/tabs?full=1` returns one record per device.
- Map each record id to a clients record to get the name, type and FxA device id.
- Skip your own id.
- Zen uses the **stock** tabs engine:
  - It lists tabs from **all spaces** with no space information. Space, essential and folder structure is only in the
    `spaces` collection (§5.8).
  - Zen folders (and split-view groups) are tab groups, so they can appear as `tabGroupId` and `tabGroups`.
  - Unloaded tabs whose `currentURI` is `about:blank` are filtered out.

### 5.4 `bookmarks` (engine version 2)

Sources: `BookmarkRecord`, `QueryRecord`, `FolderRecord`, `LivemarkRecord`, `SeparatorRecord`, `BookmarkItemRecord`
(`[AS] components/places/src/bookmark_sync/record.rs`); `[AS] .../places/src/storage/bookmarks/root_guid.rs`; desktop
`PlacesItem` / `Bookmark` / `BookmarkFolder` / ... (`[firefox] services/sync/modules/engines/bookmarks.sys.mjs`).

**Fields common to every type:**

```json
{"id":"<12-char guid or root name>","type":"bookmark|query|folder|livemark|separator",
 "parentid":"<parent record id>","parentName":"<parent title>","dateAdded":1381542355843,"hasDupe":false}
```

`dateAdded` is ms since epoch and may arrive as a string.

| `type` | Extra fields |
|---|---|
| `bookmark` | `title`, `bmkUri`, `tags:[string]`, `keyword`, `description` (desktop legacy) |
| `query` | `title`, `bmkUri` (`place:` URL), `folderName` (tag queries), `queryId` (desktop) |
| `folder` | `title`, `children:[child record ids in order]`, `description` |
| `livemark` | `title`, `feedUri`, `siteUri`, plus the folder fields. Obsolete; treat as a folder or ignore. |
| `separator` | `pos` (int) |
| tombstone | `{"id":..., "deleted":true}` |

**Roots.** Server record id → local Places GUID:

| Server id | Local GUID |
|---|---|
| `places` | `root________` |
| `menu` | `menu________` |
| `toolbar` | `toolbar_____` |
| `unfiled` | `unfiled_____` |
| `mobile` | `mobile______` |

- The `menu`, `toolbar`, `unfiled` and `mobile` folder records have `parentid:"places"`.
- No `places` record is uploaded; it is the implicit tree root.
- `tags________` is never synced.

**Tree building:**

- **`children` order is authoritative**, and the child's `parentid` should agree with it. If they disagree, trust the
  parent folder's `children` (dogear's rule).
- Orphans (whose parent is unknown) go into `unfiled`.
- You must download the **entire** collection on first sync. Afterwards fetch `newer=` and merge into your mirror.

**Writing bookmarks** (avoid it in v1). Each write must:

- upload the item **and** its parent folder with an updated `children`;
- keep unknown fields;
- use a `dateAdded`;
- set the BSO `sortindex` (desktop: folders `1000000` (`FOLDER_SORTINDEX`), bookmarks by frecency);
- be one **atomic batch** (`batch=true … commit=true`, `X-If-Unmodified-Since`). AS always uses `fully_atomic=true`.

Desktop merges with dogear; a malformed tree causes repair churn.

### 5.5 `history` (engine version 1)

Sources: `HistoryRecord` and `HistoryRecordVisit` (`[AS] components/places/src/history_sync/record.rs`);
`[AS] .../history_sync/mod.rs`; `VisitType` (`[AS] .../places/src/types.rs`); desktop
`[firefox] services/sync/modules/engines/history.sys.mjs`.

```json
{"id":"<12-char place guid>","histUri":"https://example.com/","title":"Example",
 "visits":[{"date":1319149012372425,"type":1}]}
```

- **`visits[].date`** is **microseconds** since epoch.
- **`visits[].type`** is the transition type:

  | Value | Transition |
  |---|---|
  | 1 | LINK |
  | 2 | TYPED |
  | 3 | BOOKMARK |
  | 4 | EMBED |
  | 5 | REDIRECT_PERMANENT |
  | 6 | REDIRECT_TEMPORARY |
  | 7 | DOWNLOAD |
  | 8 | FRAMED_LINK |
  | 9 | RELOAD |

  Ignore other values.
- **Visit limit:** at most 20 visits per record (`MAX_VISITS`), newest first.
- **`title`** may be `null` or missing; treat it as empty.
- **Upload:** BSO `ttl` = **5184000** s (60 days, `HISTORY_TTL`), `sortindex` = frecency.
- **Incoming:** AS fetches `full=1&newer=<lastSync>&sort=newest&limit=5000` (`MAX_INCOMING_PLACES`).
- **Outgoing:** at most 5000 places, highest frecency first, plus tombstones.
- **Merging** an incoming record means taking the union of visits by `(date, type)` and keeping the newer title.

### 5.6 `passwords` (logins, engine version 1)

Sources: `LoginPayload` (`[AS] components/logins/src/sync/payload.rs`); desktop `LoginRec`
(`[firefox] services/sync/modules/engines/passwords.sys.mjs`).

```json
{"id":"{guid} or 12-char guid","hostname":"https://example.com","formSubmitURL":"https://example.com",
 "httpRealm":null,"username":"user","password":"secret","usernameField":"login","passwordField":"pw",
 "timeCreated":1764000000000,"timePasswordChanged":1764000000000,"timeLastUsed":1764000000000,"timesUsed":3,
 "timeLastBreachAlertDismissed":null}
```

- **Exactly one of `formSubmitURL` (form login) or `httpRealm` (HTTP auth)** is set. `formSubmitURL` may be `""`.
- All times are **ms**.
- `hostname` is an origin.
- Preserve unknown fields; AS stores them encrypted and re-emits them.
- Store logins encrypted at rest. Merging is last-writer-wins by `timePasswordChanged` / `timeLastUsed`; AS's three-way
  merge is in `[AS] .../logins/src/sync/merge.rs`.

### 5.7 `prefs` (Zen settings ride here, engine version 2)

Source: `[firefox] services/sync/modules/engines/prefs.sys.mjs`. There is a single record whose id is
`PREFS_GUID = CommonUtils.encodeBase64URL(Services.appinfo.ID)`, which is padded.

- Zen does not change `appinfo.ID`, so for both Firefox and Zen the id is
  `e2VjODAzMGY3LWMyMGEtNDY0Zi05YjBlLTEzYTNhOWU5NzM4NH0=`.
- Cleartext: `{"id":"<that>","type":"pref","value":{"<pref name>": <bool|int|string|null>, ...}}`.
- Zen adds `services.sync.prefs.sync.zen.*` toggles (`[zen] prefs/zen/sync.yaml`), so Zen settings such as
  `zen.workspaces.separate-essentials`, `zen.urlbar.behavior`, `zen.view.*`, `zen.glance.*` and
  `zen.spaces-sync.normal-tabs` appear in `value`.
- Read-only for an Android browser.

### 5.8 `spaces`: Zen's custom engine (workspaces, pinned tabs, essentials, containers, folders, splits)

**History** (`[zen]` git log):

| Date | Commit | Change |
|---|---|---|
| 2024 – 2025-12-22 | — | Zen shipped an earlier `Workspaces` engine (collection `workspaces`, version 2, fields `name, icon, default, containerTabId, position, theme_type, theme_colors, theme_opacity, theme_rotation, theme_texture`) in `src/zen/workspaces/ZenWorkspacesSync.mjs` |
| 2025-12-22 | `d93c46fe` | Old engine **removed** ("Full cross-window workspace syncing"). Old accounts may still hold a stale `workspaces` collection; ignore it. |
| 2026-07-04 | `647e2196` | Current engine **added** ("Add space and container sync") |
| 2026-07-05 | `58611690` | Registry key renamed `Workspaces` → `Spaces` |
| 2026-07-09 | `61e07901` | Renamed throughout |
| later | — | Tab, folder, normal-tab, sharing and container fixes |
| 2026-11-15 | `ab814f83` | Latest: "Create missing built-in containers on demand" |

The engine is under active development; pin to version 3.

**Registration and prefs:**

- `[zen] src/services/sync/modules/service-sys-mjs.patch` adds
  `result.Spaces = {module:"resource:///modules/zen/ZenSpacesSync.sys.mjs", symbol:"ZenSpacesSyncEngine"}`.
- `SyncEngine("Spaces")` lowercases its name, so the collection is **`spaces`** (`engines.sys.mjs`:
  `this.name = name.toLowerCase()`, `engineURL = storageURL + this.name`).
- Version **3**, `syncPriority` 8.
- `services.sync.engine.spaces`: `true` only `#if IS_TWILIGHT`, otherwise `false` (`[zen] prefs/zen/sync.yaml`,
  `tools/ffprefs` `@cond`). A UI toggle exists (`account-sync-mjs.patch`).
- `zen.spaces-sync.normal-tabs` (default false) adds unpinned tabs. This pref itself syncs via prefs.

**Records.** Source: `[zen] src/zen/sync/ZenSpacesSyncModel.sys.mjs` (`projections()`, `#project*`) and
`ZenSpacesSync.sys.mjs` (`createRecord`). Every record's cleartext is

```json
{"id":"<record id>","kind":"container|space|tab|folder|split|layout","data":{ ... }}
```

Deletions are standard tombstones `{"id":..., "deleted":true}`. Records have no TTL and no sortindex.

| kind | record id | `data` fields (exact names) |
|---|---|---|
| `container` | container guid: `builtin-1`…`builtin-4` for Firefox's 4 default containers, otherwise a random UUID without braces | `guid` (string), `name` (string), `icon` (string; Firefox container icon name, e.g. `fingerprint`), `color` (string, e.g. `blue`) |
| `space` | space `uuid`, e.g. `{8c1e...}` **with braces** | `uuid`, `name` (string), `icon` (string emoji / `chrome://` icon URL, or `null`), `theme` (object or `null`, below), `containerGuid` (string or `null`: default container of the space), `children` (ordered ids of the space's **pinned-section** direct children: tab ids, folder ids, split ids) |
| `tab` | tab sync id `"<Date.now()>-<uuid without braces>"` | `tabId`; `url` (pin-time URL for pinned/essential tabs, live URL for normal tabs; never `about:blank`); `title`; `icon` (only `data:`, `chrome:`, `about:`, `resource:` URLs, else `""`); `containerGuid` (or `null`); `essential` (bool); `pinned` (bool, true for pinned **and** essentials); `workspaceUuid` (`null` for essentials); `folderId` (or `null`); `staticLabel` (string or `null`: user-renamed label); `hasStaticIcon` (bool); `defaultContainer` (bool) |
| `folder` | folder id (Zen tab-group id, e.g. `"1764287000123-42"`) | `folderId`, `name`, `icon` (user icon URL or `null`), `workspaceUuid` (or `null`), `parentFolderId` (or `null`; nested folders), `live` (`null` or `{"type":"<provider>","state":{...}}` for live folders such as RSS/GitHub; `lastFetched`/`lastErrorId` stripped), `children` (ordered direct children ids) |
| `split` | split group id | `splitId`, `gridType` (`"grid"`\|`"vsep"`\|`"hsep"`), `pinned` (bool), `tabs` (ordered tab ids, ≥2, all synced tabs), `workspaceUuid` (or `null`), `folderId` (or `null`) |
| `layout` | the literal `"layout"` (one per account) | `spaces` (ordered list of space uuids = space order), `essentials` (`{"<containerGuid or \"default\">": [ordered essential tab ids]}`) |

**`theme` object** (`nsZenThemePicker.getTheme` / `updateCurrentWorkspace`, `[zen] src/zen/spaces/ZenGradientGenerator.mjs`):

```json
{"type":"gradient","opacity":0.5,"texture":0,"textureType":"grain",
 "gradientColors":[{"c":[r,g,b] /* or a CSS color string when isCustom */,"isCustom":false,"algorithm":"",
                    "isPrimary":true,"lightness":50,"position":{"x":..,"y":..},"type":"<dot type>"}]}
```

Treat `theme` as opaque and round-trip it.

**Projection rules** (what Zen uploads):

- **Syncable tab:** it has a `zenSyncId` and is not empty, glance, or live-folder item, **and** it is pinned,
  essential, or normal-tabs syncing is on.
- **Splits** are synced only if all members are synced tabs.
- **Built-in containers** that Zen synthesized locally are not projected.
- **Normal tabs.** Records with `pinned:false` are **ignored** by any Zen device where
  `zen.spaces-sync.normal-tabs=false` (`applyBatch`).
- **Change detection.** The engine diffs SHA-256 digests of canonical JSON (recursively sorted keys) against a local
  "uploaded" snapshot (`zen-spaces-sync.json` in the profile), so unchanged records are not re-uploaded.

**Apply semantics** (`[zen] src/zen/sync/ZenSpacesSyncApplier.sys.mjs`). This matters only if you ever write:

- **Incoming always wins.** `_reconcile` returns true and drops the id from the outgoing set.
- **Apply order:** containers → tab and split deletions → spaces → folders (parents first) → tabs → splits →
  folder deletions → space deletions → ordering (`children` and `layout`).
- **Tombstones** are routed by the local element that owns the id.
  - Tombstones for the `layout` record are ignored.
  - Zen never deletes the last space.
  - Before deleting a space, Zen asks the user to confirm.
- **Unknown `kind`** values are left untouched and unacknowledged, so new kinds are forward-compatible.
- `wipe()` is a no-op ("Never delete user data on an engine wipe").

**Reading Zen spaces on Android (recommended: read-only):**

1. Group `tab` records by `workspaceUuid`. Essentials have `essential:true` and are ordered by `layout.essentials`.
2. Order spaces by `layout.spaces`.
3. Order each space's top-level pinned items by `space.children`, and each folder's items by `folder.children`.
4. Resolve `containerGuid` through `container` records. A missing container means "no container".
5. Pinned tabs and essentials open `url` as the "home" URL, labelled `staticLabel ?? title`.

Example fixture from Zen's own tests (`[zen] src/zen/tests/device_sync/head.js`, `tabRecord()`):

```json
{"id":"T","deleted":false,"cleartext":{"kind":"tab","data":{"tabId":"T","url":"https://example.com/","title":"Synced tab",
 "current":null,"icon":null,"containerGuid":null,"essential":false,"pinned":true,"workspaceUuid":"{...}",
 "folderId":null,"staticLabel":null,"hasStaticIcon":false,"defaultContainer":false}}}
```

`current` is a test-only extra; the applier ignores it.

**Writing to `spaces`** (not recommended for v1). If you do:

- Only use ids you created, plus the exact field names above.
- Keep `meta/global.engines.spaces.version == 3`.
- Never upload tombstones for ids you did not create.
- Zen will pin anything you send with `pinned !== false`.

---

## 6. FxA devices, commands and send-tab

### 6.1 Registering this device

Sources: `update_device_record` and `DeviceUpdateRequest` (`[AS] .../internal/http_client.rs`); the route
`/account/device` (`[fxa] packages/fxa-auth-server/lib/routes/devices-and-sessions.js`); the schema
(`[fxa] .../fxa-auth-server/lib/devices.js`).

```
POST https://api.accounts.firefox.com/v1/account/device
Authorization: Bearer <refresh_token>          (refreshToken strategy: allowed because the RT carries oldsync scope)
Content-Type: application/json
{"name":"Zen Tablet on Pixel Tablet","type":"tablet",
 "availableCommands":{
   "https://identity.mozilla.com/cmd/open-uri":"{\"kid\":\"<kidHex>\",\"IV\":\"<b64>\",\"hmac\":\"<hex>\",\"ciphertext\":\"<b64>\"}",
   "https://identity.mozilla.com/cmd/close-uri/v1":"<same structure, separate keys>"}}
-> {"id":"<32 hex device id>","name":..,"type":..,"availableCommands":{..},"pushEndpointExpired":false, ...}
```

**Fields** (validated by the `SCHEMA` object in `[fxa] .../fxa-auth-server/lib/devices.js`):

| Field | Rules |
|---|---|
| `name` | ≤255 chars, display-safe Unicode |
| `type` | String ≤16. Used values: `desktop`, `mobile`, `tablet`, `vr`, `tv`. Fenix sends `mobile`. |
| `id` | Omitted on create. On update, the server reuses the device bound to the refresh token. |
| `pushCallback`, `pushPublicKey`, `pushAuthKey` | All three or none. `pushCallback` must match `^https://[a-zA-Z0-9._-]+(\.services\.mozilla\.com\|autopush\.dev\.mozaws\.net\|autopush\.stage\.mozaws\.net)(:\d+)?(/.*)?$` (`push.allowedServerRegex`, `[fxa] .../fxa-auth-server/config/index.ts`), i.e. Mozilla autopush only. |
| `availableCommands` | Map of command name → string ≤2048 |

- One device is bound per refresh token. Store the returned `id`; it is your `fxaDeviceId` for the clients record.
- Re-POST only when the name, type or commands change. The server ignores spurious updates (`isSpuriousUpdate`).

### 6.2 Device list, attached clients and profile

- **`GET /v1/account/devices?filterIdleDevicesTimestamp=<ms now - 21 days>`** with `Authorization: Bearer <refresh_token>`.
  AS uses `DEVICES_FILTER_DAYS = 21`. It returns an array of:

  ```json
  {"id":"<hex32>","isCurrentDevice":bool,"lastAccessTime":<ms|null>,"location":{"city","country","state","stateCode"},
   "name":"..","type":"desktop|mobile|tablet|..","pushCallback":<str|null>,"pushPublicKey":..,"pushAuthKey":..,
   "pushEndpointExpired":bool,"availableCommands":{"<cmd>":"<json string>"}}
  ```

  Desktop's send-tab target rule (`getSendTabTargets`, `[firefox] browser/base/content/browser-sync.js`):
  `!isCurrentDevice && availableCommands["https://identity.mozilla.com/cmd/open-uri"]`. **Push is not required.**
- **`GET /v1/account/attached_clients`** with `Authorization: Bearer fxs_<tokenId>` (**session token only**).
  It returns `[{clientId, deviceId, sessionTokenHandle?, refreshTokenId, isCurrentSession, isSyncCapable, deviceType,
  name, createdTime, lastAccessTime, scope, location, userAgent, os, ...}]`
  (`[fxa] .../fxa-auth-server/lib/routes/attached-clients.js`).
- **`GET https://profile.accounts.firefox.com/v1/profile`** with `Authorization: Bearer <access token, scope profile>`.
  It returns `{uid, email, displayName, avatar, avatarDefault, ...}`. Send `If-None-Match: "<etag>"` to get 304
  (`get_profile`).

### 6.3 Polling for incoming commands (no push needed)

```
GET https://api.accounts.firefox.com/v1/account/device/commands?index=<lastHandledIndex+1>&limit=100
Authorization: Bearer <refresh_token>
-> {"index":<highest index returned>,"last":bool,"messages":[{"index":N,"data":{"command":"https://identity.mozilla.com/cmd/open-uri","payload":{"encrypted":"<b64url>"},"sender":"<device id>"}}]}
```

- After processing, store `lastHandledIndex = response.index`. AS starts from `0+1` (`poll_device_commands`).
- **TTL:** the open-uri default is **30 days** (`DEFAULT_COMMAND_TTL`); close-uri uses 2 days (`COMMAND_TTL`,
  `[AS] .../commands/close_tabs.rs`).
- **Polling schedule:** poll on app start or resume and every few minutes while in the foreground.
- **Push** would deliver `{"version":1,"command":"fxaccounts:command_received","data":{"command","index","sender","url"}}`
  (`[fxa] .../fxa-auth-server/lib/pushpayloads.schema.json`). It needs a Mozilla autopush subscription; skip it.

### 6.4 Send-tab key bundle (the value of `availableCommands[...]`)

Sources: `PrivateCommandKeys`, `PublicCommandKeys`, `CommandKeysPayload` and `extract_oldsync_key_components`
(`[AS] components/fxa-client/src/internal/commands/keys.rs`); desktop `_encrypt`, `_decrypt` and
`_generateAndPersistCommandKeys` (`[firefox] services/fxaccounts/FxAccountsCommands.sys.mjs`).

1. Generate a long-lived P-256 key pair plus `authSecret` = 16 random bytes for **each** command (open-uri and
   close-uri), and persist both.
2. Build the inner JSON `{"publicKey":"<b64url_nopad(65-byte uncompressed 04||X||Y)>","authSecret":"<b64url_nopad(16 bytes)>"}`.
3. Encrypt that JSON exactly like a BSO payload (§4.4), but with the **kSync bundle** (`kSync[0:32]` / `kSync[32:64]`),
   giving `{IV, hmac, ciphertext}`.
4. The command value is the **JSON string** `{"kid":"<kidHex>","IV":..,"hmac":..,"ciphertext":..}`.
   - `kidHex` = lowercase hex of `b64url_decode(kid.substringAfter('-'))` (§2.5).
   - Senders reject the target if their `kidHex` differs ("Target Send Tab key ID is different from ours").
5. If kSync or kid ever change, regenerate the keys and re-register.

### 6.5 Receiving a tab (decrypt `payload.encrypted`)

`payload.encrypted` is `b64url_nopad` of an RFC 8188 **aes128gcm** body, keyed per RFC 8291 (Web Push):

```
body   = salt(16) || rs(uint32 BE, 4096) || idlen(1)=65 || keyid(65 = sender ephemeral pubkey 04||X||Y) || record
ecdh   = ECDH(ourCommandPriv, keyid)                                   (32 bytes)
PRKkey = HMAC-SHA256(key=authSecret, ecdh)
IKM    = HMAC-SHA256(PRKkey, "WebPush: info" || 0x00 || ourPub(65) || keyid(65) || 0x01)[0:32]
PRK    = HMAC-SHA256(key=salt, IKM)
CEK    = HMAC-SHA256(PRK, "Content-Encoding: aes128gcm" || 0x00 || 0x01)[0:16]
NONCE  = HMAC-SHA256(PRK, "Content-Encoding: nonce" || 0x00 || 0x01)[0:12]      (XOR record seq; seq=0, one record)
pt     = AES-128-GCM-decrypt(CEK, NONCE, record)          (16-byte tag at end of record, no AAD)
strip trailing 0x00 bytes, then the delimiter byte (0x02 = last record)
```

The plaintext is the `SendTabPayload` (`[AS] .../commands/send_tab.rs`):

```json
{"entries":[{"title":"..","url":"https://..","private":false}],"flowID":"<12 chars>","streamID":"<12 chars>"}
```

The last entry is the current URL. Close-tabs (`https://identity.mozilla.com/cmd/close-uri/v1`) carries
`{"urls":["https://..."],"flowID":"..","streamID":".."}`.

### 6.6 Sending a tab to Zen

1. List devices (§6.2) and pick the target.
2. `bundle = JSON(target.availableCommands["https://identity.mozilla.com/cmd/open-uri"])`.
3. Check that `bundle.kid == ourKidHex`.
4. Decrypt `{IV, hmac, ciphertext}` with the kSync bundle to get `{publicKey, authSecret}`.
5. Encrypt the UTF-8 JSON payload with aes128gcm. This is the mirror of §6.5:
   - generate an ephemeral P-256 key and a random 16-byte salt;
   - `keyid` = ephemeral public key, `rs = 4096`;
   - plaintext = `payload || 0x02`.
6. Send it:

```
POST https://api.accounts.firefox.com/v1/account/devices/invoke_command
Authorization: Bearer <refresh_token>
Content-Type: application/json
{"command":"https://identity.mozilla.com/cmd/open-uri","target":"<zen device id>","payload":{"encrypted":"<b64url_nopad(body)>"}}
-> {"enqueued":true,"notified":true|false,"notifyError":"<opt>"}
```

`ttl` is optional; the open-uri default is 30 days. A 429 carries `Retry-After`. Zen picks the tab up via push.

### 6.7 Sign-out

1. `POST /v1/account/device/destroy {"id":"<deviceId>"}` with `Authorization: Bearer <rt>`. Alternatively, destroying
   the refresh token destroys the device.
2. `POST https://oauth.accounts.firefox.com/v1/destroy {"refresh_token":"<rt>"}`.
3. Delete kSync, the tokens, and all local sync state.

Optionally delete your own `clients` and `tabs` records first:
`DELETE E/storage/tabs/<id>` and `DELETE E/storage/clients/<id>`. These are the only DELETEs this client should ever
issue, and only for its own ids. Desktop does this for tabs in `removeClientData`.

---

## 7. Minimal safe client algorithm

### 7.1 Persistent state

| Group | Items |
|---|---|
| FxA | refresh token + scopes; kSync (64 bytes); kid; session token (optional); FxA device id; command key pairs + auth secrets; `lastHandledCommandIndex` |
| Sync | cached tokenserver token (id, key, api_endpoint, expiry); previous `api_endpoint`; `meta/global` + its `modified`; decrypted `crypto/keys` + `modified` |
| Per engine | `{globalSyncID, engineSyncID, lastSync (server ts string)}` |
| Local mirrors | Remote clients, remote tabs, bookmarks tree, history, logins, spaces |

### 7.2 First sync (after sign-in)

1. **Tokens.** Get an oldsync access token (§2.2), then the tokenserver token (§3.1).
2. **`GET info/collections`.** If it is empty or has no `meta`/`crypto`, the account has never synced. **Stop** and ask
   the user to sync Zen first; do not fresh-start.
3. **`GET storage/meta/global`.**
   - Require `storageVersion == 5`; otherwise stop.
   - Also `GET storage/meta/syncids` (404 is fine).
4. **`GET storage/crypto/keys`.** Verify the HMAC with kSync and decrypt. On failure, stop and re-authenticate.
5. **Engine plan.** For each engine you implement, it is *enabled* if all of these hold:
   - an entry exists (or is adoptable from meta/syncids);
   - `version` == yours;
   - `name ∉ declined`.

   Record the syncIDs.
6. **FxA device.** Register it if it is not yet registered (§6.1).
7. **clients** (always first):
   1. `GET storage/clients?full=1`.
   2. Process your own commands.
   3. `POST storage/clients?batch=true&commit=true` with your record (ttl 15552000) and
      `X-If-Unmodified-Since: info/collections.clients` (or `0` if the collection is absent).
8. **tabs:**
   1. `GET storage/tabs?full=1` and store the other devices' tabs.
   2. `POST` your tabs record (ttl 15552000) with XIUS = `info/collections.tabs`.
9. **bookmarks:** `GET storage/bookmarks?full=1`, the whole collection (page with `limit` + `offset` if large). Build
   the tree read-only.
10. **history:** `GET storage/history?full=1&sort=newest&limit=5000`. Optionally page with `offset` for more.
11. **passwords:** `GET storage/passwords?full=1`.
12. **spaces** (optional, if enabled with version 3): `GET storage/spaces?full=1`.
13. **Save `lastSync`.** This is what AS does (`apply(timestamp)` then `set_uploaded(modified)`):
    - For each engine, set `lastSync = info/collections[coll]` as captured at the start of this sync.
    - After a successful upload to `coll`, set `lastSync = "modified"` from the POST response.
    - This is safe because the XIUS on that POST guarantees nobody else wrote in between. Re-downloading a few records
      on the next sync is harmless.

### 7.3 Incremental sync (periodic, or on resume)

1. Refresh tokens as needed.
2. `GET info/collections` with `X-If-Modified-Since: <last info/collections X-Last-Modified>`. On **304** with nothing
   to upload, you are done.
3. If `info.meta != cached meta modified`, re-fetch meta/global (and syncids):
   - storage version changed → stop;
   - global syncID changed → reset all engines;
   - an engine syncID changed → reset that engine;
   - an engine became declined or missing → stop syncing it and keep local data.
4. If `info.crypto != cached`, re-fetch and decrypt crypto/keys.
5. clients: re-fetch fully when `info.clients > lastSync.clients`. Upload your record if it changed, has pending
   command acks, or is older than 24 h.
6. For every other enabled engine where `info[coll] > lastSync[coll]`: `GET storage/<coll>?full=1&newer=<lastSync>`
   and merge.
7. Upload your tabs record when local tabs changed, or every 24 h.
8. Poll device commands (§6.3).

### 7.4 Conflict and error handling

- **412 on POST:** another device wrote since your download. Re-download with `newer=`, merge, rebuild the outgoing
  record, and retry. Your clients and tabs records are owned by you alone, so simply retrying with the new XIUS is
  correct. Cap retries at 2 per sync.
- **Merging others' data you mirror:** server wins for bookmarks, history and logins in a read-mostly client; just
  apply incoming records.
- **If you later add writes:**
  - history: visit union;
  - passwords: newest `timePasswordChanged` wins, else newest `timeLastUsed`;
  - bookmarks: structural merge with the full tree and atomic batch upload.
- **Bad records:** malformed JSON, HMAC failure or id mismatch on an individual record. Skip and log it; do not abort
  the engine.
- **Backoff:** honor `X-Weave-Backoff` and `Retry-After` globally. Honor FxA `429` + `Retry-After` per path.
- **Node reassignment** (§3.1) or a `meta/global` syncID change: reset local sync state (lastSync=0, mirrors marked
  stale), then run the first-sync steps 3–13 again. Never upload others' data.

### 7.5 What a read-mostly client can safely skip

- **Writing** bookmarks, history, passwords, prefs or spaces. Reading is enough to show Zen data.
- **Skippable engines:** forms, addons, addresses, creditcards and prefs, and `spaces` if you do not show it.
- Generating or uploading meta/global, crypto/keys or meta/syncids, and any wipe or fresh start.
- Web Push. Use command polling.
- **Pairing authority** role, and `oauth_flow_begin`/`oauth_flow_is_active` (they only matter for Firefox UAs).
- **Bookmark "repair"** requests or responses, telemetry, and `flowID`/`streamID` semantics. Generate random 12-char
  ids when sending.

**Not skippable if you want visibility in Zen:**

- the FxA device record (§6.1);
- your `clients` record, re-uploaded at least every ~6 days;
- your `tabs` record with the same id as the clients record.

---

## 8. Test vectors

Every vector below was **recomputed and passed** with Python `cryptography` and with Java `javax.crypto`
(`KeyAgreement("ECDH")`, `AES/GCM/NoPadding`, `AES/CBC/PKCS5Padding`, `HmacSHA256`).

### 8.1 JWE `keys_jwe` decrypt (ECDH-ES + A256GCM)

Source: `test_flow`, `[AS] components/fxa-client/src/internal/scoped_keys.rs`.

**Local key pair:**

```
d = UayD4kn_4QHvLvLLSSaANfDUp9AcQndQu_TohQKoyn8
x = ARvGIPJ5eIFdp6YTM-INVDqwfun2R9FfCUvXbH7QCIU
y = hk8gP0Po8nBh-WSiTsvsyesC5c1L6fGOEVuX8FHsvTs
keys_jwk = eyJrdHkiOiJFQyIsImNydiI6IlAtMjU2IiwieCI6IkFSdkdJUEo1ZUlGZHA2WVRNLUlOVkRxd2Z1bjJSOUZmQ1V2WGJIN1FDSVUiLCJ5IjoiaGs4Z1AwUG84bkJoLVdTaVRzdnN5ZXNDNWMxTDZmR09FVnVYOEZIc3ZUcyJ9
```

**JWE:**

```
eyJhbGciOiJFQ0RILUVTIiwia2lkIjoiNFBKTTl5dGVGeUtsb21ILWd2UUtyWGZ0a0N3ak9HNHRfTmpYVXhLM1VqSSIsImVwayI6eyJrdHkiOiJFQyIsImNydiI6IlAtMjU2IiwieCI6IlB3eG9Na1RjSVZ2TFlKWU4wM2R0Y3o2TEJrR0FHaU1hZWlNQ3lTZXEzb2MiLCJ5IjoiLUYtTllRRDZwNUdSQ2ZoYm1hN3NvNkhxdExhVlNub012S0pFcjFBeWlaSSJ9LCJlbmMiOiJBMjU2R0NNIn0..b9FPhjjpmAmo_rP8.ur9jTry21Y2trvtcanSFmAtiRfF6s6qqyg6ruRal7PCwa7PxDzAuMN6DZW5BiK8UREOH08-FyRcIgdDOm5Zq8KwVAn56PGfcH30aNDGQNkA_mpfjx5Tj2z8kI6ryLWew4PGZb-PsL1g-_eyXhktq7dAhetjNYttKwSREWQFokv7N3nJGpukBqnwL1ost-MjDXlINZLVJKAiMHDcu-q7Epitwid2c2JVGOSCJjbZ4-zbxVmZ4o9xhFb2lbvdiaMygH6bPlrjEK99uT6XKtaIZmyDwftbD6G3x4On-CqA2TNL6ILRaJMtmyX--ctL0IrngUIHg_F0Wz94v.zBD8NACkUcZTPLH0tceGnA
```

**Intermediates** (computed in this session):

```
header = {"alg":"ECDH-ES","kid":"4PJM9yteFyKlomH-gvQKrXftkCwjOG4t_NjXUxK3UjI","epk":{"kty":"EC","crv":"P-256","x":"PwxoMkTcIVvLYJYN03dtcz6LBkGAGiMaeiMCySeq3oc","y":"-F-NYQD6p5GRCfhbma7so6HqtLaVSnoMvKJEr1AyiZI"},"enc":"A256GCM"}
Z      = 7e10e7c909290c47ef711ac1313959dfa2de401ddcd07f6e5476099797f7ad22
CEK    = c9b92e59b1fa0124a299e2141d2b004ef77c79c35fd7dd84ef3d31cc71367d2c
```

**Plaintext** = the scoped-key JSON in §2.5, giving

```
kSync enc  (b64) = 8ek1VNk4sjrNP0DhGC4crzQtwmpoR64zHuFMHb4Tw+c=
kSync hmac (b64) = sUe9GdkkiHzEqyQ0yxGYnfZQ9OfoWwN59kOBLI5btbQ=
```

### 8.2 kB → kSync and kid (desktop derivation)

Source: `test_derive_legacy_sync_key_test_vector`, `[firefox] services/fxaccounts/tests/xpcshell/test_keys.js`.

```
kB = eaf9570b7219a4187d3d6bf3cec2770c2e0719b7cc0dfbb38243d6f1881675e9, keyRotationTimestamp = 1510726317123
k   = DW_ll5GwX6SJ5GPqJVAuMUP2t6kDqhUulc2cbt26xbTcaKGQl-9l29FHAQ7kUiJETma4s9fIpEHrt909zgFang
kid = 1510726317123-IqQv4onc7VcVE1kTQkyyOw        (X-Client-State hex = 22a42fe289dced5715135913424cb23b)
```

RFC 5869 test case 1 (HKDF sanity check, `[AS] components/support/rc_crypto/src/hkdf.rs`):

```
IKM  = 0x0b * 22, salt = 000102030405060708090a0b0c, info = f0f1f2f3f4f5f6f7f8f9, L=42
OKM  = 3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865
```

### 8.3 Hawk header MAC

Source: `test_hawk_signing`, `[AS] components/support/rc_crypto/src/hawk_crypto.rs`.

```
key   = [11,19,228,209,79,189,200,59,166,47,86,254,235,184,120,197,75,152,201,79,115,61,111,242,219,187,173,14,227,108,60,232]
ts=1000, nonce="nonny", POST, host mysite.com, port 443, resource /v1/api, no hash, no ext
normalized = "hawk.1.header\n1000\nnonny\nPOST\n/v1/api\nmysite.com\n443\n\n\n"
mac bytes = [192,227,235,121,157,185,197,79,189,214,235,139,9,232,99,55,67,30,68,0,150,187,192,238,21,200,209,107,245,159,243,178]
mac (b64) = wOPreZ25xU+91uuLCehjN0MeRACWu8DuFcjRa/Wf87I=
```

Payload hash vector (`test_hawk_hashing`): `SHA-256("hawk.1.payload\ntext/plain\npàyload\n")` =
`[228,238,241,224,235,114,158,112,211,254,118,89,25,236,87,176,181,54,61,135,42,223,188,103,194,59,83,36,136,31,198,50]`.

### 8.4 Hawk header for a storage request (illustrative; same algorithm, computed here)

```
token.key string = "zGsNpvBeHr8n6Rj3Yt0Vw9Qk2LmAaXc4E5sDf6Gh7Jk="   (HMAC key = these 44 ASCII bytes)
GET https://sync-1-us-west1-g.sync.services.mozilla.com/1.5/12345678/info/collections, ts=1764288000, nonce="q1w2e3r4"
normalized = "hawk.1.header\n1764288000\nq1w2e3r4\nGET\n/1.5/12345678/info/collections\nsync-1-us-west1-g.sync.services.mozilla.com\n443\n\n\n"
Authorization: Hawk id="<token.id>", ts="1764288000", nonce="q1w2e3r4", mac="030/FGx2rBWz1g8je95kLJTcLLcrDz1UyzHHw+6VdNI="
```

### 8.5 BSO payload decrypt and encrypt (AES-256-CBC + HMAC over base64)

Source: `[AS] components/sync15/src/key_bundle.rs` tests. `test_encrypt` also checks that encrypting with this IV
reproduces the same ciphertext.

```
encKey  (b64) = 9K/wLdXdw+nrTtXo4ZpECyHFNr4d7aYHqeg3KW9+m6Q=
hmacKey (b64) = MMntEfutgLTc8FlTLQFms8/xMPmCldqPlq/QQXEjx70=
IV      (b64) = GX8L37AAb2FZJMzIoXlX8w==
ciphertext (b64) = NMsdnRulLwQsVcwxKW9XwaUe7ouJk5Wn80QhbD80l0HEcZGCynh45qIbeYBik0lgcHbKmlIxTJNwU+OeqipN+/j7MqhjKOGIlvbpiPQQLC6/ffF2vbzL0nzMUuSyvaQzyGGkSYM2xUFt06aNivoQTvU2GgGmUK6MvadoY38hhW2LCMkoZcNfgCqJ26lO1O0sEO6zHsk3IVz6vsKiJ2Hq6VCo7hu123wNegmujHWQSGyf8JeudZjKzfi0OFRRvvm4QAKyBWf0MgrW1F8SFDnVfkq8amCB7NhdwhgLWbN+21NitNwWYknoEWe1m6hmGZDgDT32uxzWxCV8QqqrpH/ZggViEr9uMgoy4lYaWqP7G5WKvvechc62aqnsNEYhH26A5QgzmlNyvB+KPFvPsYzxDnSCjOoRSLx7GG86wT59QZw=
hmac (hex) = b1e6c18ac30deb70236bc0d65a46f7a4dce3b8b0e02cf92182b914e3afa5eebc   (= HMAC-SHA256(hmacKey, ASCII(ciphertext b64)))
cleartext  = {"id":"5qRsgXWRJZXr","histUri":"file:///Users/jason/Library/Application%20Support/Firefox/Profiles/ksgd7wpk.LocalSyncServer/weave/logs/","title":"Index of file:///Users/jason/Library/Application Support/Firefox/Profiles/ksgd7wpk.LocalSyncServer/weave/logs/","visits":[{"date":1319149012372425,"type":1}]}
```

This is also a valid history record (§5.5).

### 8.6 Session token → `fxs_` bearer

Source: `derive_bearer_token_from_existing_session_token`, `[AS] .../internal/http_client.rs`.

```
sessionToken = 0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f
Authorization: Bearer fxs_923ee512d6153af6796ecb3aaddb1e8a48a713ef79cf0dbcfcc124456fd3ed6a
(okm[32:64] legacy Hawk key = 35456ac60b4940ad3190dbc15832e93c25ebf5182f916d3257cf3604c2999920)
```

### 8.7 Send-tab aes128gcm decrypt

This is RFC 8291 Appendix A, re-verified here.

```
ua_private  = q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94
ua_public   = BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4
auth_secret = BTBZMqHH6r4Tts7J_aSIgg
body (b64url) = DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN
-> rs=4096, idlen=65; ecdh = kyrL1jIIOHEzg3sM2ZWRHDRB62YACZhhSlknJ672kSs; IKM = S4lYMb_L0FxCeq0WhDx813KgSYqU26kOyzWUdsXYyrg
-> CEK = oIhVW04MRdy2XN9CiKLxTg; NONCE = 4h_95klXJ5E_qnoN
-> plaintext = "When I grow up, I want to be a watermelon" + 0x02
```

### 8.8 Other fixtures worth copying into unit tests

| Fixture | Source |
|---|---|
| WebChannel messages (`fxa_status`, `oauth_login`, `login`, `pair_oauth_start`) | `[firefox] mobile/android/android-components/components/feature/accounts/src/test/java/mozilla/components/feature/accounts/FxaWebChannelFeatureTest.kt` |
| meta/syncids JSON | `[AS] components/sync15/src/record_types.rs` (`sync_ids_tests`) |
| Clients records with commands | `[AS] components/sync15/src/clients_engine/engine.rs` (`test_clients_sync`) |
| Tabs payload | `[AS] components/tabs/src/sync/record.rs` (`test_payload`) |
| Bookmark trees with roots | `[AS] components/places/src/bookmark_sync/engine.rs` (tests around line 2500–2640) |
| Zen spaces records | `[zen] src/zen/tests/device_sync/*.js` |

---

## 9. Blockers and risks

1. **Client-ID restriction (the main blocker).**
   - Server-side, Sync keys and the `oldsync` scope are gated three ways:
     - per-client `allowedScopes`;
     - the `OAUTH_NATIVE_CLIENT_IDS` / `MOBILE_OAUTH_NATIVE_CLIENT_IDS` allowlists (`[fxa] libs/accounts/oauth/src/lib/oauth.ts`);
     - `oauthServer.exchange.allowedClientsForService.sync` (`[fxa] .../fxa-auth-server/config/index.ts`).
   - Your own client ID would be an "OAuth web" relier without keys. **You must reuse Fenix's `client_id`
     (`a2270f727f45f648`).** Third-party Firefox forks do this, but it means:
     - Mozilla's terms and branding policies apply;
     - Mozilla can change these rules or block the client at any time;
     - FxA shows your device as a "Firefox for Android" connection under the attached clients' `clientId`.
   - The ReferenceBrowser id `3c49430b43dfba77` is meant for testing, and its production registration is unknown.
2. **Not Gecko.** The FxA page does not need Firefox, because detection uses `client_id`. But:
   - `fxaccounts:fxa_status` and OAuth flow recovery are only sent to Firefox-like UAs (`isProbablyFirefox`). Defaults
     are used otherwise, which is fine.
   - Do not spoof a **desktop** Firefox UA. The auth server infers "pairing authorization" from a mobile client id
     plus a desktop Firefox UA (`isPairingAuthorization`, `[fxa] .../lib/routes/oauth/authorization.js`).
   - Passkeys and third-party sign-in inside a WebView may be limited. Sync still requires password entry.
3. **Push.** FxA accepts only Mozilla autopush endpoints. Fenix's FCM sender is not available to you. Use
   command polling; send-tab and close-tab latency then equals the poll interval.
4. **Zen spaces availability.**
   - The engine is enabled by default only on **Twilight** builds; release Zen users must enable "Sync Spaces".
     Normal tabs need `zen.spaces-sync.normal-tabs`.
   - The engine is 5 months old and changing quickly, with many fix commits through Nov 2026. Pin to version 3,
     ignore unknown `kind`s, and stay read-only.
5. **Never fresh-start.** AS's state machine wipes the server on a missing meta/global or crypto/keys
   (`FreshStartRequired`). A port of AS logic must remove that path (§4.6).
6. **Unverified live values.** Production base URLs and `info/configuration` limits could not be fetched from the
   build container (accounts.firefox.com was blocked). Discover them at runtime (§1.1).
7. **Desktop staleness rules.**
   - A clients record older than 7 days, or one whose `fxaDeviceId` is not in the FxA device list, disappears from
     Zen.
   - FxA's device list filters out devices idle for more than 21 days, so keep using the refresh token at least
     weekly.

---

## Appendix A. Kotlin crypto (javax.crypto, Android-compatible)

This mirrors the Java harness that passed every §8 vector. It uses `java.util.Base64` (API 26+); on older APIs use
`android.util.Base64` with `NO_WRAP` / `URL_SAFE | NO_PADDING`.

```kotlin
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.*
import java.security.interfaces.ECPublicKey
import java.security.spec.*
import javax.crypto.*
import javax.crypto.spec.*

object B64 {
    fun urlDec(s: String): ByteArray = java.util.Base64.getUrlDecoder().decode(s)          // accepts unpadded
    fun urlEnc(b: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun dec(s: String): ByteArray = java.util.Base64.getDecoder().decode(s)
    fun enc(b: ByteArray): String = java.util.Base64.getEncoder().encodeToString(b)        // padded, + /
}
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }                              // lowercase
fun String.unhex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); parts.forEach { update(it) }; doFinal() }

fun hkdf(salt: ByteArray?, ikm: ByteArray, info: ByteArray, len: Int): ByteArray {
    val prk = hmacSha256(if (salt == null || salt.isEmpty()) ByteArray(32) else salt, ikm)
    val out = ByteArray(len); var t = ByteArray(0); var pos = 0; var c = 1
    while (pos < len) { t = hmacSha256(prk, t, info, byteArrayOf(c++.toByte())); val n = minOf(t.size, len - pos)
        System.arraycopy(t, 0, out, pos, n); pos += n }
    return out
}

// ---- P-256 helpers ----
private val P256: ECParameterSpec by lazy {
    (KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair().public as ECPublicKey).params
}
fun newP256(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
fun BigInteger.to32(): ByteArray { val b = toByteArray(); return when {
    b.size == 32 -> b; b.size > 32 -> b.copyOfRange(b.size - 32, b.size); else -> ByteArray(32 - b.size) + b } }
fun pubFromXY(x: ByteArray, y: ByteArray): PublicKey = KeyFactory.getInstance("EC")
    .generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1, x), BigInteger(1, y)), P256))
fun pubFromUncompressed(p: ByteArray): PublicKey { require(p.size == 65 && p[0] == 4.toByte())
    return pubFromXY(p.copyOfRange(1, 33), p.copyOfRange(33, 65)) }
fun ECPublicKey.uncompressed(): ByteArray = byteArrayOf(4) + w.affineX.to32() + w.affineY.to32()
fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray =
    KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(pub, true); generateSecret() }

// ---- 1.3 keys_jwk / PKCE ----
fun keysJwk(pub: ECPublicKey): String =
    B64.urlEnc("""{"kty":"EC","crv":"P-256","x":"${B64.urlEnc(pub.w.affineX.to32())}","y":"${B64.urlEnc(pub.w.affineY.to32())}"}""".toByteArray())
fun randomB64Url(n: Int) = B64.urlEnc(ByteArray(n).also { SecureRandom().nextBytes(it) })
fun pkceChallenge(verifier: String) = B64.urlEnc(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

// ---- 2.4 keys_jwe ----
fun decryptKeysJwe(jwe: String, ephemeralPriv: PrivateKey): String {
    val seg = jwe.split('.'); require(seg.size == 5 && seg[1].isEmpty())
    val hdr = org.json.JSONObject(String(B64.urlDec(seg[0]), Charsets.UTF_8))
    require(hdr.getString("alg") == "ECDH-ES" && hdr.getString("enc") == "A256GCM")
    val epk = hdr.getJSONObject("epk")
    val z = ecdh(ephemeralPriv, pubFromXY(B64.urlDec(epk.getString("x")), B64.urlDec(epk.getString("y"))))
    val alg = "A256GCM".toByteArray(Charsets.US_ASCII)
    val kdfIn = ByteBuffer.allocate(4 + z.size + 4 + alg.size + 4 + 4 + 4)
        .putInt(1).put(z).putInt(alg.size).put(alg).putInt(0).putInt(0).putInt(256).array()
    val cek = MessageDigest.getInstance("SHA-256").digest(kdfIn)
    val gcm = Cipher.getInstance("AES/GCM/NoPadding")
    gcm.init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, B64.urlDec(seg[2])))
    gcm.updateAAD(seg[0].toByteArray(Charsets.US_ASCII))                 // AAD = encoded header string
    return String(gcm.doFinal(B64.urlDec(seg[3]) + B64.urlDec(seg[4])), Charsets.UTF_8)
}

// ---- 2.5 / 4.4 key bundle + BSO crypto ----
class KeyBundle(val enc: ByteArray, val mac: ByteArray) {
    companion object {
        fun fromKSync(k: ByteArray) = KeyBundle(k.copyOfRange(0, 32), k.copyOfRange(32, 64))
        fun fromB64Pair(a: org.json.JSONArray) = KeyBundle(B64.dec(a.getString(0)), B64.dec(a.getString(1)))
    }
    fun decrypt(payloadJson: String): String {
        val p = org.json.JSONObject(payloadJson)
        val ctB64 = p.getString("ciphertext")
        val mac = hmacSha256(this.mac, ctB64.toByteArray(Charsets.US_ASCII))
        if (!MessageDigest.isEqual(mac, p.getString("hmac").lowercase().unhex())) throw GeneralSecurityException("HMAC mismatch")
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(enc, "AES"), IvParameterSpec(B64.dec(p.getString("IV"))))
        return String(c.doFinal(B64.dec(ctB64)), Charsets.UTF_8)
    }
    fun encrypt(cleartextJson: String): String {
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(enc, "AES"), IvParameterSpec(iv))
        val ctB64 = B64.enc(c.doFinal(cleartextJson.toByteArray(Charsets.UTF_8)))
        val hmac = hmacSha256(mac, ctB64.toByteArray(Charsets.US_ASCII)).hex()
        return org.json.JSONObject().put("ciphertext", ctB64).put("IV", B64.enc(iv)).put("hmac", hmac).toString()
    }
}
fun kidHex(kid: String) = B64.urlDec(kid.substringAfter('-')).hex()

// ---- 2.3 session token bearer ----
fun sessionBearer(sessionTokenHex: String) =
    "Bearer fxs_" + hkdf(ByteArray(32), sessionTokenHex.unhex(), "identity.mozilla.com/picl/v1/sessionToken".toByteArray(), 64).copyOfRange(0, 32).hex()

// ---- 3.2 Hawk ----
fun hawkHeader(id: String, keyString: String, method: String, url: java.net.URL, nowSec: Long, nonce: String = randomB64Url(8)): String {
    val port = if (url.port != -1) url.port else url.defaultPort
    val resource = url.path + (url.query?.let { "?$it" } ?: "")
    val norm = "hawk.1.header\n$nowSec\n$nonce\n${method.uppercase()}\n$resource\n${url.host.lowercase()}\n$port\n\n\n"
    val mac = B64.enc(hmacSha256(keyString.toByteArray(Charsets.UTF_8), norm.toByteArray(Charsets.UTF_8)))
    return """Hawk id="$id", ts="$nowSec", nonce="$nonce", mac="$mac""""
}

// ---- 6.5 aes128gcm (send-tab receive) ----
fun ece128Decrypt(body: ByteArray, ourPriv: PrivateKey, ourPubUncompressed: ByteArray, authSecret: ByteArray): ByteArray {
    val salt = body.copyOfRange(0, 16); val idlen = body[20].toInt() and 0xff
    val keyid = body.copyOfRange(21, 21 + idlen); val record = body.copyOfRange(21 + idlen, body.size)
    val secret = ecdh(ourPriv, pubFromUncompressed(keyid))
    val ikm = hkdf(authSecret, secret, "WebPush: info\u0000".toByteArray(Charsets.US_ASCII) + ourPubUncompressed + keyid, 32)
    val cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm\u0000".toByteArray(Charsets.US_ASCII), 16)
    val nonce = hkdf(salt, ikm, "Content-Encoding: nonce\u0000".toByteArray(Charsets.US_ASCII), 12)
    val gcm = Cipher.getInstance("AES/GCM/NoPadding")
    gcm.init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
    val pt = gcm.doFinal(record)                       // single record (payload < rs)
    var end = pt.size - 1; while (end >= 0 && pt[end] == 0.toByte()) end--
    require(end >= 0 && pt[end] == 2.toByte()); return pt.copyOfRange(0, end)
}
// Encrypt (send-tab to Zen): salt=random16, eph=newP256(), secret=ecdh(eph.private, peerPub),
// ikm = hkdf(peerAuth, secret, "WebPush: info\0" + peerPub65 + ephPub65, 32); cek/nonce as above;
// ct = AES-GCM(cek, nonce, payload + 0x02); body = salt + int32BE(4096) + byte(65) + ephPub65 + ct.
```
