# Changelog

Format: wersje SemVer; kolejność od najnowszej. Przed 3.0.0 wersje `alpha` i `beta` (tagi `v3.0.0-alpha-N`,
`v3.0.0-beta-N`) nie gwarantują zgodności między sobą.
Linia `mcp-platform` (3.x, 4.x) nie ma związku z wersją `mcp-contracts` (BOM zarządza obiema).

## 5.1.0 (Unreleased)

Receiver of `mcp-contracts` 9.0.0. One release, additive: with no new setting a server on the starter behaves as on 5.0.0. It contains the intermediary header and token,
the connector receiver mode (many foreign servers in one process), the limits and admission budget of a connector process, the client check of an adapter, and tests of the
agent client check. The starter takes no part in the confirmation levels of 9.0.0 (they are gateway settings), and the 9.0.0 contracts have no hub.

Intermediary header and token.

- `internal-jwt.header` (default `Authorization`): the header the internal JWT is read from. With an `X-` name the JWT is read only from it (one occurrence, a bare compact JWS) and
  never from `Authorization`; the checks of the token are unchanged. The name follows the reserved list of the contracts (`HeaderNames`); a name outside the rule stops the start.
- `internal-jwt.intermediary.*` (`issuer`, `jwks-uri`, `audience`, `algorithms`, JWKS cache and timeouts): optional verification of the token an intermediary sends in
  `Authorization: Bearer`, after the internal JWT. New rejection reasons `intermediary_token_missing` and `intermediary_token_invalid` (`InternalJwtRejection`, audit event `authentication`). The check needs an `X-` header above.
- `Cache-Control: no-store` on every answer of the filter to an authenticated path. The manifest stays open, ignores an `Authorization` that arrives and keeps `Cache-Control: no-store`.
- `intermediary.jwks-max-stale` (default 1h): bounds the use of the last intermediary JWKS while the issuer is unreachable; past it the answer is `503`. The JWKS is fetched outside any lock, one fetch at a time, and keys with `use` other than `sig` or a different `alg` are skipped.
- With `internal-jwt.header` other than `Authorization`, or with the intermediary check on, the 401 body on the MCP endpoint carries `reason`, so that the gateway can tell a refusal of the internal JWT from one of the intermediary's token. The default mode keeps the 5.0.0 body.
- `ManifestGenerator.CONTRACTS_VERSION` is read from the mcp-contracts jar on the classpath (release part of its version), 9.0.0 for this line.
- Contracts 9.0.0 (BOM, starter, test module): the `header-name` vectors run in the tests.

Connector receiver mode. `receiver-mode` stays `native` by default and a server on the starter is unchanged.

- `internal-jwt.receiver-mode: connector`: one process serves many foreign servers under `/s/<serverId>/` (`mcp`, `.well-known/mcp-manifest`, `.well-known/mcp-policy-data`,
  `.well-known/mcp-connector-config`), with the order of answers of the contracts (`404` for a segment that is not a `ServerId` and for everything at the origin, open manifest only at the exact path,
  `401`, the configuration path, `409 config_missing`, `503 connection_not_approved`, `409 policy_data_stale`). See the README section on the receiver mode.
- `ConnectorRegistry` (interface the application implements: configuration held, approval of the connection, manifest, accept and remove a configuration) and `ConnectorPolicyData` (policy
  data per `serverId`, the gate of `PolicyDataGate.decideWithoutPolicies`). `InternalJwtFilter` takes both in a new constructor.
- `aud` is checked against the `serverId` of the path (`RequestBinding.pathServerId`); purpose `connector-config` and the `prompt` claim (`prompt_missing`, `prompt_not_allowed`, `prompt_mismatch`
  in `InternalJwtRejection`); `ReceiverMode.CONNECTOR`. `RequestBinding` gets `promptName` and `pathServerId` (the five-argument constructor stays).
- In this mode no `server-id` is required, and the single-server manifest and policy beans are not created.
- `AuditLogger.authenticationDenied(serverId, ...)` writes the event for the server the request was addressed to.
- Tests: 125 jwt vectors (20 new), the 13 `receiver` vectors of `connector-config` through the filter, the 34 `policy-data-gate` vectors (receiver mode `connector` and `adapter` through `decideWithoutPolicies`).

Limits, admission budget and the client check.

