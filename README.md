# mcp-platform: a library for MCP servers behind the gateway

Part of [MCP Platform](https://github.com/aiwcorpo/mcp-platform), a self-hosted MCP gateway for companies. Documentation: [mcp.aiwcorpo.pl](https://mcp.aiwcorpo.pl/).

The shared library for the MCP servers of the platform (`mcp-jira`, `mcp-confluence`, ...). Since 3.0 a server stands only behind
the gateway: it does not sign users in, does not decide who may call a tool and does not ask for confirmations; the gateway does
all of that. The library verifies the gateway's internal JWT, receives the credential for the target system, audits every call and
makes sure that only safe errors leave a tool.

Stack: Java 25, Spring Boot 4.1.0, Spring AI 2.0.0 (MCP SDK 2.0.0), `mcp-contracts` 8.0.0.
Version: **5.0.0** (changes in the `CHANGELOG.md` entry for 5.0.0; moving from 4.x is its "Migracja serwera" part).

## Who this is for and how to start

The library is for the author of an MCP server that stands behind the platform gateway (`mcp-gateway`) and exposes the tools of one
system (Jira, Confluence, GitLab, ServiceDesk, OpenSearch). It is not a product to run: you add one dependency and write tools as
`@Tool` methods; the starter verifies the caller, handles the credential, the resource policy, the audit and safe errors.
Requirements: JDK 25, Maven (a wrapper is in the repository), Linux or macOS (bash 3.2 or newer); Windows only through WSL2. A
skeleton of a ready server is in `mcp-server-template`.

This file is the reference for what the starter does and how it is configured. Task-oriented guides (generating a server from the
template, writing tools, choosing the credential type, registering the manifest, testing, putting a foreign server behind the
platform, migrations) are in the developer guide of the platform documentation (`mcp-docs`, directory `docs/developer`). Within
this file: the first tool is "First server", running without the gateway is "Running locally", tests are "Server tests without the
gateway", settings are "Configuration", and moving from 4.x is the "Migracja serwera" part of the 5.0.0 entry in `CHANGELOG.md` (from 3.x: the 4.0.0 entry).

### Using the artifacts

Maven Central, group `pl.aiwcorpo.mcp`; no repository entry and no credentials needed. Import the BOM and add the starter (the
BOM also manages `mcp-contracts` 8.0.0, `mcp-cedar-entities`, `mcp-manifest` and Spring AI):

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>pl.aiwcorpo.mcp</groupId>
      <artifactId>mcp-platform-bom</artifactId>
      <version>5.0.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>pl.aiwcorpo.mcp</groupId>
    <artifactId>mcp-platform-starter</artifactId>
  </dependency>
  <dependency>
    <groupId>pl.aiwcorpo.mcp</groupId>
    <artifactId>mcp-platform-test</artifactId>
    <scope>test</scope>
  </dependency>
</dependencies>
```

| Coordinates | Packaging |
| --- | --- |
| `pl.aiwcorpo.mcp:mcp-platform-bom:5.0.0` | pom |
| `pl.aiwcorpo.mcp:mcp-platform-starter:5.0.0` | jar (with sources and javadoc) |
| `pl.aiwcorpo.mcp:mcp-platform-test:5.0.0` | jar (with sources and javadoc), test scope only |
| `pl.aiwcorpo.mcp:mcp-platform:5.0.0` | pom, parent of the BOM |

Every file on Central carries a GPG signature (`.asc`). A version is immutable once published; a fix is a new number. If you built
5.0.0 locally before it reached Central, delete `~/.m2/repository/pl/aiwcorpo/mcp/mcp-platform*/5.0.0` and let Maven fetch the
published files; the local copies are not byte-identical.

To work on the library itself, `./mvnw install` installs the modules into `~/.m2`.

## Modules

| Artifact | What it is | Scope in a server |
| --- | --- | --- |
| `pl.aiwcorpo.mcp:mcp-platform-bom` | versions: starter, test, `mcp-contracts`, Spring AI | `import` |
| `pl.aiwcorpo.mcp:mcp-platform-starter` | auto-configuration (below) and the MCP transport (streamable HTTP) | `compile` |
| `pl.aiwcorpo.mcp:mcp-platform-test` | `TestGateway`: a JWKS, internal JWTs from the contracts' test keys and the push of policy data; `LocalGateway` for one server alone | **`test` only** |

The version of the `mcp-platform` line (3.x) has nothing to do with the contracts version (the BOM manages both).

## What the starter does on every request

```
gateway --TLS (any certificate) + JWT C2 + X-MCP-Credential--> SecurityHeadersFilter
  -> CorrelationIdFilter     X-Request-Id -> MDC requestId
  -> InternalJwtFilter       JWT C2 of the right purpose, bound to the request -> CallerContext; otherwise 401
  -> PolicyDataStaleFilter   tools/call only: no policy data, or older than prv of the token -> 409 policy_data_stale
  -> CredentialHeaderFilter  X-MCP-Credential(-Type) -> CredentialContext; the headers are hidden from the rest
  -> MCP transport -> AuditingToolCallback -> argument validation -> ResourcePolicy (Cedar: call, resources from @ResourceRef)
                                           -> [ToolCallInterceptor...] -> the server's @Tool -> result filter
  GET  /.well-known/mcp-manifest     (no authentication)   -> the C6 manifest built from the server at startup, 503 until it is built
  POST /.well-known/mcp-policy-data  (JWT use=policy-data) -> the gateway replaces the policy data this server holds
```

The gateway connects to the server by the address an administrator gave it in the portal and pulls and pushes everything itself (CC-249);
the server connects to nothing of the platform but the public JWKS of the gateway. There is no client certificate on the server port and
nothing for the author to register: the two `/.well-known/` paths are at the origin of the server address, next to the MCP endpoint, and they are
the contract C14 (`openapi/mcp-server.v1.yaml`).

**`InternalJwtFilter` (C2).** It lets through only a request with a correct internal JWT: ES256, `kid` from the gateway JWKS, `iss`,
`aud` == `server-id`, `exp`/`iat` with a tolerance of up to 30 s, `exp - iat` up to
60 s, claims matching `schemas/internal-jwt.schema.json` (validated with the schema from the contracts jar; the claims `vs` and
`vsc` no longer exist, and a token with either is `401 invalid_claims`), a `jti` used for the first time (every purpose; in memory, or Redis
when `MCP_REDIS_HOST` is set), the purpose `use`, `rid` ==
`X-Request-Id`, `tool` present exactly for `tools/call` and equal to `params.name`, `resource` present exactly for `resources/read` and equal to
`params.uri` (`resource_missing`, `resource_not_allowed`, `resource_mismatch`; CC-260), and the service variant only for `initialize`,
`server/discover`, `tools/list`, `resources/list`, `resources/templates/list`, `ping` and `POST /.well-known/mcp-policy-data`. **The purpose:** `use` is
`call` for the MCP endpoint and `policy-data` for the push, and a token of one purpose is refused for another
(`401`, reason `wrong_purpose`), checked before the variant: a policy-data token presented to `tools/call` is `wrong_purpose`, not `service_token_not_allowed`.
There is no exception to `aud` == `server-id` and no purpose `manifest`: a token with `use: manifest` is `401 invalid_claims`.
**`GET /.well-known/mcp-manifest` is open.** The filter does not run for it (exact path, `GET` only, a raw URI without `;`, `..`, `%`, `\` or `//`): no token is required and an `Authorization` header that arrives is ignored. The manifest holds nothing secret (tool descriptions and policies, which are in the source of the server), and the server port is reachable only from the platform host. The policy data endpoint and the MCP endpoint stay strictly authenticated.
The starter never looks at the `Host` header, and a self-signed certificate is not compared with any `Host` on the server side.
Keys with an identifier `test-*` and the published test keys
(recognized by SPKI from `mcp-contracts/security/published-test-keys.json`) are rejected unless `allow-test-keys=true` in the `dev`
profile. The order of checks and the rejection reasons are those of the contracts' reference receiver, so all 95 vectors of
`test-vectors/jwt` give the same result and reason. `pty` (`agent` or `delegated`, anything else is `invalid_claims`) and `act` (`{sub, azp}`, exactly
when `pty` is `delegated`) are checked by the schema; a token without `pty` is a human and behaves exactly as before.

**Who may call (CC-266).** The policy data has `allowedClients` and, since 8.0.0, an optional `allowedAgentClients` (absent is empty). A token without `pty` is accepted
only when its `azp` is in `allowedClients`, a token with `pty` (`agent`, `delegated`) only when its `azp` is in `allowedAgentClients`; neither list accepts the other's clients
(`PolicyData.allows(client, principalType)`, the vectors `policy-data-gate/agent-*`, `human-*`, `delegated-*`). Until the gateway lists an agent client, every agent call is `access_denied`.

**The server serves tools only.** The starter has no wrapper for resources, prompts or completions yet, and CC-259 forbids a server to declare `completions`
or `logging`. So `spring.ai.mcp.server.capabilities.resource`, `.prompt` and `.completion` default to `false`; `UnservedPrimitivesCheck` stops the server at
startup when a `Sync*Specification` bean (or a `List` of them) exists, when the MCP server lists a resource or a prompt, or when it declares `resources`,
`prompts`, `completions` or `logging` (MCP SDK 2.0.0 adds `logging` itself and has no switch, so the check removes it from the declaration). After the token is
verified, the filter answers `resources/*`, `prompts/*`, `completion/*` and `logging/*` with JSON-RPC `-32601` (HTTP 200; a notification without an `id` gets 202), logged as `event=mcp_method_refused
method=<family>` and not audited (no C8 event fits); the request never reaches the MCP transport; a request whose token is invalid is still `401`.

A rejection is `401 {"error":"unauthenticated",...}` with `WWW-Authenticate: Bearer`; the reason is in the log
(`event=internal_jwt_rejected reason=<code>`) and the audit event, and in the body on the two well-known paths (`"reason":"wrong_purpose"` and the
others of C2, as C14 documents), where the gateway pulls and pushes, and on every path when `internal-jwt.header` is not `Authorization` or the
intermediary check is on: the gateway keeps its cached intermediary token only when the body names a reason of the internal JWT. An unavailable JWKS or Redis is `503 upstream_unavailable`, never a pass. The checks
that need only the token (up to the lifetime) run before the body is read; the one-time `jti` and the binding to the request run after it. The request
body is read once (limit `max-request-body`, otherwise 413) and must be a single JSON object without repeated keys (otherwise 400),
because the method and the tool name come from it: a JSON-RPC array or `{"name":"a","name":"b"}` could be read differently by the
MCP transport.

**Where the internal JWT is read from, and the token of an intermediary.** By default the JWT is in `Authorization: Bearer <JWT>`. A server
that runs behind an intermediary which wants a token of its own in `Authorization` sets `internal-jwt.header` to the name the gateway has
as `jwtHeader` for this server (for example `X-Gateway-Token`). Then the JWT is read only from that header: exactly one occurrence, the compact JWS
without a scheme (two occurrences, a value with a space or a `Bearer ` prefix is `malformed`, no header is `missing_token`), and a token in
`Authorization` is never taken for the internal JWT. Every check above is unchanged. The name is `Authorization` or an `X-` name that is not
reserved; the list of reserved names (`Host`, `Cookie`, `Cache-Control`, `Mcp-Session-Id`, the prefixes `X-MCP-`, `X-Forwarded-` and
`X-Original-` and the rest of `HeaderName` in `schemas/common.schema.json` of the contracts) is the one the gateway applies to what an administrator
configures. A name outside the rule stops the start.

Verification of the intermediary's token is optional and on while `internal-jwt.intermediary.issuer` is set. It reads `Authorization: Bearer <token>`
(no header is `intermediary_token_missing`, anything else wrong with the token is `intermediary_token_invalid`, both `401`): the signature by the
JWKS at `intermediary.jwks-uri` (`RS256`, `PS256`, `ES256`, narrowed with `intermediary.algorithms`), `iss` equal to `intermediary.issuer`, `aud`
containing `intermediary.audience`, `exp` (required) and `nbf` with a tolerance of 30 s. It runs after the internal JWT, so a token of the wrong
purpose stays `wrong_purpose`. The token grants nothing: none of its claims reaches `CallerContext`, the policy or the audit event. It covers the MCP endpoint and
the policy data, not the manifest. The check needs `internal-jwt.header` set to an `X-` name, because both tokens cannot share one header; the
server does not start otherwise. The JWKS is cached for `intermediary.jwks-cache-ttl` (10 minutes) and an unknown `kid` fetches it again at most once per
`intermediary.jwks-refresh-min-interval` (30 s). While the issuer cannot be reached the last copy is used for at most `intermediary.jwks-max-stale` (1 hour, raised to the TTL
when shorter), so a key the issuer has rotated out stops verifying; without a usable copy the request gets `503`, as with the gateway JWKS. A failed fetch is logged as
`event=intermediary_jwks_fetch_failed`. Keys with `use` other than `sig`, or with an `alg` other than the one in the token header, are not used.

A JWT outside `Authorization` has no protection from the HTTP caching rules, so the filter adds `Cache-Control: no-store` to every answer to an
authenticated path, refusals included. The manifest stays open: `GET /.well-known/mcp-manifest` needs no token, ignores an `Authorization` that arrives
(a token of the intermediary included) and answers `Cache-Control: no-store` as well.

Only the exact paths in `internal-jwt.unauthenticated-paths` (by default `/actuator/health`, `/actuator/health/liveness`,
`/actuator/health/readiness`) pass without a JWT, compared with the path normalized by the container and only when the raw URI is
exactly that path: a URI with `;`, `..`, `%`, `\` or `//` always goes through full verification. Patterns (`/**`) cannot be
configured.

**`CallerContext`.** The verified claims of the current request: `subject`, `username`, `groups`, `client`, `tool`, `requestId`,
`policyRevision`, `mfaAgeSeconds`, and since contracts 8.0.0 `principalType` (`pty`: `agent`, `delegated`, `null` for a human), `actorSub` and `actorClient`
(`act`, only for `delegated`; the constructor refuses any other combination); `CallerContext.current()` on the request thread. The fields correspond to the input of the Cedar
entity builder from `mcp-cedar-entities`, from which `ResourcePolicy` builds the caller: the Cedar context gets `principalType` (`user` when the token has no
`pty`) and, for `delegated`, `actor` (CC-263). Audit events carry `principalType` for an agent or a delegated call and `actorSub` and `actorClient` for a
delegated one; a human is never written (CC-264).

**`CredentialContext` (C3).** The credential for the target system, injected by the gateway:

```java
BackendCredential credential = CredentialContext.require("jira");      // missing -> credential_required (C10)
restClient.get().uri("/rest/api/2/issue/{key}", key)
        .headers(credential::applyTo)                                    // Authorization: <scheme> <value>
        .retrieve().body(Issue.class);
```

`BackendCredential` has `scheme()` (`Bearer`, `Basic`, `Token`, `ApiKey`), `value()`, `type()` (`user-oauth`, `user-secret`,
`token-exchange`, `service-account`), `authorizationValue()` and `applyTo(HttpHeaders)`; `toString()` does not show the value. A
server serves one system (`server-id` = `mcp-<system>`); asking for another is a programmer error (`IllegalStateException`). After
reading, `Authorization`, `X-MCP-Credential` and `X-PAT-*` are invisible to the rest of the request. A bad format, a type without a
credential, or two credentials give 400.

**`AuditingToolCallback`.** It wraps every tool (a `ToolCallbackProvider` or `ToolCallback` bean): it runs the tool only for a
verified caller whose JWT has a `tool` equal to the tool name (otherwise `unauthenticated` and the tool does not run), calls the
`ToolCallInterceptor` beans, maps exceptions to C10 errors and writes one C8 `tool_call` event.

**Tool errors (C10).** The only exception that leaves a tool is `SanitizedToolException`; its message is an object
`{"error":"<code>","message":"...",...}` matching `schemas/tool-error.schema.json`. Mapping: `CredentialRequiredException` ->
`credential_required` (`system`, `connectUrl`); `InvalidToolArgumentException` -> `invalid_argument` with your own message (you
write it yourself, never with the content of a backend response); any other `IllegalArgumentException` (library, conversions) ->
`invalid_argument` with a constant text; `SecurityException` -> `access_denied`; an unreachable backend or 502/503/504 ->
`upstream_unavailable`; everything else -> `internal_error`. Custom mappings are `ToolErrorMapping` beans, with C10 codes only; a
result that does not match `tool-error.schema.json` (for example a missing required field) reaches the client as `internal_error`.
The credential of the current request is removed from every message (to the client and to the log), also in URL-encoded and
JSON-escaped form. Bodies of backend error responses reach neither the client nor the log: when the exception chain contains an
exception from the packages `org.springframework.web.client`, `org.springframework.http.converter`, `com.fasterxml.jackson` or
`tools.jackson` (an HTTP error, a 200 body that cannot be parsed), the log `event=tool_failed` contains only the exception classes
and the HTTP status, without messages (wrappers such as Spring AI's `ToolExecutionException` copy fragments of the body into them).
An adapter does not need to work around this with its own `defaultStatusHandler`. The level of `event=tool_failed` depends on the
meaning of the error: an expected outcome (a caller error, a missing credential, a refusal, `not_found_or_denied`, a domain
exception with a `ToolErrorMapping`) is INFO with the C10 code and the exception class, without a message or stack; an unavailable
backend is WARN; ERROR is only for `internal_error`, which is what the server did not anticipate.

**Codes with a link (mcp-contracts CC-253).** A server may report `step_up_required`, `credential_required` and
`confirmation_required` (only the shape with `registerUrl`, never a pending call). The gateway builds every link of these codes
from its own portal address and drops the server's: `stepUpUrl`, `connectUrl` and `registerUrl` from a server never reach the
client, only its `message` does, and in `credential_required` the gateway also sets `system` to the system of the called tool. The
schema still requires `connectUrl` and `stepUpUrl`, so `credential.connect-url` stays required and a `ToolErrorMapping` for
`step_up_required` must put a valid URI in `stepUpUrl`. A `confirmation_required` with `confirmationId`, `description`,
`previewUrl` or `expiresAt` reaches the client as `internal_error`, because only the gateway holds pending calls. The starter keeps
only `registerUrl` of a `confirmation_required`, so only the registerUrl shape passes, and the gateway replaces the link.

**Audit (C8).** One JSON line per event on the logger `pl.aiwcorpo.mcp.audit` (`component: server`, `componentId` = `server-id`,
`requestId` = `rid`, `risk`, `credentialType`, `outcome`, `errorCode`, `latencyMs`, `argsLength`). Never values of arguments,
results or credentials; everything outside printable ASCII is written as a JSON escape.

**The risk flag.** Every tool has `@ToolRisk(RiskLevel.READ_ONLY | UPDATE | DESTRUCTIVE)`; without it, with a name that contradicts
the flag (`delete_*` as `READ_ONLY`), or with a repeated name the server does not start. The flag goes to
`readOnlyHint`/`destructiveHint` and to the audit (`risk`). `@McpTool` tools and hand-written `SyncToolSpecification` beans would
bypass the wrapper: the starter turns off the Spring AI annotation scanner
(`spring.ai.mcp.server.annotation-scanner.enabled=false`), and a server whose list contains a tool not registered through the
wrapper does not start (`RegisteredToolsCheck`).

**SYNC transport.** `CallerContext` and `CredentialContext` are `ThreadLocal`; `spring.ai.mcp.server.type=ASYNC` stops startup
(`CredentialTransportGuard`).

## Configuration

```yaml
aiwcorpo.mcp.platform:
  server-id: mcp-jira                                     # required
  auth-mode: gateway                                      # gateway | dev-pat (dev profile only)
  state-dir: /var/lib/mcp/state                           # MCP_STATE_DIR: the generated certificate and the cursor key live here
  internal-jwt:
    issuer: https://mcp-gateway.internal                  # default
    jwks-uri: https://mcp.example.org/.well-known/mcp-jwks.json   # required; MCP_GATEWAY_JWKS_URI; the public https JWKS of the gateway
    jwks-cache-ttl: 10m
    jwks-max-stale: 1h                                    # longer without a JWKS -> 503
    jwks-refresh-min-interval: 30s                        # an unknown kid fetches the JWKS at most once per 30 s
    header: Authorization                                 # default; behind an intermediary an X- name, e.g. X-Gateway-Token (same as the gateway's jwtHeader)
    intermediary:                                         # optional check of the intermediary's token in Authorization; needs an X- header above
      issuer: https://intermediary.corp.local             # setting it turns the check on
      jwks-uri: https://intermediary.corp.local/jwks.json # https
      audience: mcp-jira                                  # must be in aud of the token
      algorithms: [RS256, PS256, ES256]                   # default, any subset
      jwks-max-stale: 1h                                  # the last JWKS is used this long while the issuer is unreachable
    clock-skew: 30s                                       # at most 30 s
    max-lifetime: 60s                                     # at most 60 s
    replay-store: memory                                  # optional, memory | redis; unset: Redis when MCP_REDIS_HOST is set, else memory
    receiver-mode: native                                 # native | adapter (adapter sidecar) | connector (many foreign servers under /s/<serverId>/)
    allow-test-keys: false                                # true only in the dev profile
    max-request-body: 4MB
    unauthenticated-paths: [/actuator/health, /actuator/health/liveness, /actuator/health/readiness]
  credential:
    connect-url: http://localhost:18090/connections?system={system}   # required, for credential_required; the gateway replaces it
  manifest:                                               # the C6 manifest (GET /.well-known/mcp-manifest)
    version: 1.4.0                                        # required, the server's SemVer
    internal-url: https://mcp-jira.corp.test:8443/mcp     # optional and informational: the gateway connects to the address the administrator gave it
    credential-required: true
    accepted-credential-types: [user-oauth, user-secret]  # required; the first is the default type (context.credentialType in Cedar); or service-account alone
    output-file: target/mcp-manifest.json                 # optional: write the manifest at startup (the build keeps it as an artifact)
  tools.unclassified: fail                                # fail | destructive
  tools.max-filtered-elements: 200                        # the longest list in a result checked by policy (longer = internal_error)
  tools.max-result-size: 1MB                              # a larger tool result = internal_error
  paging:                                                 # cursors of paging tools (CursorCodec)
    cursor-key: ${MCP_PAGING_CURSOR_KEY}                  # optional: Base64, at least 32 bytes; unset: generated once into the state directory
    cursor-validity: 15m
  capability:                                             # the server's CapabilityProbe (optional)
    timeout: 10s
    interval: 5m                                          # interval between probes of a working system
    retry-interval: 30s                                   # interval when the system does not answer
  session.idle-timeout: 1h                                # an MCP session unused this long is closed; its id then answers 404
  session.max-count: 0                                    # at this many open sessions an initialize gets 503 with Retry-After; 0 = no cap
spring.ai.mcp.server.name: mcp-jira                      # protocol/type/endpoint are set by the starter
```

The policy data (scope mapping, allowed clients, overrides) is not configured: the gateway pushes it (see "Policies of the server").
Everything else of a deployment comes from environment variables, which the starter reads itself:

| Variable | Default | What it does |
| --- | --- | --- |
| `MCP_GATEWAY_JWKS_URI` | none, required | `internal-jwt.jwks-uri`: `https://<domain>/.well-known/mcp-jwks.json`, the public key set of the gateway, trusted with the JVM's own trust store |
| `MCP_TLS_KEYSTORE`, `MCP_TLS_STORE_PASSWORD` | none | the author's own certificate as a PKCS12 (or `.jks`) keystore; the password is required with it |
| `MCP_TLS_CERT`, `MCP_TLS_KEY` | none | the author's own certificate and private key as PEM files (PKCS#8, not encrypted); both or neither |
| `MCP_PLAIN_HTTP` | `false` | `true`: no TLS, for a server inside the Docker network of the platform (the administrator must also allow `http` for it at the gateway) |
| `MCP_STATE_DIR` | `/var/lib/mcp/state` | where the self-signed certificate (`tls/server.crt`, `tls/server.key`) and the cursor key (`paging-cursor.key`) are kept between starts |
| `MCP_REDIS_HOST`, `_PORT`, `_USER`, `_PASSWORD` | none | the one-time `jti` store is Redis only when the host is set |
| `MCP_PAGING_CURSOR_KEY` | none | the key of paging cursors, Base64 of at least 32 bytes |

**TLS of the server port.** With none of the first four rows set, the starter generates a self-signed certificate (EC P-256, valid
ten years, a leaf for `serverAuth`, names `localhost` and the host name) the first time, writes it (`server.key` mode 0600) and reuses it at every
start, so the fingerprint the operator approved stays the same. The state directory must therefore be a volume. Whatever the source of
the certificate, the start logs its fingerprint in the format of the contracts, so the author can compare it with what the portal shows when the connection is
approved:

```
INFO ... event=tls_certificate source=generated fingerprint=sha256:9f2c...e1 detail="self-signed certificate in the state directory ...; the portal shows this fingerprint when the connection is approved: compare them"
```

`source` is `generated`, `pem` or `keystore`; `fingerprint` is `sha256:` and 64 lower-case hex digits of the SHA-256 of the DER encoding. A
generated certificate that has expired is replaced at the next start (a new fingerprint to approve). The gateway asks for no client certificate and the
server does not ask for one: `server.ssl.client-auth` is refused. An application that sets `server.ssl.bundle` or `server.ssl.key-store` itself keeps
its own configuration, and the `MCP_TLS_*` variables are not read.

**Several instances behind a balancer** need both Redis (`MCP_REDIS_HOST`, otherwise a token could be used once on each instance) **and** an explicit
`MCP_PAGING_CURSOR_KEY` (otherwise each instance generates a key of its own and refuses the cursors of the others). Each instance also has its
own state directory and so its own self-signed certificate; give them the same certificate (`MCP_TLS_CERT`, `MCP_TLS_KEY`) so that the gateway
sees one.

The server does not start when:
- `server-id`, `jwks-uri` or `connect-url` is missing, or `clock-skew`/`max-lifetime` exceed the C2 limits;
- `server-id` is not `mcp-<system>` with a `SystemId` of the contracts (lower case letters and digits, 2 to 31 characters; the pattern is
  read from `common.schema.json` in the contracts jar). The systems themselves are not a list: a new system needs no change here;
- `internal-jwt.header` is not `Authorization` or an unreserved `X-` name, or `internal-jwt.intermediary` is incomplete (`issuer`, `jwks-uri` and `audience`
  go together), its `jwks-uri` is not https outside the `dev` profile, or it is set while `header` is `Authorization`;
- `unauthenticated-paths` contains anything other than `/actuator/health`, `/actuator/health/liveness`,
  `/actuator/health/readiness`; the MCP protocol is anything other than `STREAMABLE`;
- `manifest.version` (SemVer) is missing, `manifest.internal-url` is set and is not an http(s) URL, or
  `manifest.accepted-credential-types` is missing with `credential-required`;
  `accepted-credential-types` is empty (also without `credential-required`) or mixes `service-account` with user types (CC-168);
- outside `dev` the port has no TLS (an own certificate, or none given so that one is generated) and `MCP_PLAIN_HTTP` is not `true`, or
  `server.ssl.client-auth` is `need` or `want`;
- `replay-store: redis` without `MCP_REDIS_HOST`;
- the policies in the jar (`src/main/resources/mcp/policies/`) are missing or are not valid (see "Policies of the server"): the message
  lists every reason, the same ones the gateway would give at registration;
- the server manifest fails `server-manifest.schema.json` or the mcp-manifest rules (outside `dev`, where it is a warning
  `event=manifest_rejected_by_rules`): for example a tool without `@ToolTitle`, a schema without a limit, `confirmation_code` among
  the arguments;
- leftover settings that were removed: `guard.*`, `pat-header-prefix` (2.x), `policy.*` of the signed bundles (3.x; the policies are in the jar
  and the data is pushed by the gateway) and, since 4.0.0, `policy-data.*`, `mtls.*` and `internal-jwt.jwks-ssl-bundle` (CC-249);
- in the `dev` profile, `server.address` is not a loopback address (`127.0.0.1`, `::1`, `localhost`); the starter sets `127.0.0.1`
  by default in `dev`, so the refusal concerns an explicit override (for example `SERVER_ADDRESS=0.0.0.0`). A server in a container
  that the gateway connects to therefore cannot run in the `dev` profile. The same for a separate management server: with
  `management.server.port` different from `server.port`, `dev` requires a loopback `management.server.address`;
- the `dev` profile (the only active one) is used in a deployment environment: Spring Boot detects a cloud platform (Kubernetes,
  Cloud Foundry and so on; `spring.main.cloud-platform=none` is not a platform), `KUBERNETES_SERVICE_HOST` and
  `KUBERNETES_SERVICE_PORT` are set, `INVOCATION_ID` is set (a systemd unit), or the process runs in a container (`/.dockerenv`,
  `/run/.containerenv`, the variable `container`, a cgroup path with `docker`, `kubepods`, `libpod`, `crio`, `containerd`). `dev`
  removes TLS and Redis from the server, so `SPRING_PROFILES_ACTIVE=dev` in an `.env` file, a compose template, an image or a
  systemd unit stops startup (before the socket is opened) instead of silently leaving a server protected by the JWT alone. Run
  `dev` from a terminal on a developer workstation. A VS Code devcontainer, Codespaces, Toolbox and Distrobox are containers too:
  the refusal names them and gives three ways out (run the server outside the container; run it from a test, because the test
  context is not checked; or use a profile other than `dev` with TLS configured as in a deployment). The starter
  does not allow `dev` in a container on the strength of developer environment markers (`REMOTE_CONTAINERS`, `CODESPACES`): that is
  a threat model decision not yet taken. This is a net for copied configuration, not a security boundary: whoever controls the
  process environment can hide the signals (an empty `SPRING_MAIN_CLOUD_PLATFORM`, a file in another layout); process variables
  (`INVOCATION_ID`, `KUBERNETES_*`) are also read directly, so `-DINVOCATION_ID=` does not mask them. A context built by Spring
  TestContext (`@SpringBootTest`, slices) is not a deployment: server tests with `TestGateway` run in `dev` in CI on Kubernetes and
  under a systemd runner. A test context is recognized by test framework frames on the stack of the thread that builds it (a class
  from the package `org.springframework.test.context` or `org.springframework.boot.test.context` loaded from the `spring-test` or
  `spring-boot-test` jar), not by a property that could be set in a deployment. This is a net, not a boundary: a custom class in
  those packages in the server's jar does not count as a test framework, but server code that deliberately forges the jar or the
  stack is outside the threat model (whoever controls the server code controls its configuration too). The test of the address rule
  in `dev` does not start the application through `SpringApplicationBuilder` (on a CI host the "deployment" refusal comes first); see
  "Server tests without the gateway";
- `spring.autoconfigure.exclude` (also `SPRING_AUTOCONFIGURE_EXCLUDE`) names a class from the package `pl.aiwcorpo.mcp.platform.`,
  or an `exclude` on `@SpringBootApplication` removes `platformConfigurationGuard`, `internalJwtVerifier`, `internalJwtFilter`,
  `toolCallbackAuditPostProcessor` or `platformMcpServerCustomizer` (the platform's MCP server auto-configuration), in every
  profile including `dev` (the guard ties the `dev` relaxations to the loopback address), outside a test context. A server test
  context is checked by `DevProfileGuardAssertions.assertServerIsGuarded(context)` (see "Server tests without the gateway");
- the `dev` profile is active together with another profile (also through a profile group). The relaxations work only when `dev` is
  the **only active** profile; `spring.profiles.default=dev` does not count;
- outside such a `dev` profile: `dev-pat` or `allow-test-keys` is on; `jwks-uri` is
  not an absolute `https` URL; `management.server.port` is set and differs from
  `server.port` (a separate management server does not pass through the JWT filter).

The starter's default values (lowest priority): `management.health.redis.enabled=false` (the Redis health check uses `INFO`, which
the user `mcp-<system>` may not run), `spring.data.redis.timeout=2s` (a hung Redis quickly gives 503), the
MCP transport as in "First server", `spring.ai.mcp.server.annotation-scanner.enabled=false`, and the properties behind the variables of the table above.

**The `devstack` profile (a shared development stack in containers).** `dev` is forbidden in a container, while the dev stack
runs servers in containers with `test-*` signing keys. The `devstack` profile is for it: it keeps **everything** from
production (TLS, https, no `dev-pat`) except that it
accepts `test-*` keys and the published test keys (`internal-jwt.allow-test-keys`). It needs two
consents at once, so that a copied configuration does not reach production: the property
`aiwcorpo.mcp.platform.devstack.acknowledged=true` **and** the environment variable `MCP_DEVSTACK_ACKNOWLEDGED=true` (both in the
development stack's configuration, not in the server image). The variable is read only from the process environment: a property of
that name from `application.yml`, the command line or `SPRING_APPLICATION_JSON` is not enough. The configuration guard runs before
the keys are fetched and the policy engine exists (an explicit call at the start of `policyEngine`, `gatewayKeys`,
`jtiReplayStore` and `internalJwtVerifier`, also with `spring.main.lazy-initialization=true`); a server's own `GatewayKeys` and
`JtiReplayStore` are created before `internalJwtVerifier` but after the guard, as long as they do no I/O in the constructor. The
starter version in a server comes from the property `mcp-platform.version` (the template) or the `<version>` of the
`mcp-platform-bom` import. It must be the only active profile. Every start logs `WARN
event=devstack_profile`, the metric `mcp_server_devstack_active` is 1, and the C6 manifest gets `"environment": "dev"` (CC-138; a
gateway in production mode rejects such a manifest: `422 manifest_rejected`, reason `environment_mismatch`; the field does not
enter `definitionHash` and is absent in other profiles, which means production). `test-*` keys under a profile other than `dev` and
`devstack` are rejected as before, so a production key cannot be named `test-...`. **`dev-` keys (CC-137)** (the `kid` of the JWT
verifier, which the development stack generates locally) pass only in dev mode, that
is with the `devstack` profile (with both consents) **and** `allow-test-keys=true`; `allow-test-keys` alone (server unit tests, the
`dev` profile) accepts `test-*` keys but rejects `dev-` with the reason `test_key_not_allowed` (JWT: 401).

**The `dev-pat` mode** (only when `dev` is the only active profile): besides `X-MCP-Credential`, the server accepts a developer
token in `X-PAT-<system>` (for example `X-PAT-Jira`) as a `Bearer` of type `user-secret`. The internal JWT is still required.

## Tracing

Off by default, and a server needs no change to get it. Set `MCP_OTLP_ENDPOINT` to the OTLP/HTTP traces URL of your collector, with the
path, for example `http://collector:4318/v1/traces`, and restart. Spans are exported under the server's `spring.application.name`.

- A W3C `traceparent` (and `tracestate`) on a request, which the gateway sends with every call, is continued: the span of the request is a
  child of the gateway's span, so one trace runs from the client through the gateway to the tool. A request without the header starts a
  trace. Baggage is not read. The header is not part of the internal JWT checks and changes no decision.
- Of the traces that start at the server 10 % are sampled (`MANAGEMENT_TRACING_SAMPLING_PROBABILITY`, 0.0 to 1.0); a trace the gateway
  marked as sampled is kept. Spring Boot propagates the trace context only while span export is on, so
  `MANAGEMENT_TRACING_EXPORT_ENABLED=false` also stops it. `MANAGEMENT_OPENTELEMETRY_ENABLED=false` (the SDK and exporter) or
  `MANAGEMENT_TRACING_EXPORT_ENABLED=false` (the spans) switches tracing off even when `MCP_OTLP_ENDPOINT` is set; so do
  `management.opentelemetry.enabled: false` and `management.tracing.export.enabled: false` in the server's own `application.yml`.
  `management.tracing.enabled` has no effect in Spring Boot 4. Other exporter settings
  (headers, TLS bundle, timeouts, gRPC) are the Spring Boot properties under `management.opentelemetry.tracing.export.otlp.*`.
- Log lines carry the trace id and span id of the request they belong to.
- The server sends no `traceparent` to the backend system it calls. If you add it in your own client, build the client from Boot's
  `RestClient.Builder` so the call becomes a span; the starter drops the `http.url` attribute (the full URL with its query string, which can
  hold tool arguments) from every span, and the span keeps the method, host and URI template only. The `uri` tag is cut at the query and the
  user info of a template (`/items?q={q}` becomes `/items`); when the URL was built by concatenation and passed to `uri(String)`, the string
  is no template, and a literal query or user info in it turns the tag into `unknown`. On a call to another system the tag is kept only if
  it contains a template variable (`/issue/{key}`); a concatenated path such as `/issue/PROJ-1` also becomes `unknown`.

Recorded on the span of a request, and nothing else: HTTP method, route template or path (`/mcp`, `/.well-known/mcp-manifest`), status,
outcome and the exception class. No token, header, request or response body, tool name, tool argument or result is recorded. The
starter adds no span of its own for a tool call, and its audit events stay the record of tool calls. Redis and scheduled-task spans are
switched off. A span of a failed request or backend call carries the exception class only (and the HTTP status): the message and stack
trace, which can hold a backend response body or a URL, are removed before export, as are the status description and any attribute that
holds a URL (`http.url`, `url.full`, `http.target`, `url.query`).

The starter brings `spring-boot-starter-opentelemetry` (without its OTLP metrics registry): the OpenTelemetry SDK, the OTLP exporter and its HTTP
client end up in every server's jar. Metrics stay on Prometheus.

## First server

The starter sets the MCP transport (lowest priority, the server may override it): `spring.ai.mcp.server.protocol=STREAMABLE`,
`spring.ai.mcp.server.type=SYNC`, `spring.ai.mcp.server.streamable-http.mcp-endpoint=/mcp`. The server name comes from
`spring.ai.mcp.server.name`.

A minimal server is these files in one Maven module (`mcp-jira/`), built with an installed Maven 3.9+ (`mvn`) or the project
wrapper (`./mvnw`). Java 25 is required to build and run; the `java` on PATH may be older, so the commands below use
`$JAVA_HOME/bin/java` (`JAVA_HOME` points at a JDK 25).

`pom.xml`: the parent is `spring-boot-starter-parent` 4.1.0, `java.version` is 25, the `dependencyManagement` and dependencies are
those from "Using the artifacts", `<finalName>mcp-jira</finalName>` sets the jar name, and `spring-boot-maven-plugin` makes it an
executable jar. `mcp-server-template` has the complete file.

`src/main/resources/application.yml`: the configuration from "Configuration" above. To run in `dev`, `server-id`,
`internal-jwt.jwks-uri`, `credential.connect-url` and `manifest.*` (version, credential types) are
enough; the rest has defaults or is removed in `dev`. The policies themselves are files in the jar (`mcp/policies/`, see "Policies of the
server"); the scope mapping and the allowed clients are pushed by the gateway (in tests `TestGateway` does it, and `LocalGateway` for a server run alone).

`src/main/resources/mcp/policies/`: the server's own Cedar policies and resource types, four files for the smallest server. They are
described in "Policies of the server"; the starter refuses to start without them. The Jira fragment of the contracts is a complete
example: `cedar/examples/systems/jira/` in `mcp-contracts` (`schema.cedarschema`, `resource-types.json`, `read.cedar`, `update.cedar`,
`forbid-restricted.cedar`).

`src/main/java/jira/JiraServer.java`. Tools are registered with a `ToolCallbackProvider` bean; a bean with `@Tool` methods alone is
not enough (Spring AI then answers `Unknown tool`):

```java
package jira;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import pl.aiwcorpo.mcp.platform.guard.RiskLevel;
import pl.aiwcorpo.mcp.platform.guard.ToolRisk;
import pl.aiwcorpo.mcp.platform.guard.ToolTitle;
import pl.aiwcorpo.mcp.platform.input.ArgumentLimits;
import pl.aiwcorpo.mcp.platform.input.SchemaLimitedToolCallbacks;
import pl.aiwcorpo.mcp.platform.resource.ResultWithoutResources;
import pl.aiwcorpo.mcp.platform.security.CredentialContext;

@SpringBootApplication
public class JiraServer {

    public static void main(String[] args) {
        SpringApplication.run(JiraServer.class, args);
    }

    @Bean
    ToolCallbackProvider jiraTools() {
        return SchemaLimitedToolCallbacks.of(new JiraTools());
    }

    public static class JiraTools {

        @Tool(name = "get_issue", description = "Returns an issue by key.")
        @ToolRisk(RiskLevel.READ_ONLY)
        @ToolTitle("Get issue")
        @ResultWithoutResources     // the result is plain text; see "Results: ResultFilter"
        public String getIssue(@ArgumentLimits(maxLength = 16, resourceType = "Jira::Issue") String issueKey) {
            // A real adapter calls Jira with: .headers(CredentialContext.require("jira")::applyTo)
            return issueKey + " read with a " + CredentialContext.require("jira").scheme().wireName() + " credential";
        }
    }
}
```

`mvn package` produces `target/mcp-jira.jar` (the name comes from `finalName`; without it the jar would be
`mcp-jira-0.1.0-SNAPSHOT.jar`). Starting and checking it: next section.

## Running locally

A server with the configuration from "Configuration" starts on a developer
workstation without a certificate or Redis if `dev` is the **only** active profile. In that profile the starter sets, above
the server's `application*.yml` (the command line, system properties and environment variables still win):

| Property | Value in `dev` | Why |
| --- | --- | --- |
| `server.address` | `127.0.0.1` (default; a non-loopback address stops startup) | the `dev` relaxations do not leave the machine |
| `server.ssl.enabled` | `false` | no certificate is generated and none is needed: the port speaks plain http on loopback |
| `aiwcorpo.mcp.platform.internal-jwt.replay-store` | `memory` | no Redis, whatever `MCP_REDIS_HOST` says |

In `dev` a request whose `Host` is not `127.0.0.1`, `localhost` or `[::1]`, or whose `Origin` is present and not one of them, gets
`403` before the JWT check: a token signed with a published test key does not say who sent it, and the rule keeps other local
accounts and web pages (DNS rebinding) out, as `LocalGateway` does on its port.

`internal-jwt.allow-test-keys` is not forced: set `true` in the server's `application-dev.yml` when the local gateway
(the dev stack or `TestGateway`) signs with test keys. `jwks-uri` stays required but is not fetched until a request with a JWT
arrives.

Start (the starter's dependencies must be in `~/.m2`: `./mvnw install` in the starter repository, or a released version):

```bash
export JAVA_HOME=/path/to/jdk-25   # any JDK 25
mvn spring-boot:run -Dspring-boot.run.profiles=dev -Dspring-boot.run.arguments=--server.port=18600
# or after mvn package (a jar with finalName `mcp-jira`; Java 25, not the `java` on PATH if it is older):
$JAVA_HOME/bin/java -jar target/mcp-jira.jar --spring.profiles.active=dev --server.port=18600
```

In a devcontainer, Codespaces, Toolbox or Distrobox (a developer container) `dev` will not start: the starter sees the container and
refuses (the same check protects an image with `SPRING_PROFILES_ACTIVE=dev`). Run the server outside the container, from a test (a
`@SpringBootTest` with `TestGateway` is not checked), or in a profile other than `dev` with TLS configured as in a
deployment (section "Configuration"). Whether to allow `dev` in a developer container is undecided.

Check:

```bash
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18600/actuator/health      # 200
curl -s -i -X POST http://127.0.0.1:18600/mcp -H 'Content-Type: application/json' \
     -H 'Accept: application/json, text/event-stream' \
     -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' | head -1                   # HTTP/1.1 401
```

`/actuator/health` comes from the starter's dependencies (`spring-boot-starter-actuator`). A `POST /mcp` without an internal JWT gives
401 with `WWW-Authenticate: Bearer` and an `authentication` audit event, never an anonymous answer. Calling a tool needs the
gateway's JWT (headers as in the test in "Server tests without the gateway").

### One server with your own token: `LocalGateway`

To call a server's tools against a real system without the platform, run the local gateway of `mcp-platform-test` in front of
it. It serves the test JWKS, pushes the policy data (scope mapping, allowed clients and the approval of the hash of the server's policies from
`--policies-dir`, default `src/main/resources/mcp/policies`) to the server at the origin of `--upstream` like the gateway does (at once and every
3 seconds, so a server started later or restarted gets it, and a call the server answers `409 policy_data_stale` is repeated once after a push), and forwards `/mcp` with an internal
JWT (purpose `call`) for a local user and your `Authorization` header as the backend credential (C3).

```bash
# in this repository: ./mvnw -DskipTests package gives mcp-platform-test/target/mcp-platform-test-<version>-local-gateway.jar
java -jar mcp-platform-test-<version>-local-gateway.jar --server mcp-jira      # writes local-gateway.env
set -a; . ./local-gateway.env; set +a
MCP_JIRA_URL=https://jira.example.internal java -jar mcp-jira.jar               # dev profile, 127.0.0.1:8080
```

The MCP client (MCP Inspector, Claude Code, curl) connects to `http://127.0.0.1:18500/mcp` with
`Authorization: Bearer <your PAT>`; for a Basic credential send `Authorization: Basic <base64>`. The local user has the groups
`mcp-<system>-read`, `-write` and `-destructive` (`--groups` changes them), and the credential type is `user-secret` (`--credential-type`
changes it). The policy data it serves has the example scope mapping of the contracts and the clients `claude-code`, `claude-ai` and
`local-gateway`; `--scope-mapping <file>` gives your own mapping (`[{"group": "...", "scopes": ["<Type>/<id>"]}]`, the groups of
`--groups` need entries in it to be granted scopes) and `--allowed-clients A,B` the clients. A wrong argument prints all options.

What it does not do: no login, no tool approval, no confirmation code for `DESTRUCTIVE` tools, no audit outside the server's log.
A call reaches the system with every right of the token you send. Everything is signed with the published test keys, which only
the `dev` profile accepts, and `dev` refuses to start in a container or under systemd, so this setup cannot leak into an
installation.

Run it only on a machine where you are the only user. The local gateway sends your `Authorization` value as `X-MCP-Credential`
over plain HTTP to whatever process listens on the `--upstream` port (default `127.0.0.1:8080`) and does not check that the process
is your server, also before your server has started and after it has stopped. On a host with other accounts (a shared build or jump
host, a multi-user workstation, a CI runner) one of them can hold that port and receive your token. Such hosts are not supported.

Outside `dev`, configuration errors appear one after another, because Spring checks them in different phases: first the HTTP server
starts (a certificate or key that cannot be read), then `PlatformConfigurationGuard` (all violations at once in one message), and
last the tools (a missing argument limit, `@ToolRisk`). A fixed TLS error can therefore expose the next one from a later phase (a
missing argument limit is reported only after the TLS error is gone, because the HTTP server starts before the tool beans are
created). In `dev` the first phase is off, and a missing argument limit is the warning `event=tool_schema_open` instead of an error.

## Tool arguments: schema, limits, validation

Spring AI generates only types and descriptions from `@Tool`; it does not write `maxLength`, `pattern` or ranges into
`inputSchema`. The starter has one API for this (it replaces the private versions in the template and in servers):

- `@ArgumentLimits` on a parameter and on a record component: `maxLength` (mandatory for text), `minLength`, `pattern`,
  `contractPattern`, `resourceType`, `minimum` and `maximum` (both mandatory for numbers), `maxItems` (mandatory for a list and an array;
  the other limits then describe the elements), `minItems`. `resourceType = "Jira::Issue"` takes the `idPattern` of that type from the
  server's `resource-types.json` (and `maxLength` 1024, the longest id the platform matches, when none is given), so the schema of the
  tool and the check of the platform cannot differ and a server does not retype identifier patterns. `contractPattern` takes a
  definition of `common.schema.json` of the contracts jar (`ToolName`, `GroupName`, ...); the per-system definitions of 6.x are gone.
  A `pattern` always has `^` and `$`, and no `|` outside a group (`^(?:a|b)$`).
- A filter is a record: limits on its components, an optional field with `@Nullable` (Spring AI then does not emit `required`); the
  object is closed (`additionalProperties: false`). A list of records: `maxItems` on the parameter, limits on the components. A
  `Map`, an object that is not a record and a list of lists cannot be bounded and stop startup.
- `SchemaLimitedToolCallbacks.of(toolObject...)` instead of `MethodToolCallbackProvider`: it builds the same `MethodToolCallback`
  and adds limits at every level and `additionalProperties: false`. A missing limit at any level, limits of the wrong type, an
  unknown `contractPattern` or a `resourceType` that is not declared stop startup.

**Validation is in the starter.** MCP SDK 2.0.x validates arguments before the audit wrapper and answers with its own text (`Tool
(x) input validation failed`), without C10 and without a C8 event. The starter turns SDK validation off
(`validateToolInputs(false)`) and checks the arguments itself against the tool's `inputSchema` in `AuditingToolCallback` (the
`json-schema-validator` library, JSON Schema 2020-12: types, `required`, `additionalProperties`, `pattern`,
`minLength`/`maxLength`, `minimum`/`maximum`, `enum`). The order in `AuditingToolCallback` is: binding to the gateway call (missing
-> `unauthenticated`; the schema is not probed without authentication), validation, interceptors, the tool. A violation is
`invalid_argument` (C10) with a message such as `Invalid arguments: issueKey does not match the required format ^...$; limit is
above the maximum 100.` plus a C8 event (`outcome=error`, `errorCode=invalid_argument`). The message is built from the schema: it
contains neither the argument value nor argument names outside the schema (`unknown arguments are not allowed`). `pattern` is
executed as ECMA 262 defines it: `$` means the end of input (`"ABC-1\n"` does not match `^[A-Z]+-[0-9]+$`). The text of every
string in the arguments (also nested ones, by the rule of its own schema node) goes through `TextHygiene`: control characters (C0,
DEL, C1), U+2028/U+2029, unpaired surrogates and noncharacters, bidi override and isolate, zero-width characters, U+2060..U+2064,
BOM, tag characters and any other `\p{Cf}` except U+200C..U+200F are `invalid_argument`; `\t`, `\n`, `\r` are allowed in free text,
and in a value with a `pattern` (a key, a path) they are rejected together with every `\p{Cf}` formatting character. Object keys
(field names of a map or object) go through the same hygiene as values with a `pattern`. A tool should still check what it relies
on with the same constants.

**Fail-closed.** Outside `dev`, startup stops for a tool without an `inputSchema`, with a schema without `type: object` and
`additionalProperties: false`, or with a level without a limit at any depth (`InputSchemaBounds`): an open object, text without
`maxLength`, a list without `maxItems` or `items`, a number without `minimum` and `maximum`, a value without a type, a `pattern`
without anchors. In the `dev` profile (the only active one) there is a warning `event=tool_schema_open` and what the schema says is
enforced. The policy cannot be turned off with a bean or a custom wrapper: `ToolInputPolicy` (an enum), `AuditingToolCallback` and
`ToolCallbackAuditPostProcessor` (`final` classes with package-private constructors) cannot be built in a server;
`ToolCallbackAuditPostProcessor`, `RegisteredToolsCheck`, `ToolHintsPostProcessor` and `ToolInputPolicy` are not extension points,
and a bean of these types (or a replaced bean definition with a platform name) stops startup outside `dev`.
`PlatformConfigurationGuard`, `InternalJwtVerifier` and `InternalJwtFilter` stop startup when the server defines its own bean, in
every profile. The extension points (`@ConditionalOnMissingBean`) are `GatewayKeys`, `JtiReplayStore`, `AuditLogger`,
`ToolRiskRegistry`, `McpErrorMapper`. Custom behaviour around tools goes through `ToolCallInterceptor`. The server writes the
`pattern` values, so avoid expressions with exponential matching time.

**System content.** A tool result with text from a system (a description, a comment, a title, a log line) contains
`pl.aiwcorpo.mcp.platform.text.UntrustedText` (`UntrustedText.plain(raw, maxLength)` or `markdown(...)`). It cuts to the limit at a
word boundary, so the cut does not create a token at the end that the filter did not see (`hello @allison` cut to 10 characters is
`hello`, `truncated=true`; in a long string without spaces the trailing run of letters, digits, `-`, `.` and joining characters
drops off, so `(((...(@allison` leaves `(((...(@` and `/@all-hands` leaves `/@`; if more than 64 units would drop off, or there is
no delimiter before the end, the cut stays at the limit (a CJK sentence after a single bracket does not vanish; one long word gives
a prefix with `truncated=true`, not an empty text; a negative limit in `cut` is an `IllegalArgumentException`)). The constructor
normalizes the text with `TextHygiene.normalize`, and a removed run of invisible characters is replaced by one space so as not to
glue tokens. A server that strips syntax from text (images, links, macros, mentions) first converts the format to text (including
decoding entities such as `&#8203;`), normalizes **before** that filter, cuts with `UntrustedText.cut(text, limit)` **before** the
filter (a cut can remove the closing delimiter of a code block, and only a filter after the cut sees what the client will get) and
builds the value with `plainCut(text, truncated)` or `markdownCut(...)`; the factory `plain|markdown(raw, limit)` cuts by itself.
The factory logs WARN `event=untrusted_text_not_normalized` (not for `null` and not for a change of line endings alone) when the
text still changed after the filter. A tool result larger than `aiwcorpo.mcp.platform.tools.max-result-size` (1MB by default, UTF-8
bytes) is `internal_error`; a tool that returns lists pages them. The result must be a record; the starter then publishes an
`outputSchema` with the contracts' `UntrustedText` definition (it enters `definitionHash`) and returns the result also as
`structuredContent`. Extra fields of the system go next to `UntrustedText` in the result record.

**The nullability rule of a result.** The result schema follows the record type: a component without `@Nullable` (from any library)
is `required` and does not accept `null`, a component with `@Nullable` accepts `null`. A field that the system can leave empty
(`assignee`, `dueDate`, `resolution`) must therefore have `@Nullable`; field names are component names (Jackson annotations
`@JsonProperty`, `@JsonIgnore` are not reflected in the schema). The tool wrapper checks the result against the schema **before**
the audit write: a mismatch is the C10 `internal_error`, a C8 event with `outcome=error` and an ERROR line with the field path
(`/assignee (type)`), without values. The SDK message (`output validation failed`) does not reach the client.

**Audit of rejections.** A rejected request (a missing or bad JWT, a token of the wrong purpose, an unavailable JWKS or jti store) leaves in the C8
audit an `authentication` event (`outcome=denied`, `reason` = the rejection code) with only the fields allowed in the contracts
(CC-071, CC-120), without `sub`, `client`, `tool` from an unverified token. The reasons are the codes from the JWT vectors (`wrong_purpose`
included; with the intermediary check also `intermediary_token_missing` and `intermediary_token_invalid`) and, with `errorCode: upstream_unavailable` (a 503 response),
`jwks_unavailable` and `replay_store_unavailable` (the `jti` store, Redis or the bounded memory when it is full). For requests refused without any key (`missing_token`: a
missing or empty header; `malformed`: a foreign scheme, not three segments, a JWT header that is not an object; `alg_not_allowed` and
`unknown_kid` from the unverified header; `bad_signature`, which needs only a `kid` of the public JWKS), the process
writes events (and a log line) separately for each of these reasons, at most
`aiwcorpo.mcp.platform.internal-jwt.missing-token-events-per-second` per second (default 20, minimum 1; the gateway has the same
budget for `missing_token` alone); the excess reaches neither the audit nor the log, only the counter
`mcp_audit_authentication_suppressed_total{component="server",reason}` (a name shared with the broker and the gateway, CC-143), and
the request gets 401 as always. A request rejected with `400` (the body is not a single JSON object) or `413` (too large) before
token verification is not an `authentication` event (CC-152). Other reasons are not limited, including a token with `crit` or a
`typ` other than `JWT` in the header after `kid` resolution (reported as `alg_not_allowed`, but outside its budget).

The gateway removes `confirmation_code` from the arguments before calling the server (C11), so the server schema does not declare it.

## MCP server customizer

Spring AI accepts one `McpSyncServerCustomizer` and, when one exists, skips its own `immediateExecution(true)` (the tool on the
request thread, where `CallerContext` and `CredentialContext` live). The starter therefore supplies that one customizer
(`PlatformMcpServerCustomizer`, `@Primary`), which:

1. calls the server's customizers (every other `McpSyncServerCustomizer` bean, in `@Order`),
2. at the end enforces the platform settings: `immediateExecution(true)` and `validateToolInputs(false)`; a server customizer cannot
   undo them.

A server adds its settings with an ordinary `McpSyncServerCustomizer` bean **without `@Primary`**. A customizer with `@Primary` stops
startup (`ForeignPrimaryCustomizerCheck`, on bean definitions, with a message saying what to do).

## Policies of the server

A server decides on the **resources** of its own system with Cedar policies that live in its repository, next to its code. The gateway
decides `call` on a tool with the generic platform policies of the contracts and the overrides an administrator set; it never sees the
policies of a server as decisions, only as part of the manifest the administrator approves. The server evaluates them with the same
entity builder (`mcp-cedar-entities`) and the same contract vectors as the gateway. No list of systems, servers or resource types is
built in: everything the platform knows about a resource type comes from the server's own files and from the gateway's data.

### Where the policies go

`src/main/resources/mcp/policies/` of the server:

| File | What it is |
| --- | --- |
| `schema.cedarschema` | exactly one Cedar namespace, the server's own (`Jira`, `Notes`, ...): its entity types, and the actions `read`, `update`, `delete`, `admin` that apply to them. Every entity type has `scopes: Set<ResourceScope>`. The types of the base schema (`User`, `ResourceScope`, `RequestContext`) are written without qualification. |
| `*.cedar` | the resource policies. Each policy has an `@id`, unique in the server; actions are `<Namespace>::Action::"read"` and so on. A policy that mentions `Action::"call"` or `Tool` is refused: those belong to the gateway. |
| `resource-types.json` | the `resourceTypes` of the manifest: one declaration per entity type of the schema (the `type`, the `attributes` the resolver fills, `parent` and `parentAttribute`, `idPattern`, optional `scopePattern`, `earlyScopeCheck` and `classification`). |

The files of the contracts' examples (`cedar/examples/systems/jira/`) and the neutral `Notes` fixture
(`test-vectors/fixtures/notes/`) show the shape. The declarations are data that replaces every per-system table of the entity builder:
`idPattern` is what a tool argument and a resolved id must match (`invalid_argument` and `internal_error`; ids longer than 1024 are invalid
before any matching, and a pattern must stay in the linear-time grammar of the contracts: no lookaround, no back references, no nested quantifiers), `scopePattern` makes a type
grantable in the scope mapping, `earlyScopeCheck` lets the gateway check an argument against the user's scopes before the call (only
for types whose scope is the exact id), and `classification` names the attribute the builder normalizes (`restricted` is the canonical
value that policies compare with) and whether it is required.

The files must come from the application's own code: the classpath root of its `@SpringBootApplication` class (`BOOT-INF/classes` of a fat
jar, `target/classes` in a test). Files in any other place, a module jar of the application or a library included, stop the start, and so does
a second place that holds any. `PolicyDecisions.fromResources()` requires a directory of the classpath (the module under test), not a jar. The starter loads and validates them when the server starts, with `PolicyFragments.validateFragment` of the contracts, the check
the gateway repeats at registration: the fragment composes with the base schema and validates in strict mode, declares nothing outside
its namespace, every type has `scopes`, the policies validate against the composed schema (a `forbid` that can never match is an
error), and the entity types are exactly the declared types with the declared attributes and parents. A server whose files fail does not
start, and the message lists every reason. The same file set is in the manifest (`resourceTypes`, `policies` with the namespace, the schema
and the files in file name order, and `policiesHash` over `{policies, resourceTypes}`): a changed policy or declaration puts the deployed
server in `pending_approval` until an administrator approves it. An adapter (`receiver-mode: adapter`) has none of this.

### Scopes and the data of the gateway

Policies grant access through scopes. The administrator maps groups to scopes in the gateway (`mcp-jira-proj-ABC` ->
`Jira::Project/ABC`); the server never derives a group name. The resolver gives each resource its `scopes` (the scope ids of the resource
and of every container it lies in: `ResolvedResource.withScopes`) and a policy tests `principal in resource.scopes`. A
`Scopes.pathPrefixes("team-a/sub")` and `Scopes.dashPrefixes("logs-team-a")` of `mcp-cedar-entities` give the two derivations that several
systems need (every path prefix, every name prefix before a dash).

The gateway pushes the policy data to the server (`POST /.well-known/mcp-policy-data`, C14); the server fetches nothing. `PolicyEngine` holds
what was pushed. The document is the `revision` (a counter), the `approvedPoliciesHash`, the scope mapping (already limited to the namespace of
the server), the allowed AI clients (`azp`) and the emergency overrides that target this server or all servers. The starter makes one snapshot
from it and from the server's policies and swaps it atomically. The policies evaluated are, merged by `PolicyFragments.merge` (a duplicate policy
id is an error, never a merge): the generated platform policies for the declared types (`PlatformServerPolicies`: a `forbid` for restricted
data through the classification attribute of the type and of its parents, and one for the service account outside the user's scopes), the
server's own fragment and the overrides. A server therefore does not write the restricted rule itself, and cannot leave it out.

The push needs a service token of the purpose `policy-data`. The answer is `200 {"revision", "accepted", "gate"}`: `revision` is what the server
holds afterwards, `accepted` says whether the pushed data replaced what it held (only a strictly higher revision does; an equal or lower one is
`accepted: false` with the revision kept), and `gate` is what the server now does with `tools/call`. Data that makes the gate refuse is still taken
(and `gate` names the reason), so that the administrator sees why the server refuses; a body that is not the document of C14 is `400
{"error":"invalid_request"}` (`413` above `max-request-body`) and changes nothing. A server that is restarted holds nothing until the next push.

A call is evaluated only when the gate of the contracts (`PolicyDataGate.decide(ownHash, held, prv)`, `mcp-manifest`) lets it through. The first
two refusals are `409 policy_data_stale`, answered by `PolicyDataStaleFilter` before anything else is done with the request and ahead of every other
refusal; the gateway then pushes and repeats the call once. The others are `upstream_unavailable`, final, and the audit event has the reason of the gate:

| Reason | When |
| --- | --- |
| `policy_data_stale` | no data is held, or the token's `prv` is newer than the revision held. The answer is `409 {"error":"policy_data_stale","heldRevision":N or null,"requiredRevision":M}` (`M` is `prv`); nothing is fetched |
| `policies_not_approved` | the data has no `approvedPoliciesHash`: an administrator has not approved the policies of this server |
| `policies_differ` | the approved hash is not the `policiesHash` of this server's own policies and `resourceTypes` (the jar was deployed before the new policies were approved) |
| `overrides_invalid` | an override does not validate against the composed schema of the server (`validateOverride`, target `SERVER`) or the policies cannot be merged: a forbid that cannot be applied must not be dropped, so every call is refused |

- The AI client of a call must be in `allowedClients`; this is checked in code, before any policy, and a client that is not allowed gets
  `access_denied`. An empty list allows no one.
- The `revision` is a counter that only grows. The server never takes data whose revision is not higher than the one it holds (the log has
  `event=policy_data_not_newer`, the counter `mcp_server_policy_data_rejected_total{reason="older"}` counts an older one and `reason="same"` an equal one). A `prv` of `0` (a
  gateway without data) forces nothing.
- Overrides have ids `override-<name>`, are `forbid` only and are validated against the server's composed schema.
- Scope ids the server cannot use (a type it does not declare, a local part that does not match its `scopePattern`) are skipped and
  reported, not hidden: `event=policy_data_scope_ignored` and `mcp_server_policy_data_scope_ignored_total{reason}`. The rest of the data is used.
- Data that cannot be used by this server at all is `400` and the previous snapshot stays (`mcp_server_policy_data_rejected_total{reason="unusable"}`).
- An adapter (`receiver-mode: adapter`) has no policies of the platform: its `POST /.well-known/mcp-policy-data` checks the shape of the document and keeps the
  highest revision with `allowedClients` and `allowedAgentClients` (`AdapterPolicyData`; overrides are ignored), and answers `gate: ok`.
  A `tools/call` without data, or with `prv` above the held revision, is `409 policy_data_stale` at the door; a client (`azp`) outside the
  list that fits the token (`allowedClients` for a human, `allowedAgentClients` with `pty`) is refused where the tool runs, as C10
  `access_denied` with a `policy_decision` audit event of reason `policy_forbid`, before the foreign server is called.

The decision on `call` on a tool is the gateway's, and the server repeats it as defence in depth: for every tool call it evaluates the platform
call policies of the contracts (`McpCedarSchema.platformPolicies()`) with the `Tool` built from its own manifest (`requiredGroup` is
`mcp-<system>-read`, `-write` or `-destructive` by the risk; `context.refs` come from the arguments of the types declared `earlyScopeCheck`),
with the same snapshot as every other decision of the call. A deny is `access_denied`, as at the gateway. The gate, the client check, the call
decision and the resource decisions of one call all use the one snapshot the gate returned (`PolicyEngine.gate` gives it with the decision, and
it is kept in the `ResourceContext`), so a push during a call changes nothing for that call and a gate refusal in the middle of a
tool is `upstream_unavailable` (it is not turned into a denial or a `false`).

### Testing your policies

`mcp-platform-test` has `PolicyDecisions`, a decision harness for plain JUnit. It loads the server's `mcp/policies/` from its resources (and
fails with the message of the start when they are not valid), takes the scope mapping, allowed clients and overrides a test gives, and asks
whether a caller may do an action on a resource:

```java
class PolicyTest {

    private final PolicyDecisions policies = PolicyDecisions.fromResources()
            .scopeMapping(Map.of("mcp-jira-proj-ABC", List.of("Jira::Project/ABC")));

    private static ResolvedResource issue(String key, String project, String category) {
        List<String> scopes = List.of("Jira::Project/" + project);
        ResolvedResource owner = ResolvedResource.of("Jira::Project", project, Map.of("key", project, "category", category)).withScopes(scopes);
        return ResolvedResource.of("Jira::Issue", key, Map.of("key", key)).withParent(owner).withScopes(scopes);
    }

    @Test
    void anUpdateNeedsTheScopeOfTheProject() {
        policies.assertAllowed(PolicyDecisions.caller("mcp-jira-write", "mcp-jira-proj-ABC"), "update", issue("ABC-1", "ABC", "Software"));
        policies.assertDenied(PolicyDecisions.caller("mcp-jira-write"), "update", issue("ABC-1", "ABC", "Software"));
        policies.assertDenied(PolicyDecisions.caller("mcp-jira-read"), "read", issue("HR-1", "HR", "Restricted"));
    }
}
```

`decide(caller, action, resource)` returns a `Decision` (`allowed`, `determiningPolicies`, `errors`); `override(id, text)`,
`allowedClients(...)` and `credentialType(...)` set the rest of the request. The request is built by the same entity builder as in the
server, so a resource that does not match its declaration (an id outside the `idPattern`, a missing required classification, an
attribute that is not declared) is an `IllegalArgumentException` in the test, as it would be an `internal_error` in the server. An error in
a policy counts as deny, as it does in the server.

### Credential type in the Cedar request (CC-136)

Every Cedar request of the server (a read, a write, a delete on a resource) has `context.credentialType`: the
server's **default type**, that is the first of `manifest.accepted-credential-types` (CC-166, CC-168). Rules such as "the service
account reads a Service Desk queue only in the granted scope" must apply even when the attribute would be missing, so the set of
types is either `service-account` alone or user types alone: a mixed set would hide the service account from the rules, which is why
a server with such a set does not start. A `ResourcePolicy` created without types throws; `EntityBuilder.withCredentialType` with a
value outside the four types (`user-oauth`, `user-secret`, `token-exchange`, `service-account`) ends the call with `internal_error`.

**The header check (CC-166).** A request with `X-MCP-Credential` must name in `X-MCP-Credential-Type` a type from the server's
`accepted-credential-types`. A missing header, an unknown value (exact comparison: `User-OAuth` is unknown), a value outside the
set, or a server with no configured type is a refusal: `internal_error` outwardly (a configuration error, not the caller's fault),
`ERROR event=credential_type_mismatch` in the log and a `policy_decision` with the reason `credential_type_mismatch` in the audit,
**before** Cedar, the grant probe and the resolvers. A request without `X-MCP-Credential` is not checked. A server that accepts
`[user-oauth, user-secret]` (GitLab) lets both types through; the `credential-type-header/` vectors (server side) pass in
`CredentialTypeHeaderVectorsTest`. A credential sent without a usable type does not reach `CredentialContext.require` (the tool does
not get it), and its value is still removed from logs and errors.

### One refusal for resources and the order of evaluation (CC-146)

`not_found_or_denied` always has one text, `The resource does not exist or you do not have access to it.` (a constant in the C10
schema): the starter sets it regardless of the text written by the server's error map, so the text of a refusal does not reveal
whether the resource exists. Order: the grant first. For a type whose resolver opts in with `probe(id)`, the starter evaluates the policy
on a **probe** before the resolver is called, before an entity is built from system data and before a classification is read: a resource
built from the argument identifier alone (and its container, when the identifier names one: the project of an issue key, the group of
a GitLab path) with the least restrictive classification (`category: ""`, empty `labels` and `tags`) and its `scopes`. A probe refusal is
`not_found_or_denied` without calling the system; consent lets the call go on to full evaluation after resolution. Thanks to this, a
caller with no grant for the type does not get `internal_error` (a missing required classification) or `upstream_unavailable` from the
resolver, which would reveal that the resource exists. In the audit a probe refusal has the reason `policy_forbid`.
**A limit of the probe:** it assumes the policy is monotonic in classification, that is classification only narrows (`forbid` rules,
as in the contracts' examples). A rule that grants access only for a chosen classification would reject the probe with `category: ""`
despite the grant; and a probe built from the container in the identifier would refuse an issue moved to a project the user has a grant
for while having none for the old project of the key. In both cases the refusal is safe (fail-closed) but imprecise.

The three hooks are optional methods of `ResourceResolver`, so a server opts into what its system needs and the platform has no table of types:

| Hook | For | Effect |
| --- | --- | --- |
| `probe(id)` | a type whose id names its container (an issue key, a GitLab path) | the grant is judged on the probe before any call to the system |
| `scopeTypes()` and `probeOutsideScopes(id)` | a type whose container the id does not name (a page, a ticket) | a caller with no scope of those types is judged on a resource in a container no scope covers (a sentinel the resolver picks): a refusal is `not_found_or_denied` before the resolver, consent (a policy that follows the user's own rights in the system) lets the call go on. A resource that lies in none of the caller's scopes and cannot be evaluated gives `not_found_or_denied` instead of `internal_error` |
| `hidesFailureForServiceAccount()` | the same kind of type | with the service account (the default credential type of the server) a resolver failure other than a missing credential looks like a missing resource; with a user credential it stays `upstream_unavailable`, because the system itself limits what the user sees |

Narrowing by a saved link no longer exists (contracts 5.0.0 removed `/v/`, `vs`, `vsc` and `virtual-server.cedar`); a filter in the address
`/mcp?...` narrows the tool list in the gateway and does not reach the server.

### `@ResourceRef` and `ResourceResolver`

```java
@Component
class JiraIssueResolver implements ResourceResolver<JiraIssue> {
    public String resourceType() { return "Jira::Issue"; }

    public Optional<JiraIssue> fetch(String key) {          // a call to Jira with the caller's credential
        return jira.issue(key);                              // empty for 404 and 403; an exception for a system failure
    }

    public ResolvedResource describe(JiraIssue issue) {      // canonical id, parent and classification FROM THE SYSTEM
        List<String> scopes = List.of(Scopes.id("Jira::Project", issue.projectKey()));          // the resource and its containers
        ResolvedResource project = ResolvedResource.of("Jira::Project", issue.projectKey(),
                Map.of("key", issue.projectKey(), "category", issue.projectCategory())).withScopes(scopes);   // "" when missing
        return ResolvedResource.of("Jira::Issue", issue.key(), Map.of("key", issue.key())).withParent(project).withScopes(scopes);
    }
}

@Tool(name = "get_issue", description = "Returns an issue by key.")
@ToolRisk(RiskLevel.READ_ONLY)
@ToolTitle("Get issue")
public IssueView getIssue(@ArgumentLimits(maxLength = 16, resourceType = "Jira::Issue")
                          @ResourceRef(type = "Jira::Issue") String issueKey) { ... }
```

Before a tool runs, the starter does the following, in this order and from one policy snapshot:

1. The AI client (`azp`) of the token must be in the `allowedClients` of the policy data. A client that is not is `access_denied` and a
   `policy_decision` event in the audit.
2. For arguments with `@ResourceRef`, **every value of every argument** (every list element; the source and the target of a
   transfer) is resolved by the resolver and evaluated with the tool's action (`read`, `update`, `delete`, `admin`) on the resource
   as the system returns it. The first value that cannot be resolved, or that the policy does not allow, ends the call with
   `not_found_or_denied`: the same answer as for a resource that does not exist. A tool that declares `@ResourceRef` and got no value
   is rejected (empty `resourceRefs` at the gate do not mean "everything is allowed").

Resolver rules (what a type needs beyond the common attributes, such as the classification inherited from ancestor groups of GitLab, is
the server's own business since contracts 7.0.0: a declared attribute like any other, with a policy that reads it): the id and the parent in the result come from the system, never from an argument
(an issue `ABC-123` moved to `HR` has the project `HR`, and its classification `restricted` closes access despite an argument that
looks like `ABC`). The classification attribute of a declaration with `required: true` (for the Jira example `Jira::Project.category`, `""` when missing)
is mandatory, and a resource without it is not built: the call ends with `internal_error` (the contract, entity-builder.md section
6; in the log `event=resource_refused reason=evaluation_error type=...`), and a result element is removed. The same applies to an id
that does not match the type's pattern and to a resource of a type other than in `@ResourceRef`. A resolver that works with a
service account returns an empty set by default, not a missing attribute: a missing one gives `internal_error`, an answer
different from `not_found_or_denied` for a resource that does not exist, and reveals that it exists. `ResolvedResource.of`
skips attributes whose value is `null` (a missing attribute), and `Map.of(..., null)` throws an NPE: use a `HashMap` or `""` for a
project category. `fetch` returns an empty `Optional` for "does not exist" and "the user may not" (404 and 403), and **throws** for a
system failure: that is `upstream_unavailable` (or `credential_required`), not a refusal. The result of `fetch` and `describe` is
cached for the duration of the call; the tool reads it with `ResourceContext.required().fetched("Jira::Issue", key, JiraIssue.class)`
without calling the system again (in a unit test that calls the tool method without the platform: `TestResourceContext.open(...)`
from `mcp-platform-test`). The identifier must match the `idPattern` of the declared type (for example a Jira issue key `ABC-123`,
not `ABC-SLOW`); a non-matching one is `invalid_argument` before any resolver call. List results are resolved by one `fetchAll(ids)`
call (by default a loop over `fetch`; override it with the system's bulk call). A resolver is a bean; with one resolver of a type
`@ResourceRef(type = ...)` is enough, with several use `resolver = X.class`. A missing resolver, a wrong type or ambiguity stop
startup.

Allowed types in `type`: those the server declares in `mcp/policies/resource-types.json` (a name of the shape `<Namespace>::<Name>`; an
undeclared one stops startup with the list of the declared). The parameter is a `String`, an
integer, or a list or array of such values. **A group on top of the risk (`additionalGroup`).** `@ToolRisk(value = RiskLevel.READ_ONLY, additionalGroup = "mcp-opensearch-ops")` makes a tool
callable only by users who have that group besides the one its risk derives (`mcp-<system>-read`, `-write`, `-destructive`). The value is
`mcp-<system>-<suffix>` with the system of this server and a suffix other than `read`, `write` and `destructive`; anything else stops the server at
start (the check of the contract rule `additional-group-valid`). It can only narrow access. It goes into the manifest entry (`additionalGroup`) and
so into the tool's `definitionHash`, which means a change needs approval, and the server enforces it on every call with the same platform call policy
as the gateway (`platform-call-additional-group`): a user with only the risk group gets `access_denied`. A hand-written callback declares it
through `RiskClassifiedTool#additionalGroup()`. An adapter has none.

The tool's Cedar action is `@ToolRisk(action = ...)`; by default `read` for `READ_ONLY`,
`update` for `UPDATE`, `delete` for `DESTRUCTIVE`, and `ToolAction.ADMIN` is set explicitly. An action that contradicts the risk
stops startup.

### Results: `ResultFilter`

A record returned from a tool with a `@ResourceRef` component is checked after the tool runs: every element of a **list** with such
a component is resolved with the same resolver (one `fetchAll` per list) and evaluated, and disallowed elements are removed from the
result (this is not a call error; a `policy_decision` event for the first 20, a count in the log `result_elements_removed`). An
element that cannot be resolved (a system failure, absent) is removed too. A record that is not a list element and is not allowed
ends the call with `not_found_or_denied`. A list longer than `tools.max-filtered-elements` (200) ends the call with
`internal_error`: return pages. The starter does not correct counters from the system (`total`). The result of a write tool is
evaluated with the tool's action, and a refusal of the result does not undo a change that already happened.

```java
public record IssueHit(@ResourceRef(type = "Jira::Issue") String key, String summary) {}
public record SearchResult(List<IssueHit> hits, int total) {}
public record Page<T>(List<T> items, int total) {}       // Page<IssueHit>, Optional<List<IssueHit>>, IssueHit[] also
```

**What the starter can track:** records (also generic ones, resolved from the return type), lists, sets, arrays and `Optional`, at any
nesting. **What it cannot:** `Map`, classes that are not records, `Object`, `JsonNode`, `Stream`, records with Jackson annotations
(`@JsonProperty`, `@JsonUnwrapped`, `@JsonIgnore`, ...: they change the field names under which the filter looks for data). A result
with such a part stops startup (the message names the method and the part), unless the method has `@ResultWithoutResources`: the
result contains no resources, or the tool filters them itself before returning. JSON with a field that is not among the record
components (a global naming strategy in Jackson) ends the call with `internal_error` instead of letting unfiltered data through.
**A result that is itself text (`String`, `CharSequence`, `byte[]`, also in an `Optional` or a list) also needs
`@ResultWithoutResources`**: it could be ready-made JSON (a search response passed on) in which the platform sees no resources. A
tool returns typed records; plain text (a message, a number) gets the annotation. A `Map` key that is not a scalar counts as an
untracked part. A hand-written `ToolCallback` (not a `@Tool` method) declares the same through
`RiskClassifiedTool#resultWithoutResources()` or it will not start. Other known limits: the words `AND`, `OR`, `NOT` in a `CONTAINS`
value act as text search operators of Jira/Confluence (within that one field, they do not widen the scope); `IS EMPTY`,
`membersOf(...)` and date functions cannot be expressed in `StructuredQuery` (the contract closes the list of fields and operators;
a new field needs a contract change).

For a result built another way, inject `ResourcePolicy` (it implements `ResultFilter`): `retainAllowed(items, item ->
resolvedResource)` or `retainAllowedById("Jira::Issue", items, Item::key)`; `allows(resource)` and `require(resource)` for a resource
the tool finds itself (the project in which it creates an issue). `@ResourceRef` is allowed only on a parameter of a `@Tool` method
and on a component of a result record; on a component of a record that is an argument it stops startup (it would be skipped and
the tool would run without a check).

### `QueryScope` and `StructuredQuery`: the server builds the query

The model **does not supply query text**. You build JQL and CQL from structured conditions; the starter composes them the way the
contracts' reference does (`scripts/lib/query-rendering.mjs`, vectors `test-vectors/query-rendering/`, CC-160): the user's
conditions in **one bracket**, the scope after it through `AND`, so an `OR` in a value does not widen the scope; every value is one
quoted literal (`\` and `"` preceded by `\`, a control character rejected); a value cannot close a quote or a bracket, call a
function (`currentUser()`) or add `OR project = HR`.

```java
QueryScope scope = policy.queryScope("Jira::Project");     // the scope from the groups of the caller in the scope mapping
String jql = scope.jql(Set.of("status", "assignee", "text"))   // condition fields: a subset of the contract list
        .where("status", Operator.EQUALS, filter.status())        // null = the condition is skipped
        .where("text", Operator.CONTAINS, filter.text())
        .orderBy("updated", Direction.DESC).build();
// (status = "Open" AND text ~ "x") AND project in ("ABC", "DEF") ORDER BY updated DESC
```

- **The lists of fields and operators are normative** (contract 4.0.0): JQL conditions `text`, `status`, `assignee`, `summary`; JQL
  `ORDER BY` `created`, `updated`, `priority`, `key`; CQL conditions `text`, `title`, `label`; CQL `ORDER BY` `created`,
  `lastmodified`, `title`; operators `EQUALS` (`=`), `CONTAINS` (`~`), `NOT_EQUALS` (`!=`). A CQL query ends with the constant clause
  `AND type = page` (before `ORDER BY`; CC-219): `content/search` without it also returns comments, attachments and blogs. A server
  may allow less (`scope.jql(fields)` with a subset; `scope.jql(fields, orderFields)` narrows `ORDER BY` too), never more: a field
  outside the list is an `IllegalArgumentException` when the builder is created (the constants `StructuredQuery.JQL_CONDITION_FIELDS`
  and so on). A new field needs a contract change. One `ORDER BY` per query.
- A value: 1 to 1000 characters, without characters forbidden by text hygiene (CC-121) and without control characters, up to 30
  conditions; a violation is an `IllegalArgumentException` (the platform reports `invalid_argument`). The starter does not escape
  Lucene characters (`* ? ~ ( ) - + ! ^ : / & |`) in text search, like the contracts' reference (`query-rendering.mjs`; a deliberate
  choice). This does not widen the scope: a literal ends only at an unescaped `"`, and `\` and `"` are escaped, so Lucene syntax works
  only inside the condition `text ~ "..."`, which is conjoined with the scope (`project in (...)`, `space in (...)`) and with the
  user's permissions in the system. Only search semantics change (`*` and `?` as wildcards, `foo-bar` as an exclusion, `x~` as
  fuzzy); if the contract requires it, escaping will arrive with a new reference version.
- `scope.cql(Set.of("title", "label", ...))` for Confluence; `scope.jql(fields, true)` and `scope.cql(fields, true)` (type
  `Confluence::Space`) add scopes from groups (a service account; they throw when there are no groups: an empty scope is no query,
  never a query without a filter).
- **Narrowing to a project or space from an argument:** `project` and `space` are not condition fields (the lists are normative),
  and a server should not fetch 100 results to return 25. `scope.narrowedTo(ids)` (Jira: project keys, Confluence: space keys; ids
  from an argument that is a `@ResourceRef` of the container type, which the policy evaluated before the tool) returns the scope that
  is the argument (intersected with an earlier narrowing, if the scope was already narrowed), rendered in the scope part of the
  query after the conditions (`(text ~ "x") AND project in ("DEF")`), not as a condition. Narrowing only shrinks the scope: an id
  outside an earlier narrowing drops out, an empty intersection is `nothingToQuery()` (an empty result, or `requireQueryable()` when
  fetching by id), and for a query limited by grants (`jql(fields, true)`) an argument with no element in common with the grants is
  an exception, like an empty grant. An identifier outside the contract pattern is an `IllegalArgumentException`, never query text.
  It fits the `query-rendering` contract: it is a scope list rendered like the reference's `scope` (a bracketed group of conditions,
  then `AND project in (...)`), not a new field or operator.
- `jqlProjectClause()` and `cqlSpaceClause()` stay as ready fragments (identifiers quoted by `QueryScope.quote`, which rejects
  control characters).
- **A scope that excludes everything (CC-147):** `scope.nothingToQuery()` (OpenSearch: no index is granted; other types: no grants,
  for queries limited by grants) means that search and list return an **empty result without calling the system** (this is not an
  error), and fetching a single resource by id calls `scope.requireQueryable()`, which ends in `not_found_or_denied`, the same as
  for a resource the user cannot see.
- **OpenSearch (CC-160): names, not patterns.** `scope.opensearchIndexExpression()` (pairs `p` and `p-*`, never `p*`) is **only** for
  `GET _resolve/index/<expression>`; search, `_count` and aggregations go to a **list of concrete names**, because the pattern `p-*`
  also covers an alias of that name, which may point at other teams' indices. `scope.resolveIndexNames(response)` takes from the
  response only the `indices` entries (aliases and data streams never, whatever their name), keeps names equal to the prefix or
  starting with `<prefix>-`, and returns them sorted; an empty list means do not run the query. An index given as an argument:
  `scope.resolveIndexArgument(argument, response)` throws `invalid_argument` for a pattern, a comma-separated list, `_all` and a
  name with a leading dot (before any call to the system), and `not_found_or_denied` for an alias, a stream, an index outside the
  scope and a name unknown to the system. Add `QueryScope.OPENSEARCH_SEARCH_PARAMETERS` to requests (`expand_wildcards=open`,
  `ignore_unavailable=true`, `allow_no_indices=true`). There is a short window between resolution and the query (an administrator
  could swap an index for an alias of the same name): the risk is known and accepted in the contract; **do not cache `_resolve/index`
  responses between tool calls**, because then the window lasts as long as the TTL. The target of search, `_count` and aggregations is
  given by `scope.opensearchSearchTarget(response)`: an empty `Optional` means "do not run the query" (a request with an empty target
  searches all indices, so do not join the names yourself). Names that do not match the `OpenSearchIndexName` pattern (for example
  with `%` or `=`) are skipped, so names are safe in a path without encoding. Add `QueryScope.OPENSEARCH_RESOLVE_PARAMETERS` to
  `_resolve/index` (`expand_wildcards=open`, `ignore_unavailable=true`, `allow_no_indices=true`): without `ignore_unavailable`, a
  missing index named exactly like the prefix (a layout with only `p-2026.10`) fails the whole request with 404
  `index_not_found_exception`. Treat a 404 response like `QueryScope.EMPTY_RESOLVE_RESPONSE` anyway (a safeguard; behaviour on a live
  cluster still to be confirmed). `QueryScope.requireNoAliases` is deprecated (a query on names does not need a refusal). Because of
  this, `aggregate_logs` can return once the OpenSearch server ships it (the disabling rule in the policy of the OpenSearch server goes away only then).
  Build the OpenSearch query DSL on the server side; do not accept it from the model.
- Where the system itself applies the user's rights (Jira, Confluence, GitLab with the user's token), narrowing from an argument
  (`narrowedTo`) is enough; where it does not (OpenSearch, a service account), the query is limited to `grantedIds()`, and an empty
  `grantsNothing()` means do not run the query. Limiting the query does not replace filtering the result.

### Audit

A policy refusal is a `policy_decision` event (C8) with `decision: deny`, `reason` (`policy_forbid`: a policy refusal, a `forbid` rule
or no `permit`; `not_granted`: an unresolved resource or one without a grant, CC-141), the resource type and id if the id is safe in
a log, the `policyRevision` of the policy data the server decided with (a counter) and `errorCode`; an ordinary call is a `tool_call`.

## Internal JWT receiver mode: native server and adapter sidecar (CC-226)

`aiwcorpo.mcp.platform.internal-jwt.receiver-mode` says who the token receiver is, because a schema cannot tell.

- `native` (the default, every server written on the starter): a token with `mcp_risk` or `mcp_action` is `401 invalid_claims`. The
  gateway sends these claims only to a `serverId` in adapter mode, so the event on a native server means a gateway configuration
  error or a forged token.
- `adapter` (the `mcp-server-adapter` sidecar standing in front of a foreign server): `tools/call` must carry `mcp_risk` and
  `mcp_action` (always together, with `tool`, a matching pair, otherwise `invalid_claims`); without them a `401` refusal with the
  reason `classification_missing` (fail-closed: an older gateway or a mismatched mode). The administrator's classification is in
  `CallerContext.mcpRisk()` and `mcpAction()` and replaces the substitute risk from the foreign server's hints. A value other than
  `READ_ONLY` is logged (`event=adapter_classification_not_read_only`) and counted
  (`mcp_adapter_classification_not_read_only_total{risk}`): after CC-227 the gateway will not send one.
- `connector` (the connector, one process in front of many foreign servers; default off, a server on the starter never sets it): the
  process serves each server under `/s/<serverId>/` and the gateway addresses it there.
  - Routes: `POST|GET|DELETE /s/<serverId>/mcp`, `GET /s/<serverId>/.well-known/mcp-manifest` (open, only at that exact path),
    `POST /s/<serverId>/.well-known/mcp-policy-data`, `POST|DELETE /s/<serverId>/.well-known/mcp-connector-config`. A segment that is
    not a `ServerId` (matched as raw bytes, so `mcp%2Dwiki` is not one) is `404` without a body; so is everything at the origin,
    `/.well-known/*` included.
  - Order of the answer: segment, manifest, token (`401`), configuration path (works without a configuration), `409 config_missing`
    (before any session is looked up), the policy data push, `503 connection_not_approved` at the MCP endpoint, `409 policy_data_stale`
    for `tools/call`, `resources/read` and `prompts/get`.
  - `aud` must equal the `serverId` of the path (`401 wrong_audience` otherwise); `jti` is one-time for the whole process. The purpose
    `connector-config` is accepted only on the configuration path, with the service variant, and the intermediary check applies to it too.
    `prompts/get` carries the `prompt` claim (`prompt_missing`, `prompt_not_allowed`, `prompt_mismatch`); a native server rejects it as
    `invalid_claims`. `mcp_risk` and `mcp_action` are accepted but, unlike in `adapter`, not required.
  - The application implements `ConnectorRegistry` (configuration held or not, approval of the connection, manifest, accepting and
    removing a configuration) and the starter keeps the policy data per `serverId` (`ConnectorPolicyData`). No `server-id` is needed,
    and the single-server manifest and policy beans are not created. The check of `azp` against the lists of the server
    (`ConnectorPolicyData.decide`) is the application's, which answers a refusal in the bytes of a native server; the filter answers only
    the `409`s. One replica: configuration, policy data, sessions and `jti` are in the memory of the process.

### Multi-server mode: what the application provides

A connector is an application on this starter with `aiwcorpo.mcp.platform.internal-jwt.receiver-mode: connector` and no `server-id`. The
starter does the token, the routing and the policy data; everything that belongs to a foreign server is the application's.

| Piece | Where | What it is |
|---|---|---|
| `ConnectorRegistry` | bean the application defines, required (the start fails without it) | `configHeld`, `connectionApproved`, `manifest` (empty means `503 catalog_pending`), `acceptConfig(serverId, prv, body)`, `removeConfig(serverId, prv)`; the last two return an `Answer(status, json)` |
| `ConnectorPolicyData` | bean of the starter | revision and client lists per `serverId`; `decide(...)` is the gate, `forget(serverId)` is called when a configuration is dropped |
| `ConnectorLimits` | static decisions | `fitsBudget(limits, budget)` for a configuration, `admit(...)` for one operation |
| `ConnectorAdmission` | the application creates one per process | live counters behind `admit`; `tryAcquire(serverId, limits)` returns a `Permit` to close when the operation ends |

Limits. A configuration carries `maxConcurrentCalls` and `maxResponseBytes` for its server. The application refuses it with
`400 config_rejected` and reason `limits_over_budget` when `maxConcurrentCalls * maxResponseBytes` is over half of the byte budget
(`fitsBudget`). At run time an operation (call, read, prompt, catalog build) takes a place only with fewer than `maxConcurrentCalls` in flight
for its server, fewer than the process maximum in flight, and its `maxResponseBytes` still inside the byte budget; otherwise the foreign server
is not called, the answer is `upstream_unavailable` and the audit reason is `concurrency_limit` (`ConnectorLimits.AUDIT_REASON`).
`Budget.defaults()` is 64 operations and 268435456 bytes, which the connector application reads from `MCP_CONNECTOR_MAX_IN_FLIGHT` and
`MCP_CONNECTOR_MAX_IN_FLIGHT_BYTES`; the starter does not read those variables itself.

Which server a request is for. The application reads `serverId` from the request attribute `InternalJwtFilter.SERVER_ID_ATTRIBUTE`
(`pl.aiwcorpo.mcp.platform.auth`), which the filter sets after it verified the token, and never parses the path itself. The filter routes on
the raw URI and answers `404` to any spelling the servlet container would rewrite (`;x=1`, `//`, `%6D`, `..`), so a path variable of the
application can name a different server than the one the token was checked for. The attribute is the one the token's `aud` equals.

The client check in connector mode: call `ConnectorPolicyData.decide(serverId, true, prv, method, azp, pty)` for `tools/call`,
`resources/read` and `prompts/get` before any work. The reason `policy_forbid` is answered as C10 `access_denied` for a tool and as
`-32602` in the bytes of a native server for a read and a prompt, with the audit reason `policy_forbid`.

`CallerContext` has two new components at the end (`mcpRisk`, `mcpAction`, `null` outside the sidecar); the constructor with eight
arguments stays.

## Large results: pages, cursor, `truncated` and `omitted`

A tool whose result may be longer than one call (search, a list, page content, a log) returns `PagedResult<T>`
(`pl.aiwcorpo.mcp.platform.paging`) and accepts a cursor from `CursorCodec`, instead of inventing its own format:

```java
@Tool(description = "Search issues. Pass nextCursor from the previous result to get the next page.")
@ToolRisk(RiskLevel.READ_ONLY)
@ToolTitle("Search issues")
public PagedResult<IssueHit> searchIssues(
        @ArgumentLimits(maxLength = 500) String text,
        @ArgumentLimits(maxLength = CursorCodec.MAX_CURSOR_LENGTH, pattern = CursorCodec.ARGUMENT_PATTERN) @Nullable String cursor) {
    String query = CursorCodec.fingerprint("search_issues", text);
    String position = cursor == null ? null : codec.open(cursor, "search_issues", query);   // a bad cursor: invalid_argument
    JiraPage page = jira.search(scope.jql(text), position, PAGE_SIZE);
    String next = page.nextPageToken() == null ? null : codec.issue("search_issues", query, page.nextPageToken());
    return PagedResult.of(page.issues(), next);
}
```

- **The cursor is opaque to the client and bound** to the caller's `sub`, the tool name, the query fingerprint
  (`CursorCodec.fingerprint(...)`: text, filters, sorting, page size, without the cursor itself) and time (15 min by default,
  `paging.cursor-validity`). A cursor of another user, another tool or a changed query, a forged, truncated or expired one, ends in the
  same `invalid_argument` with a constant text, so the message does not reveal the cause. The cursor is AES-256-GCM: the key is
  derived from `paging.cursor-key` by HKDF-SHA256 with `server-id` as the context, the nonce is random, and the authenticated data
  are `sub`, the tool and the query fingerprint; all server instances must have the same `paging.cursor-key`, otherwise a cursor
  issued by one is rejected by another (without a key the starter draws one per process and warns when the first cursor is issued,
  so a server with no paging tool does not warn at all). The key depends on `server-id`, so a cursor of one server is rejected by
  another even with the same `cursor-key`.
- **A cursor is not a permission.** It carries only the position in the system's paging (an offset, `nextPageToken`, a key value);
  the caller's scope (`QueryScope`) is computed anew for every page, and `ResultFilter` filters every page, so a forged cursor widens
  nothing. **The cursor payload is confidential**: a position may contain values of a hidden element (the `search_after` sort values
  of a hit filtered out by policy), so the client must not be able to read it or change a byte. Even with encryption, do not put a
  credential into the position: the server that opens the cursor sees it in clear. Treat `cursor-key` as a secret (Base64, at least 32
  bytes; rotation invalidates cursors, which with 15 minutes of validity is harmless). At most 512 bytes of position.
- **A page may be empty or shorter and still have `nextCursor`** if `ResultFilter` removed elements from it, and a short page with a
  cursor reveals that something was hidden in that window (a series of empty pages: that only invisible items remain). So a tool that
  takes the page size from the client fills the page with `PageFiller.fill(position, size, maxReads, fetch, allowed)`: it reads
  successive pages of the system until it collects the requested number of allowed elements, reaches the end, or exhausts `maxReads`
  (at most 20). The page may then have more elements than requested (the last page of the system is taken whole, because the system's
  position is the page boundary). **When the read limit is exhausted** (`Filled.exhausted()`), the result is short with a cursor, so
  the signal stays but is bounded by the number of reads the server allows itself; do not then return any number or message about
  hidden elements. It is best to narrow the query before reading (`QueryScope`), so that `ResultFilter` removes only exceptions (for
  example an issue from a link to another project). There is no `total` (the system's counter includes what the caller cannot see,
  and the starter does not correct it).
- **`truncated`** means the server itself cut the content at its limit (a log, a diff, page content), not that there is a next page.
- **`omitted`** is fixed snake case codes (up to 10, up to 40 characters: `binary_attachment`, `unsupported_macro`) for kinds of
  content that the server cannot return safely. It never counts or names elements removed by policy: the number of hidden elements
  would reveal that they exist.

`PagedResult` is a generic record: `ResultFilter` tracks its `items` like any list, and the `outputSchema` (when the element has
`UntrustedText`) is built from the return type with the element type substituted. The shape (`PageCursor`, `PagedResultFields`,
`maxResultBytes` in the manifest) is not yet in the contract: proposal `CC-209`.

## System versions: `CapabilityProbe` and the `degraded` state

A server that handles more than one version of a system (Jira Data Center from 9.12, GitLab with fields that come and go) declares a
`CapabilityProbe` bean (`pl.aiwcorpo.mcp.platform.capability`). The starter runs it after the application starts and then every
`capability.interval`, on its own threads (a slow system does not delay startup or requests), without a caller and without a user
credential: the probe reads only what the system says about itself (`/rest/api/2/serverInfo`, `/api/v4/version`).

```java
@Bean
CapabilityProbe jiraProbe(JiraClient jira) {
    return new CapabilityProbe() {
        public String name() { return "jira"; }
        public Capabilities probe() {
            ProductVersion version = ProductVersion.parse(jira.serverInfo().version()).orElse(null);
            if (version == null) return Capabilities.unavailable("serverInfo has no version");
            if (version.before(9, 12)) {
                return Capabilities.degraded(version.toString(), Set.of("issue_read"), "older than 9.12");
            }
            return Capabilities.supported(version.toString(), Set.of("issue_read", "search_v3", "attachments"));
        }
    };
}
```

The probe reads only endpoints that need no login: a server holds no secrets (credentials come from the broker through the gateway),
so a system whose version endpoint requires a login (GitLab `/api/v4/version`) needs a decision about a service credential from the
broker (a contract change); until then the probe of that system uses a public endpoint or there is none. `detail` in `Capabilities`
is a constant server text, never an exception message or response content (sanitizing keeps letters and digits, so it would not
remove a token).

The state is `SUPPORTED` (a known version, the full feature set), `DEGRADED` (the system answers but the version is unknown: too old
or newer than tested; the feature set is only the baseline that works on every version) or `UNAVAILABLE` (no answer, an error, a
value that is not a version; no feature is assumed). The server **starts in each of them**; a tool asks `BackendCapabilities`
(`of("jira").supports("search_v3")`, `isDegraded("jira")`) and, when a feature is missing, takes the conservative path or ends with
`upstream_unavailable` instead of guessing. Before the first answer the system is `UNAVAILABLE`.

The state is visible in three places: a log line on every state or version change (`backend capability: probe=jira state=degraded
...`; the version and description from the system are cleaned of characters outside `A-Za-z0-9._+ -` and cut to 120, and from an
exception only the class name goes in, because an HTTP client message may contain an address and a token), the metric
`mcp_backend_capability{probe,state}` (1 for the current state) and the `backendCapability` detail in `/actuator/health` (like any
health detail: only with `management.endpoint.health.show-details` and with the internal JWT). Do not turn on
`management.endpoint.health.show-details=always`: `/actuator/health` is outside the internal JWT, and the details carry the system
version and the feature list. A probe that does not react to interruption is not started again while the previous call lasts (state
`UNAVAILABLE`, "the previous probe is still running"); every probe has its own thread. The `DEGRADED` and `UNAVAILABLE` states do not
enter Spring's aggregation, so they do not take the server off the balancer: an unknown or disabled system is an
`upstream_unavailable` answer, not an unhealthy instance. C8 audit events have no type for a backend capability change; that is a
contract proposal (`CC-208`), and until it is decided the log line and the metric stand in.

## The C6 manifest and DESTRUCTIVE tools

`GET /.well-known/mcp-manifest` (a service token of the purpose `manifest`, C14) returns the server manifest. The starter builds it after
startup from **what the server really publishes**: the definitions are exactly the `tools/list` entries (so `definitionHash` is the
hash of what the client sees and the gateway pins), `risk`, `action` and `resourceRefs` come from annotations, the rest from
`aiwcorpo.mcp.platform.manifest.*`; in the `devstack` profile with `"environment": "dev"` (CC-138). The manifest to register in the
gateway is the document the gateway pulls from the running server; the file of the build (`manifest.output-file`, for example `target/mcp-manifest.json`) is the same
document, kept as a build artifact so that a reviewer can read what the commit publishes (CC-249 replaced the registration by the pipeline). Before it is served, the manifest passes `server-manifest.schema.json` and the
`mcp-manifest` rules (a closed and bounded `inputSchema`, `title`, existing `resourceRefs` arguments, the hash), which are the
gateway's intake checks; a manifest that would not pass them stops the server (in `dev`, a warning). It says `"contractsVersion": "8.0.0"`
(`ManifestGenerator.CONTRACTS_VERSION`): the gateway sends `resource`, `pty` and `act` only to a server whose approved manifest says 8.0.0 or newer (CC-258, CC-260). With `output-file` it is
also written to a file. Pulling it approves nothing: every tool of a first manifest, `READ_ONLY` ones included, waits for an administrator. A server
that serves `source: adapter` (an adapter, CC-193) is marked as one by that field.

Requirements for a tool: `@ToolTitle` (CC-115, non-empty, up to 100 characters, no hidden characters), `@ToolRisk`, a schema without
`$ref`, union types and maps (`SchemaLimitedToolCallbacks` generates such a schema), and no argument named `confirmation_code` (the
gateway adds it to `tools/list` and removes it before the call). The manifest carries the `resourceTypes` and the
`policies` of the jar with their `policiesHash` (see "Policies of the server"); a pattern in `resource-types.json` is published as it is.

**DESTRUCTIVE.** The server does not ask for confirmation (the gateway does, with a TOTP code, C11); it only has to say truthfully
that a tool needs confirmation. The one mechanism is `@ToolRisk(RiskLevel.DESTRUCTIVE)`, and the starter makes sure the declaration
lands everywhere the same way: `risk` in the manifest, `destructiveHint: true` and `readOnlyHint: false` in `tools/list`, the `risk`
field in the audit, the `delete` action (or an explicit `admin`) in Cedar. A name with `delete`, `drop`, `remove`, `purge`,
`truncate`, `destroy`, `wipe` or `erase` does not pass as `READ_ONLY` or `UPDATE`. When the manifest is generated, `risk` and the
`tools/list` hints are compared, and a mismatch stops the server.

### Repeatability of `UPDATE` tools (CC-204)

An `UPDATE` call is delivered at least once. When a gateway instance dies in the middle of a `tools/call`, the balancer answers `502`
with a constant text about an unknown result, and the client (or the user) may repeat the call; the gateway itself does not retry
`UPDATE` or `DESTRUCTIVE`. The platform has no idempotency key, so an `UPDATE` tool is designed so that a repetition is harmless,
where the target system allows:

- the target state instead of an increment: `set_assignee`, `transition_issue(to)` instead of "move one step";
- a comment, worklog or link created with a key the server can check (a marker in the content, an existing link), not a blind
  append; when the system cannot be asked, say in `@ToolTitle` or the tool description that a repetition duplicates the entry;
- an edit with an expected version (`expectedVersion`) where the API accepts it: a second call ends in a conflict, not an overwrite;
- on `upstream_unavailable` from the target system, do not guess the result: the error message should say that the operation may
  have been performed.

The starter neither enforces nor checks this. `DESTRUCTIVE` does not need such a design: a repetition needs a new confirmation code
(single-use, C11).

## Server tests without the gateway

Run tests with `TestGateway` in the `dev` profile (`@ActiveProfiles("dev")`). The check "`dev` in a deployment" (Kubernetes,
systemd, a container) does not cover a context built by Spring TestContext, so these tests also pass in CI on Kubernetes and under
a runner started as a systemd service. An application started by hand with `SpringApplication` in such an environment is still
rejected, also in a test. That is why the test that `dev` does not listen outside loopback does not start the application with
`--server.address=0.0.0.0` (on a CI host in a container the "deployment" refusal comes before the address check, and there is no
address message); it calls a helper that checks the guard rule independently of the host, and checks the server's own
configuration on its real `@SpringBootTest` context in the `dev` profile (the same context as in the other tests, so without the
cost of a second start):

```java
package pl.aiwcorpo.mcp.jira.app;   // the package and system name of the server

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import pl.aiwcorpo.mcp.platform.test.DevProfileGuardAssertions;

class DevProfileLoopbackTest extends ServerTestSupport {

    @Autowired
    ApplicationContext context;

    @Test
    void devListensOnLoopbackOnly() {
        DevProfileGuardAssertions.assertDevProfileLoopbackRule();
        DevProfileGuardAssertions.assertServerIsGuarded(context);
    }
}
```

`ServerTestSupport` is the base class of the server tests (`@SpringBootTest`, `@ActiveProfiles("dev")`), in the same package. Moving
from 3.x: the "Migracja serwera" part of the 4.0.0 entry in `CHANGELOG.md`.

`assertServerIsGuarded(context)` requires that the server context contains all the beans from `PlatformPresenceCheck.REQUIRED_BEANS`
(the guard, the verifier and the JWT filter, the audit post-processor, the MCP server customizer) and that `server.address` is a
loopback address. A test context is not subject to the exclusion refusal (slices skip the platform on purpose), so without this
check a server with an `exclude` on `PlatformSecurityAutoConfiguration` would pass all of its tests.

`DevProfileGuardAssertions` (`pl.aiwcorpo.mcp.platform.test`) builds its own environment (without the host's process variables and
system properties, with the pod and systemd signals fixed) and calls `PlatformConfigurationGuard`; `assertDevProfileRefusesAddress(address)`
checks one address.

```xml
<dependency>
  <groupId>pl.aiwcorpo.mcp</groupId><artifactId>mcp-platform-test</artifactId><scope>test</scope>
</dependency>
```

The test below is in the repository as `mcp-platform-test/src/test/java/pl/aiwcorpo/mcp/platform/test/readme/JiraToolsTest.java`
(with the `JiraServer` above) and passes on every build. Here is its core: it starts the test gateway, points the server at it and
calls a tool through the real MCP transport.

```java
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")                              // test keys, no TLS: dev only
class JiraToolsTest {

    static final TestGateway GATEWAY = TestGateway.start("mcp-jira");   // server-id of the server under test

    @DynamicPropertySource
    static void gateway(DynamicPropertyRegistry registry) {
        GATEWAY.serverProperties().forEach((name, value) -> registry.add(name, () -> value));
    }

    @AfterAll
    static void stopGateway() {
        GATEWAY.close();
    }

    @LocalServerPort
    int port;

    McpSyncClient client(String credential) {
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport
                .builder("http://127.0.0.1:" + port).endpoint("/mcp")
                .openConnectionOnStartup(false)
                .httpRequestCustomizer(GATEWAY.asGateway(user -> user.username("jkowalski"), credential))
                .build();
        McpSyncClient client = McpClient.sync(transport).build();
        client.initialize();
        return client;
    }

    @Test
    void toolCallThroughTheTestGateway() {
        try (McpSyncClient client = client("Bearer test-jira-pat")) {
            McpSchema.CallToolResult result = client.callTool(
                    McpSchema.CallToolRequest.builder("get_issue").arguments(Map.of("issueKey", "ABC-1")).build());

            assertThat(result.isError()).isFalse();
            assertThat(((McpSchema.TextContent) result.content().getFirst()).text())
                    .contains("ABC-1 read with a Bearer credential");
        }
    }
}
```

The same file also has a test with `client(null)` (the tool answers `credential_required`) and a test of a plain `POST /mcp` without
a JWT (401).

`TestGateway.asGateway(user, credential)` does what the gateway does, on every HTTP request of the MCP client:

- it sets a new internal JWT (`Authorization: Bearer ...`, signed with the contracts' test key A) and a matching `X-Request-Id`;
  for `tools/call` with `tool` equal to `params.name`. The first argument changes the user's claims (`username`, `groups`,
  `mfaAgeSeconds`, ...); `extraClaim(name, value)` adds a claim outside the contract (to test rejection: a token with `vs` is 401);
- the second argument is the **credential for the target system (C3)**, not a token for the server: it goes literally into
  `X-MCP-Credential` in the form `<scheme> <value>` (scheme: `Bearer`, `Basic`, `Token`, `ApiKey`), and `X-MCP-Credential-Type`
  gets `user-secret` (another type: the third argument, `asGateway(user, credential, BackendCredential.Type.SERVICE_ACCOUNT)`;
  `USER_SECRET`, `USER_OAUTH`, `TOKEN_EXCHANGE`, `SERVICE_ACCOUNT` are available). In the tool it appears as
  `CredentialContext.require(system)`. `null` = no credential (the tool gets `credential_required`).

Single tokens for rejection tests: `GATEWAY.user().tool("get_issue").mint().headers()`, `GATEWAY.service().mint()`, with the settings
`audience`, `lifetime`, `requestId`, `jti`, ... The result of a tool that returns a `String` arrives in `TextContent` as a JSON string
(in quotes), hence the `contains` in the example.

**The policy data in tests.** `GATEWAY.serverProperties()` already contains the settings of the test gateway and `manifest.*`, and a property that names
the gateway: when the web server of the test context starts, `mcp-platform-test` (a listener in its `META-INF/spring.factories`) attaches the server to
it and the first push of policy data goes out before the first test call, as the real gateway does when it connects a server. `GATEWAY.policyData()` is the
document: the policies of the project under test (its `mcp/policies/` on the test classpath) as approved, the scope mapping of
`test-vectors/fixtures/scope-mapping.json` of the contracts (limited to the namespace of the server, like the gateway does) and the clients
`claude-code`, `claude-ai` and `local-gateway`. Every change is a new revision that is pushed to the attached server at once, so the server follows
before the next line of the test:

```java
GATEWAY.policyData().scopeMapping(Map.of("mcp-jira-proj-ABC", List.of("Jira::Project/ABC")));
GATEWAY.policyData().allowedClients("claude-code");
GATEWAY.policyData().override("override-no-delete", "forbid (principal, action == Jira::Action::\"delete\", resource);");
GATEWAY.policyData().unapproved();          // the server then refuses every call: policies_not_approved
GATEWAY.policyData().pushing(false);        // changes are held back; pushTo(origin) sends the document and returns the answer of C14
```

A server that is not a Spring test (run by hand, or started with `SpringApplicationBuilder`) is attached with `GATEWAY.policyData().attach(URI.create("http://127.0.0.1:8080"))`,
which also makes the first push. For the purpose of a token, `GATEWAY.service().use(TestGateway.USE_POLICY_DATA)` mints the
service token of the policy data endpoint (the manifest needs none); a token with the default purpose is a `call` token.

A resource test through the real transport with a resolver on an artificial system:
`mcp-platform-test/src/test/java/pl/aiwcorpo/mcp/platform/test/resource/ResourcePolicyTest.java`; a manifest test: `ManifestTest`; the push, the
gate and the purposes over the real transport: `PolicyDataPushTest`, `PolicyDataNotPushedTest`; TLS as a deployment has it: `TlsStartTest`.
`PolicyEngine.create(policies, meterRegistry)` with `accept(data)` lets you test the holding alone (`PolicyEngineTest`), and
`PolicyEngine.fixed(policies, data)` gives an engine with data and no gateway. The server does not decide `call` any more, so a token needs only
the groups the policies of the resource name (`user.groups(List.of("mcp-jira-read"))`), and the test token's `prv` is the revision the
test gateway starts with (`TestGateway.DEFAULT_POLICY_REVISION`); a larger `policyRevision(n)` on the token is how a test makes the server answer
`409 policy_data_stale`. A test of the policies alone needs no gateway: "Testing your policies".

## Build

```bash
./mvnw install          # JDK 25 in JAVA_HOME or on PATH; needs Docker (Testcontainers: Redis with an ACL as in the dev stack)
```

### CI

`.gitlab-ci.yml`, `Jenkinsfile` and `.github/workflows/ci.yml` call `./mvnw -B verify` in the `maven:3.9.12-eclipse-temurin-25`
image. Code from a change (a merge request, a pull request) does not get the Docker socket or main's secrets: the change job runs
`./mvnw -B verify '-Dtest=!RedisJtiReplayStoreTest'`, the main job runs on a runner with the socket, and the change cache has a
separate key and `policy: pull`. Tests that assume a developer's machine skip themselves on a host with a deployment signal
(container, pod, systemd; the same detector as in the starter), so a run in a container reports them as skipped. The
release workflow refuses a run in which any test was skipped. Verified: a local run and a run in the
`maven:3.9.12-eclipse-temurin-25` image; not on a real GitLab, Jenkins or GitHub runner. With Docker that has no route to the host,
set `TESTCONTAINERS_HOST_OVERRIDE`.

The `mcp-contracts` 8.0.0 artifacts come from Maven Central; until they are released they must be in `~/.m2`. `RedisJtiReplayStoreTest` starts
Redis through Testcontainers, so access to a container environment is needed (the Docker socket mounted into the CI container, or
`DOCKER_HOST`).

A server imports the BOM and adds the starter (versions are kept by the BOM); the server's `<parent>` is
`spring-boot-starter-parent` 4.1.0 (the snippet is in "Using the artifacts").

## Releasing

Per release (a maintainer):

1. Release `mcp-contracts` first and publish its deployment in the Central Portal: this repository depends on its artifacts
   (`mcp-contracts`, `mcp-cedar-entities`, `mcp-manifest`), which Maven resolves from Central. Until then the
   build works only with them in `~/.m2`.
2. Version without `-SNAPSHOT` in all poms (`5.0.0`), `CHANGELOG.md` entry, `./mvnw -B verify` green, and
   `./mvnw -Prelease -Dgpg.skip verify` (builds the sources and javadoc jars Central requires; javadoc must pass doclint).
3. Commit, tag `vX.Y.Z`, and push only that one tag (`git push origin vX.Y.Z`, never `git push --tags`: the local
   `v3.0.0-beta-N` tags are not meant to be published). The workflow reacts to `vX.Y.Z` only; pre-release tags do not start it.
   `.github/workflows/release.yml` runs `verify` (all tests, Redis container, no skipped test), `build` (read-only, no cache: jars,
   sources, javadoc), `publish-maven` (environment `release`, needs approval: checks the exact file list, signs with GPG and
   verifies every signature against the fingerprint in the repository variable `GPG_FINGERPRINT`, uploads one bundle to the Central
   Portal as `USER_MANAGED`, waits for `VALIDATED`; no Maven runs there; skipped when the version is already on Central), then
   `sbom` and `github-release` (SBOM attached to the GitHub Release; an existing release is left alone).
4. Open https://central.sonatype.com/publishing/deployments, check the deployment and press **Publish** (or **Drop**). This is the
   step that cannot be undone, so it stays manual. The version shows up on Central within minutes to an hour. The jobs `sbom` and
   `github-release` follow the upload, not the publication; approve `github-release` only after pressing Publish.
5. Re-running a failed workflow is safe. One exception: a deployment that is `VALIDATED` but neither published nor dropped is not
   visible to the workflow, so drop it in the Portal before re-running, or the upload creates a second one.

From a maintainer's machine, without CI: Portal user token in `~/.m2/settings.xml` as server `central`, `MAVEN_GPG_PASSPHRASE`
exported (or gpg-agent), then `./mvnw -Prelease deploy`. `central.autoPublish` is `false` by default; `-Dcentral.autoPublish=true`
publishes without the manual step.

One-time setup (a human):

1. Account on https://central.sonatype.com and the namespace `pl.aiwcorpo`: the Portal shows a verification key; add it as a DNS TXT
   record on `aiwcorpo.pl` and press Verify. One verified namespace serves this repository and `mcp-contracts`.
2. Portal user token: secrets `MAVEN_CENTRAL_USERNAME` and `MAVEN_CENTRAL_TOKEN`.
3. GPG key dedicated to releases (`gpg --quick-generate-key "aiwcorpo releases" ed25519 sign 2y`, with a passphrase); publish the public
   key with `gpg --keyserver keyserver.ubuntu.com --send-keys <fingerprint>`; keys.openpgp.org publishes a key only with a confirmed
   e-mail address of a user ID, so use it only if the key has an organisational address as its UID. Secrets `GPG_PRIVATE_KEY`
   (`gpg --armor --export-secret-keys <fingerprint>`) and `GPG_PASSPHRASE`, and the repository variable `GPG_FINGERPRINT` (the
   workflow refuses a key with another fingerprint). The same key as for `mcp-contracts` is fine.
4. The four secrets go to the GitHub environment `release` (not repository-wide) with required reviewers other than the person who
   pushes the tag, the option **Prevent self-review**, and a deployment rule that allows only tags `v*`. In Settings, Rules, add a
   tag ruleset for `v*` that blocks deletion and updates, so a released tag cannot be moved.
5. The old secrets `MCP_MAVEN_REPOSITORY_URL`, `_USER`, `_PASSWORD`, `_RO_USER`, `_RO_PASSWORD` and the environment `ci-main` are not
   used any more; delete them. GitHub Packages is no longer a publishing target; the packages already there can be deleted.

## Versioning

SemVer, one version for all modules. Pre-releases: `3.0.0-alpha-N`, `3.0.0-beta-N` (Maven ordering: `alpha-1 < alpha-2 < beta-1 <
3.0.0`). A breaking change is a new major version and a "Migracja serwera" part in its CHANGELOG entry.