- `ConnectorLimits` (`fitsBudget`, `admit`, `Budget`, `ServerLimits`) and `ConnectorAdmission` (live counters, `Permit`): the limits per server and the admission budget of a connector process. The 8 `connector-limits` vectors run in the tests.
- The sidecar of an adapter keeps `allowedClients` and `allowedAgentClients` with the revision (`AdapterPolicyData`), answers `409 policy_data_stale` for a `tools/call` without current data, and refuses a client outside the list that fits the token as `access_denied` (audit reason `policy_forbid`) before the tool runs.

Agent clients. The starter already judged a call with `pty` (`agent` or `delegated`) by `allowedAgentClients` and a call without it by `allowedClients` (5.0.0); the gateway of
this wave sends the field and puts `pty` in the internal JWT, and nothing changed in the starter for it. New tests only:

- `PolicyDataAgentClientsTest` (test module) pushes the policy data in the shape the gateway sends (the field, an empty array, the field left out for a manifest below 8.0.0) over
  `POST /.well-known/mcp-policy-data` and judges each over `tools/call`: a listed agent passes, an unlisted agent and a human from the agent list are refused, humans keep passing.
- The same test pushes the gateway's document and checks a delegated call (agent in `azp` and `act`): a listed agent acting for a person passes, an unlisted one, a client of the
  human list and an empty list are refused.

## 5.0.0 - 2026-11-25

Receiver of `mcp-contracts` 8.0.0 (CC-258 ... CC-266). A **major** change (5.0.0): record constructors and enums of public types change, a server can now refuse to start, and contracts 8.0.0 is
itself a major release.

Operators, upgrade order (CC-260): the gateway and the credential broker that understand 8.0.0 first (emission of the new claims off), then the servers built on
this starter (and the template and the adapter sidecar), then emission. The gateway sends `resource`, `pty`, `act` and `allowedAgentClients` to a server only when its approved manifest
says `contractsVersion` 8.0.0 or newer, so a server still on the old starter keeps working and gets none of them; to a server that cannot take them the gateway
sends no call and the audit reason is `contracts_version_unsupported`. Roll the servers one by one, pull the manifest again after each (the new field is not part of any
`definitionHash`, so no tool goes back to approval). Until the gateway lists an agent client in `allowedAgentClients`, every agent call is refused with `access_denied`.

What changed:

- Contracts 8.0.0 (BOM, starter, test module): 95 jwt vectors, all `policy-data-gate` vectors (the two of the gateway's revision rule are counted, not run), 7 resource-checks vectors.
- Internal JWT (CC-260): `resource` is accepted at `resources/read` only and must equal `params.uri` (`resource_missing`, `resource_not_allowed`, `resource_mismatch`; never together with `tool`,
  which the schema refuses); at the broker's resolve it may replace `tool`. `pty` (`agent`, `delegated`) and `act` (`{sub, azp}`, exactly with `delegated`) are validated by the schema.
  A token without `pty` is a human and behaves as before.
- Who may call (CC-266): the policy data has an optional `allowedAgentClients` (absent is empty). A token without `pty` needs its `azp` in `allowedClients`, a token with `pty` needs it
  in `allowedAgentClients`; neither list accepts the other's clients (`PolicyData.allows(client, principalType)`).
- `CallerContext` gets `principalType`, `actorSub`, `actorClient`; the Cedar context of a call gets `principalType` (`user`, `agent`, `delegated`) and `actor` (CC-263), so a server policy may
  forbid agents; audit events carry `principalType`, and `actorSub` and `actorClient` for `delegated`, never for a human (CC-264). The platform policy `agent-no-destructive` and
  `maxRisk` of an agent are enforced by the gateway.
- The manifest carries `contractsVersion: "8.0.0"` (CC-258, `ManifestGenerator.CONTRACTS_VERSION`).
- The server serves tools only until the starter wraps resources and prompts (CC-259; until then the gateway sends a server none of these methods). After the token is verified,
  `resources/*`, `prompts/*`, `completion/*` and `logging/*` get JSON-RPC `-32601` (a notification gets 202) and never reach the MCP transport (before, they passed the gate as `OTHER`).
  `UnservedPrimitivesCheck` stops the server when a `Sync*Specification` bean or a list of them exists, a resource or prompt is listed, or `resources`, `prompts` or `completions` is declared.
  `logging`, which MCP SDK 2.0.0 declares itself, is removed from the declaration at startup (by replacing a private field; a test pins the SDK version).
- `mcp-platform-test`: `PolicyDataEndpoint.allowedAgentClients(...)` (default none, and the field is always pushed) and `PolicyDecisions.allowedAgentClients(...)`; `PolicyDecisions.decide` checks the client against the list that fits the caller's `principalType`; tokens with the new claims come from `Token.extraClaim`.

Also in this release:

- OpenTelemetry tracing, off by default: `MCP_OTLP_ENDPOINT` (the OTLP/HTTP traces URL, with the path) turns it on and sets the exporter endpoint
  (`PlatformDefaultsEnvironmentPostProcessor`; `management.tracing.export.enabled` and `management.opentelemetry.enabled` follow it, and a server's own
  value wins; `management.tracing.enabled` is ignored by Spring Boot 4). The server continues the W3C `traceparent` / `tracestate` of the gateway's call and exports spans with method, route, status and
  exception class only, never tokens, headers, bodies, tool names or arguments, exception messages or stack traces, or the query of a URL (README, "Tracing"). The starter now depends on
  `spring-boot-starter-opentelemetry` without `micrometer-registry-otlp`; baggage, OTLP log export and Redis and scheduled-task spans are off.
  No contract entry: `traceparent` is a standard optional header that the C14 receiver ignores unless tracing is on; see the PR for the proposed note.

### Migracja serwera

1. Rebuild against the BOM: it manages `mcp-contracts` 8.0.0 (`mcp-cedar-entities`, `mcp-manifest`, test vectors). Our own servers (jira, confluence, gitlab, servicedesk, opensearch, template, adapter)
   use none of the changed types and need only the rebuild.
2. Public API that changes (a recompile is needed, binaries compiled against 4.x are not safe):
   - `CallerContext` has three more components (`principalType`, `actorSub`, `actorClient`) and validates them in its constructor; the 8- and 10-argument constructors stay.
   - `PolicyData` has one more component (`allowedAgentClients`); the 5- and 6-argument constructors stay.
   - `RequestBinding` has two more components (`resourceUri`, `unsupportedFamily`); the 3-argument constructor stays. Its `Kind` enum gains `RESOURCE_READ`, `RESOURCE_LIST` and `UNSUPPORTED`,
     and `TOOL_SCOPED` takes exactly one of `tool` and `resource`. `InternalJwtRejection` gains `RESOURCE_MISSING`, `RESOURCE_NOT_ALLOWED` and `RESOURCE_MISMATCH`. An exhaustive `switch` over
     these enums in server code needs the new cases, and one compiled against 4.x throws `MatchException` on a new constant.
3. A server that registered a resource, prompt or completion specification (`Sync*Specification`, also in a list), or set `spring.ai.mcp.server.capabilities.resource`, `.prompt` or `.completion`
   to `true`, no longer starts. Remove it until the starter registers resources and prompts itself.
4. To use agents, the administrator lists their clients in `allowedAgentClients` at the gateway; a server needs no setting.

## 4.1.0 - 2026-11-19

Wydanie **minor** z poprawkami po audycie bezpieczeństwa z 2026-11-13 (L-04 ... L-13) i przejściem na `mcp-contracts` 7.2.0 (CC-250, CC-252 ... CC-257).
Publiczne typy i właściwości konfiguracji bez zmian; serwery nie muszą nic zmieniać (nowa właściwość `session.idle-timeout` ma wartość domyślną).

- Contracts 7.2.0 (BOM, starter and test module). Vectors added after 7.0.0 pass (CC-250); the vector-count check of
  `AuthenticationAuditVectorsTest` is a floor (CC-250).
- CC-253: `McpErrorMapper` keeps `registerUrl` in a mapped `confirmation_required`; the README states that the gateway builds every tool error link and ignores the one from the server.
  CC-257 (TOTP confirmation for `UPDATE` tools) is gateway behaviour and changes nothing the starter validates.
- Internal JWT: the token-only checks run before the request body is read (L-12); the `jti` is kept until the end of the last accepted second (L-05); the request path in the
  rejection log line is cleaned and bounded (L-04); the keyless refusals have their own per-second budget like `missing_token` (L-13).
- `dev` profile: a request with a non-loopback `Host` or `Origin` is refused before the JWT check (L-10). `LocalGateway` is documented as meant for single-user machines (L-11).
- MCP sessions idle longer than `session.idle-timeout` (default 1h) are closed (L-06).
- Tool errors: a `ToolErrorMapping` that throws or returns null is skipped and the built-in rules decide, and a failing audit write is logged while the caller still gets the
  sanitized C10 error (L-07). Elements of `List<ToolCallback>` beans go through the audit decorator; the same tool declared in a list and in a provider stops the start as a duplicate (L-08).
- Grant-first probe of resource policies takes integral numbers and every list element it resolves, as the entity builder does (L-09).

## 4.0.0 - 2026-11-09

Serwery dynamiczne: lista systemów, serwerów i typów zasobów przestaje być wiedzą startera. Polityki serwera leżą w jego jarze, dane
administratora (mapowanie grup, dozwoleni klienci, nadpisania) serwer pobiera od gatewaya po mTLS, a zatwierdzenie polityk
(`approvedPoliciesHash`) jest warunkiem, żeby serwer w ogóle decydował. Wydanie **major**. Kontrakty `mcp-contracts` 7.0.0 (CC-229 ... CC-237).
Kontrakty 7.0.0 usuwają `mcp-policy-bundle`: starter nie zależy już od paczek polityk, ich kluczy ani katalogu stanu.

- CC-249 (English entry; the bullets below on the policy data client and mTLS are superseded by it): the gateway connects to the server by
  address and pulls and pushes everything itself, the server connects to nothing of the platform but the public JWKS of the gateway.
  - Added: `GET /.well-known/mcp-manifest` (the manifest the build produces; 503 until it is built) and `POST /.well-known/mcp-policy-data`
    (C14), both at the origin. The policy data pushed by the gateway replaces what the server holds only with a strictly newer revision; the answer is
    `{revision, accepted, gate}`. The fail-closed gate answers `409 policy_data_stale` with `heldRevision` and `requiredRevision` (`PolicyDataStaleFilter`,
    right after the JWT filter, ahead of every other refusal), following `PolicyDataGate.decide(ownHash, held, prv)`; reason `policy_data_unavailable` is now `policy_data_stale`.
  - The internal JWT claim `use` (`call`, `policy-data`) is checked for every request, after the one-time `jti`: a mismatch is
    `401 wrong_purpose`, before the variant and the tool are looked at. The 401 body carries the `reason` on the policy data path only. 75 jwt vectors pass.
  - `GET /.well-known/mcp-manifest` is served without authentication: `InternalJwtFilter` skips it (exact path, `GET` only) and ignores an `Authorization` header. There is no purpose `manifest`, no `aud: mcp-pending` and no marker file in `MCP_STATE_DIR`; `aud` must equal the server id for every request that is checked, and the policy data and MCP endpoints stay strictly authenticated. Nothing in the starter depends on the `Host` header (a request addressed by name or by IP works), and the self-signed
    certificate needs no `Host` match on the server side (`ManifestTest`, `PolicyDataNotPushedTest`).
  - TLS of the server port from `MCP_TLS_KEYSTORE` with `MCP_TLS_STORE_PASSWORD`, or `MCP_TLS_CERT` and `MCP_TLS_KEY`, or `MCP_PLAIN_HTTP=true`; otherwise
    a self-signed certificate (EC P-256, 10 years) is generated once into `MCP_STATE_DIR` (`/var/lib/mcp/state`, `tls/server.crt`, `tls/server.key`) and reused.
    The start logs `event=tls_certificate source=<generated|pem|keystore> fingerprint=sha256:<hex over the DER>`, the format of `CertificateFingerprint`, so the author
    can compare it with the portal. No client certificate is asked for on the port.
  - The one-time `jti` store is the bounded memory of the process by default (entries end with the token), Redis only when `MCP_REDIS_HOST` is set. The key of paging cursors is generated once into the
    state directory unless `MCP_PAGING_CURSOR_KEY` is given; several instances need both Redis and an explicit key. `MCP_GATEWAY_JWKS_URI` is the public https JWKS of the gateway.
  - `mcp-platform-test`: `TestGateway` pushes the policy data (`PolicyDataEndpoint.attach`, `push`, `pushTo`; a listener attaches the server of a Spring test when its web server
    starts), mints tokens with `use` (`Token.use`), serves the JWKS at `/.well-known/mcp-jwks.json`; `LocalGateway` pushes to the server at the origin of `--upstream`
    every 3 s and repeats a call answered `409 policy_data_stale` once after a push.
  - `manifest.internal-url` is optional and informational. `server.ssl.client-auth` is refused.
  - Removed: the policy data pull client (`PolicyDataClient`), `GatewayTls`, `policy-data.*` (`MCP_GATEWAY_POLICY_DATA_URL`, `MCP_GATEWAY_TLS_NAME`), `mtls.*` and the check of the
    gateway client certificate (`client_certificate_rejected`), `internal-jwt.jwks-ssl-bundle`, `GET /mcp-manifest`. The removed settings stop the start with a pointer to this entry.
    Java API: `InternalJwtFilter` constructors lose the client certificate arguments, `PolicyEngine.create(policies, meters)`, `PolicyEngine.accept(data)`, `PolicyDataGate.Decision` reasons.

- Polityki z jara serwera: `src/main/resources/mcp/policies/` (`schema.cedarschema`, `*.cedar`, `resource-types.json`). Starter ładuje je i waliduje
  przy starcie (`PolicyFragments.validateFragment`, ten sam test co w gatewayu przy rejestracji) i przy generowaniu manifestu; serwer z niepoprawnymi
  plikami nie startuje, a komunikat wylicza wszystkie powody.
- Manifest: `resourceTypes`, `policies` i `policiesHash` (nad `{policies, resourceTypes}`); `definitionHash` bez zmian. Adapter (`receiver-mode: adapter`)
  nie ma żadnego z nich (`source: adapter`, `resourceTypes: []`, wpisy narzędzi bez ryzyka i akcji).
- `PolicyBundleClient` i część paczkowa `PolicyEngine` zastąpione klientem `GET /internal/v1/policy-data` po mTLS z certyfikatem własnym serwera
  (`policy-data.url`, `tls-name`, `ssl-bundle`), z odpytywaniem przez `ETag` i `If-None-Match`. Bramka `PolicyDataGate` z kontraktów: wywołanie jest
  oceniane tylko przy załadowanych danych, zatwierdzonym `policiesHash` własnych polityk i poprawnych nadpisaniach; inaczej `upstream_unavailable`
  z powodem `policy_data_unavailable`, `policies_not_approved`, `policies_differ` albo `overrides_invalid`. Rewizja to licznik: starter nie przyjmuje
  rewizji nie wyższej od trzymanej. `prv` nowsze od danych: odświeżenie przed oceną (jedno żądanie na rewizję, czekanie najwyżej `read-timeout`, 3 s pamięci nieudanego żądania), a gdy odpowiedź nie jest
  dość nowa, odmowa. Nowsza rewizja z niepoprawnym dokumentem to migawka odmawiająca wszystkiego. Bramka zwraca migawkę, którą wywołanie decyduje we wszystkich krokach.
  Poza `dev` połączenie z gatewayem zawsze używa certyfikatu własnego serwera (bez SSL bundle start się nie udaje); polityki czytane tylko z korzenia classpath klasy `@SpringBootApplication` (moduł albo biblioteka z `mcp/policies` to odmowa startu).
- Zestaw polityk serwera: wygenerowane polityki platformy dla zadeklarowanych typów (`PlatformServerPolicies`: dane `restricted` przez klasyfikację typu
  i rodziców, konto serwisowe poza zakresami użytkownika), fragment serwera i nadpisania, scalone przez `PolicyFragments.merge` (powtórzone `@id` to błąd).
  Dozwoleni klienci (`azp`) sprawdzani w kodzie przed Cedar. Serwer powtarza decyzję gatewaya o `call` (polityki platformy z kontraktów, `Tool` z własnego manifestu) na tej samej migawce, co reszta wywołania (obrona w głąb).
- `@ToolRisk(additionalGroup = "mcp-<system>-<sufiks>")` (CC-242): grupa wymagana oprócz grupy wynikającej z ryzyka; trafia do manifestu i do `definitionHash`,
  serwer egzekwuje ją przy każdym wywołaniu (`ToolDescriptor.withAdditionalGroup`), niepoprawna wartość zatrzymuje start. `RiskClassifiedTool#additionalGroup()` dla ręcznych wywołań.
- Naprawa: `PlatformPresenceCheck` (i `DevProfileGuardAssertions`) w trybie `receiver-mode: adapter` nie wymaga `policyEngine` i `resourcePolicy`, których adapter nie definiuje
  (`PlatformPresenceCheck.requiredBeans(environment)`); wcześniej sidecar adaptera nie startował. Test `AdapterModeStartTest` uruchamia prawdziwą aplikację w trybie adaptera.
- Zakresy, których nie da się użyć (typ spoza deklaracji, część lokalna niezgodna z `scopePattern`), są pomijane i zgłaszane (`event=policy_data_scope_ignored`).
- Zmienione: `CallerContext.policyRevision()` jest `long` (claim `prv` to licznik), `AuditLogger.policyDenied` przyjmuje `Long`.
- Usunięte: `MCP_POLICY_*` i całe `aiwcorpo.mcp.platform.policy.*` (klucze, `state-dir`, `allow-test-keys`, nadpisania paczkami); pozostawione w konfiguracji
  zatrzymują start z odesłaniem do `policy-data`. `ResourcePolicy` nie ocenia `Action::"call"`. `GrantProbe` (tabela typów pięciu systemów) i lista
  `ResourceType` w `ResourceRefs`. `PlatformConfigurationGuard` nie zna listy systemów: `server-id` to `mcp-<SystemId>` według wzorca z kontraktów.
- Pomocniki zasobów bez wiedzy o systemach: `QueryScope.of(constraint, types)`, `narrowedTo(containerType, ids)`, pomocniki JQL, CQL i OpenSearch
  działają na idach dowolnego typu zakresu (serwer używa tych dla swojego systemu); `Scopes.pathPrefixes` i `Scopes.dashPrefixes` z `mcp-cedar-entities`.
  `ResourceResolver` ma opcjonalne haki: `probe(id)`, `scopeTypes()` z `probeOutsideScopes(id)` i `hidesFailureForServiceAccount()`.
  `@ArgumentLimits(resourceType = "Jira::Issue")` bierze `idPattern` z deklaracji; `contractPattern` czyta już tylko definicje, które zostały w `common.schema.json`.
- `mcp-platform-test`: `PolicyDecisions` (test decyzji polityk serwera w zwykłym JUnit), `PolicyDataEndpoint` (`TestGateway.policyData()`) zamiast `PolicyRepository`.
  `TestGateway` i `LocalGateway` serwują `/internal/v1/policy-data` z konfigurowalnym mapowaniem, klientami i nadpisaniami oraz z `approvedPoliciesHash`
  liczonym z polityk serwera pod testem. `LocalGateway`: opcje `--scope-mapping`, `--allowed-clients`, `--policies-dir`; typ poświadczenia domyślnie `user-secret`.
  `TestGateway.Token.policyRevision` przyjmuje `long`. `PolicyEngine.fixed(policies, data)` daje silnik bez gatewaya.
- `LocalGateway` w `mcp-platform-test` (jar z klasyfikatorem `local-gateway`) i `TestGateway.start(serverId, port)` z 3.1.0-SNAPSHOT wchodzą do tego wydania.

### Migracja serwera

1. Zależności: BOM 4.0.0 (zarządza kontraktami 7.0.0); usuń `mcp-policy-bundle`, jeśli był zależnością.
2. Dodaj `src/main/resources/mcp/policies/`: `schema.cedarschema` z jedną przestrzenią własną (wzór: `cedar/examples/systems/jira` w `mcp-contracts`),
   `*.cedar` z akcjami `<Przestrzeń>::Action::"read"` itd. i `resource-types.json` z deklaracjami (`idPattern`, `scopePattern`, `earlyScopeCheck`,
   `classification`, rodzic). Każdy typ ma `scopes: Set<ResourceScope>`. Reguł `restricted` i konta serwisowego nie piszesz: generuje je starter.
3. Resolvery: zwracaj `scopes` zasobu i kontenerów (`ResolvedResource.withScopes`, `Scopes.id`, `Scopes.pathPrefixes`, `Scopes.dashPrefixes`); to, co robił
   builder (prefiksy ścieżek GitLaba, prefiksy indeksów, przodkowie stron Confluence, `inheritedClassification`), liczy resolver serwera. Haki `probe`,
   `scopeTypes` i `hidesFailureForServiceAccount` zastępują `GrantProbe`, jeśli typ ich potrzebuje.
4. Konfiguracja: usuń `aiwcorpo.mcp.platform.policy.*` i `MCP_POLICY_*`; dodaj `policy-data.url` (https poza `dev`), `policy-data.ssl-bundle` albo
   `server.ssl.bundle` (certyfikat własny serwera: CN to `serverId`) i w razie potrzeby `policy-data.tls-name`.
5. `@ArgumentLimits(contractPattern = "JiraIssueKey")` zamień na `@ArgumentLimits(resourceType = "Jira::Issue", maxLength = 16)`; usunięte definicje
   `Jira*`, `Confluence*`, `GitLab*`, `OpenSearch*`, `ServiceDesk*` z kontraktów nie istnieją.
6. Wdrożenie: nowe polityki i deklaracje zmieniają `policiesHash`; serwer odmawia wywołań (`policies_not_approved`, `policies_differ`), dopóki administrator ich
   nie zatwierdzi w gatewayu. Zarejestruj manifest (`manifest.output-file`) przed ruchem.
7. Testy: `TestGateway` serwuje dane polityki i zatwierdza hash polityk z classpath; token testowy ma `prv` równe rewizji startowej. Testy polityk bez Springa:
   `PolicyDecisions.fromResources()`. Token testowy nie musi już mieć grupy narzędzia (`mcp-<system>-read`): o `call` decyduje gateway.

## 3.0.0 - 2026-11-04

Pierwsze wydanie stabilne; kod jak w 3.0.0-beta-14 (kontrakty `mcp-contracts` 6.3.2), zmieniona jest tylko publikacja.

- Artefakty trafiają do Maven Central (grupa `pl.aiwcorpo.mcp`), nie do GitHub Packages; konsument nie potrzebuje wpisu repozytorium ani tokenu.
- Metadane POM dla Central (opis, `developers`, `scm`, `issueManagement`), profil `release` (jary sources i javadoc, podpis GPG).
- Workflow wydania podpisuje i wysyła pakiet do Portalu Central w jobie bez narzędzi budowania; `ci.yml` nie używa sekretów.

## 3.0.0-beta-14 - 2026-11-03

- Kontrakty `mcp-contracts` 6.3.2 (CHANGELOG 6.3.0, 6.3.1, 6.3.2, sekcje ws-02).
- CQL kończy się `AND type = page` (CC-219); wektory `query-rendering/` (27) przechodzą.
- `ReceiverMode` (`internal-jwt.receiver-mode`, `native` albo `adapter`, CC-226): serwer natywny odrzuca `mcp_risk` i `mcp_action` jako `invalid_claims`;
  sidecar adaptera odmawia `tools/call` bez nich (`classification_missing`), wystawia je w `CallerContext.mcpRisk()` / `mcpAction()`, a wartość inną niż
  `READ_ONLY` loguje i liczy. Wektory `jwt/` (66) z `receiverMode` przechodzą.
- `decision` w zdarzeniu `authentication` jest opcjonalne w kontrakcie; starter nadal je zapisuje. Katalog `audit-events/` ma 128 wektorów.

## 3.0.0-beta-13 - 2026-11-03

- `CursorCodec`: kursor jest szyfrowany i uwierzytelniany (AES-256-GCM), nie tylko podpisany. Klucz z `paging.cursor-key` przez
  HKDF-SHA256 z `server-id` jako kontekstem, losowy nonce, dane uwierzytelniane to `sub`, narzędzie i odcisk zapytania. Ładunek
  (np. wartości sortowania ukrytego trafienia) jest nieczytelny dla klienta. API bez zmian; każdy zły kursor to nadal ten sam `invalid_argument`.

## 3.0.0-beta-12 - 2026-11-03

Zmiany zgodne z beta-11 (podbicie wersji); poprawki po przeglądzie beta-11.

- `PageFiller`: dopełnianie strony kolejnymi stronami systemu do żądanego rozmiaru (z limitem odczytów), żeby krótka strona z
  `nextCursor` nie zdradzała ukrytych elementów; `Filled.exhausted()` mówi o wyczerpanym limicie.
- `CursorCodec`: podpis obejmuje `server-id` (nowy konstruktor, stary zostaje), kodowanie kursora jednoznaczne (bez `=` i bez
  niezerowych bitów dopełnienia), `NullPointerException` z komunikatem dla `null` w `tool`/`fingerprint`, ostrzeżenie o losowym kluczu
  dopiero przy pierwszym wydanym kursorze.
- `CapabilityProbeRunner`: sonda nie jest uruchamiana ponownie, dopóki poprzednie wywołanie trwa; po jednym wątku roboczym i
  harmonogramu na sondę; `start()` jednokrotne.
- `ProductVersion`: składnik powyżej 9999 nie jest wersją (`9.12.34567` jest puste, nie `9.12.0`).
- Workflow wydania: job `verify` bez środowiska i bez prawa zapisu, `publish` z `packages: write` i środowiskiem `release`, `sbom` z
  `contents: write` dołącza SBOM do wydania GitHub; limity czasu i `concurrency`; obraz CI po digeście; wersja pluginu help.
  Tag `v3.0.0-beta-11` nie służy do publikacji przez Actions.

## 3.0.0-beta-11 - 2026-11-03

- Kontrakty `mcp-contracts` 6.2.1 (6.0.0 ... 6.2.0 bez zmian w kodzie startera; 6.2.1 to pakowanie i licencja).
  Katalog `audit-events/` ma 125 wektorów (dochodzą zdarzenia brokera); schemat zgadza się ze wszystkimi.
- `CursorCodec`: kursor HMAC-SHA256 związany z `sub`, narzędziem i odciskiem zapytania, ważny 15 minut, jeden stały
  tekst odmowy (`invalid_argument`). Właściwości `aiwcorpo.mcp.platform.paging.*`.
- `PagedResult<T>`: wspólny kształt dużego wyniku (`items`, `nextCursor`, `truncated`, `omitted`), bez `total` i bez liczników
  elementów usuniętych przez politykę. `ToolOutputSchemas` podstawia argumenty typu rekordów generycznych, więc taki wynik
  dostaje `outputSchema`.
- `CapabilityProbe`, `Capabilities`, `BackendCapabilities`, `ProductVersion`: sonda wersji systemu przy starcie i okresowo,
  tryb `degraded` dla nieznanej wersji (serwer wstaje, zestaw cech zachowawczy), log, metryka `mcp_backend_capability`,
  szczegół zdrowia `backendCapability`. Właściwości `aiwcorpo.mcp.platform.capability.*`.
- README: projektowanie powtarzalnych narzędzi `UPDATE` (CC-204), duże wyniki, wersje systemu, instalacja z GitHub Packages.
- Licencja Apache-2.0 (`LICENSE`, `NOTICE` także w `META-INF` każdego jara), `distributionManagement` na GitHub Packages,
  workflow wydania `.github/workflows/release.yml` (SBOM CycloneDX), `SECURITY.md`, `CONTRIBUTING.md`.
- `ci/run.sh` sam szuka JDK 25 (bez ścieżek Homebrew w skrypcie), działa w bash 3.2.

## 3.0.0-beta-10 - 2026-10-31

- Kontrakty 5.1.0: token bez `vs` i `vsc` (401 `invalid_claims`), `Caller` bez serwera wirtualnego, `QueryConstraint(resourceType, granted)`,
  zdarzenia audytu bez `virtualServer`.
- `ci/run.sh` jako jedyny punkt wejścia CI (`verify`, `hygiene`, `release`) z nakładkami GitLab, Jenkins i GitHub Actions.

## 3.0.0-beta-9 ... beta-6 - 2026-10-29

- beta-9: sonda strony lub zgłoszenia bez zakresów leży wewnątrz linku, więc link tylko zawęża; błąd resolvera konta serwisowego
  to `upstream_unavailable` z ostrzeżeniem.
- beta-8: grant dla stron i zgłoszeń z polityki albo zakresu; `ignore_unavailable` w `_resolve/index`.
- beta-7: kontrakty 4.1.0, nagłówek `X-MCP-Credential-Type` sprawdzany przed Cedar; typ domyślny to pierwszy z
  `accepted-credential-types`.
- beta-6: kontrakty 4.0.0, klucze `dev-` tylko w trybie dev, `context.credentialType` z konfiguracji, `StructuredQuery` z
  normatywnych list pól i operatorów.

## 3.0.0-beta-5 ... beta-1 - 2026-10-28

- Polityki zasobów: `@ResourceRef`, silnik paczek polityk (Ed25519, ETag, ostatnia poprawna), `ResultFilter`, `QueryScope`,
  manifest C6 i `GET /mcp-manifest`; profil `devstack`.

## 3.0.0-alpha-14 ... alpha-1 - 2026-10-27 ... 2026-10-28

- Model "serwer za gateway'em": wewnętrzny JWT (C2), poświadczenie backendu (C3), audyt (C8), błędy narzędzi (C10),
  higiena tekstu i `UntrustedText`, limity argumentów, profil `dev`, `mcp-platform-test`.
- Usunięte z 2.x: `OidcIdentityResolver`, `ToolGuard`, `ConfirmationService`, `guard-policy.yml`.
