# Debug bridge and Agent API

## Role and transport

Agent API is the stable structured debugging/control contract. The browser communicates through a local CLI/Agent host API. HTTP is used for request/response; WebSocket is used for live trace/state/event streams. Compiler domain contracts and Agent API transport/service contracts remain separate.

The Mindustry mod that modifies the in-game editor remains deferred to the final ROADMAP phase. Agent API v1 can be implemented by the game-side Agent/runtime integration before the editor UI modification phase.

## HTTP operations — mandatory MVP

The following capabilities remain mandatory in MVP; namespace grouping does not reduce this list:

1. List processors and read processor state/capabilities/topology.
2. Read/write memory Cell and Bank.
3. Get/set processor variables.
4. Get/set supported provider-exposed object state.
5. Stop, pause, resume and restart processors.
6. Retrieve execution trace/history with bounded pagination.
7. Build/upload block/program structures to processors and inspect build outcome.
8. List all available commands and argument metadata.
9. Validate a concrete command against the active game/mod registry.
10. Create a debug session, negotiate capabilities and inspect long-running operation status.

## PROPOSED: namespaced Agent API v1 wire contract

**Status: PROPOSED.** This is the concrete transport-neutral wire contract. Its presence does not mean the Agent/mod implementation exists.

### Request envelope

```json
{
  "apiVersion": "1.0",
  "requestId": "uuid",
  "op": "commands.validateCommand",
  "payload": {},
  "meta": {
    "timeoutMs": 5000,
    "idempotencyKey": "required-for-mutations",
    "clientVersion": "ide-version",
    "sessionId": "optional-session-id",
    "target": "optional-processor-or-runtime-target"
  }
}
```

### Response envelope

```json
{
  "apiVersion": "1.0",
  "requestId": "uuid",
  "status": "ok",
  "payload": {},
  "error": null,
  "meta": {
    "providerId": "provider-id",
    "gameVersion": "game-version",
    "modVersion": "mod-version",
    "schemaRevision": "schema-id"
  }
}
```

Allowed `status` values: `ok`, `error`, `partial`. On error, `error` contains `code`, `message`, optional structured `details` and `retryable`. A partial response contains the completed portion plus a structured operation/continuation identity.

### Event envelope (server → client)

```json
{
  "apiVersion": "1.0",
  "event": "debug.trace",
  "payload": {},
  "sequence": 123,
  "subscriptionId": "subscription-id"
}
```

Event sequence is monotonically increasing within its stream/subscription. A sequence gap is explicit; the client recovers retained events or requests a current snapshot. If retention has expired, the server declares an unrecoverable gap rather than silently pretending the stream is complete.

### Namespaces and operations

| Namespace | MVP operations | Extension operations |
|---|---|---|
| `core` | `ping`, `getCapabilities`, `getVersion`, `getOperationStatus` | `versionChanged` event, operation cancellation |
| `processors` | `list`, `getState`, `getVars`, `setVar`, `pause`, `resume`, `restart`, `stop` | `step`, `trace`, `getInstructionCount` |
| `commands` | `listCommands`, `getCommandArgs`, `validateCommand` | `subscribeCommandChanges`, `unsubscribeCommandChanges` |
| `memory` | `readCell`, `writeCell`, `readBank`, `writeBank` | `bulkRead`, `bulkWrite`, `watchMemory`, `unwatchMemory` |
| `objects` | `getState`, `getSchema`, `setState` for provider-exposed fields | property subscriptions and revision inspection |
| `debug` | `createSession`, `getState`, `getTrace` | `subscribeTrace`, `unsubscribeTrace`, `setBreakpoint` |
| `build` | `buildBlock`, `patchProgram` | `destroyBlock`, `buildProgram`, `patchProgram` |
| `schematics` | `inspectBase64`, `importBase64`, `exportBase64` | selection preview, batch import/export |

Namespace-qualified operation IDs use `<namespace>.<operation>`, for example `commands.validateCommand` or `memory.readCell`. The table defines namespaces and operation families; the versioned API registry supplies exact payload schemas and permission requirements.

Unknown operations return `UNSUPPORTED_OP` with `retryable=false`. A major version mismatch returns `UNSUPPORTED_API_VERSION` before partial mutation.

### Capability discovery

The client calls `core.getCapabilities` before using optional operations. The response declares:

- `supportedVersions[]`;
- `namespaces` mapping each namespace to operation IDs and request/response schema references;
- `limits`, including `maxTraceEvents`, `maxBulkRead`, `maxTimeoutMs` and `idempotencyTtlMs`;
- processor kinds and capabilities actually exposed by the active game/provider;
- `gameVersion`, `modVersion`, provider identity and schema revision;
- optional descriptive runtime-clock metadata, if exposed by the provider. When present, it describes rather than changes the language contract and identifies `@second` as a simulation clock with game-tick granularity that pauses with simulation.

The Agent API does not impose a separate wall-clock source or a target-specific Yield instruction. Mlogly waits use vanilla simulation-time `@second`; compiler-generated Yield uses ordinary vanilla MLOG control flow. The provider's capability list describes optional API/provider operations and actual game/processor features only; it does not redefine language execution semantics. A provider must not reject an otherwise compatible target because it lacks a wall-clock timer or a special Yield instruction. Cached capabilities are invalidated on provider/game/mod/schema changes, including `core.versionChanged`.

### Idempotency, timeouts and retry

The mutation journal persists in the mod config directory. It is bounded to 1,024 entries / 8 MiB with a five-minute retention window. Each mutation reservation is atomically saved before dispatch. Completed and failed operations survive provider restarts; any entry recovered in RUNNING state becomes ABORTED with `PROVIDER_RESTARTED` and is never executed again. A corrupt journal fails startup closed. Debug sessions remain ephemeral and must be recreated after restart.


- `meta.idempotencyKey` is mandatory for every mutating operation: memory writes, variable/object writes, processor lifecycle changes, build/destroy/patch and runtime state transitions.
- Provider stores completed write outcomes for at least the advertised `idempotencyTtlMs`; a duplicate key returns the original outcome and does not execute the mutation twice within that retention period.
- Read operations are naturally idempotent; a key is optional.
- A mutation timeout is an ambiguous outcome, not proof of failure. Client calls `core.getOperationStatus` using the same operation identity/requestId/idempotencyKey before deciding whether to submit another operation. Blind write retry is forbidden.
- `retryable=true` is reserved for explicitly transient failures. Validation, stale identity and unsupported-operation errors are not retryable without changing the request.
- When the provider cannot complete before `meta.timeoutMs`, it returns `TIMEOUT` or `partial` with an operation identity and progress; it must not silently discard a completed mutation.

### Backpressure and subscriptions

- Push subscriptions return a `subscriptionId`; closing a panel/client subscription requires the matching unsubscribe operation.
- On a sequence gap, client requests retained trace/event history. If retention has expired, the server reports the exact gap and earliest retained sequence/snapshot.
- Server backpressure returns `BACKPRESSURE`, `retryable=true` and `details.retryAfterMs`; client respects that delay.
- Rate limits return `RATE_LIMITED` with a retry hint.

### Mod command schema extension

Mods that already register an `LAssembler.customParsers` entry can register a typed descriptor with `CommandSchemaRegistry`. Descriptors include stable syntax identity, owner, category, argument types/defaults/enums/ranges, arity, processor capabilities, schema revision and an optional semantic validator. Parser registration remains owned by the originating mod. A parser with no descriptor remains schema-incomplete. If its descriptor omits a semantic validator, `validateCommand` reports `semanticValidationComplete=false`; native parser acceptance does not claim semantic completeness.

### Command validation

`commands.validateCommand` validates against the active game/mod command registry, not an IDE-hardcoded table. A successful response includes valid, normalized operation/arguments, effectClass or effectClasses[], effectSchemaVersion, effectMetadataAvailable, safePointAfter, replayPolicy, cost-model provenance and required capabilities. The v2 mod parser schema API validates parameter types, defaults, enum membership, numeric literal bounds and effect metadata. validateCommand returns typedArgumentValidationComplete, argumentValidationComplete and argumentDiagnostics; expression-valued numeric arguments remain incomplete unless the mod's semantic validator resolves them. Unknown native command effects remain explicitly unclassified; the whole-program assembler instruction count is labelled as such and is not represented as a per-command cost. Invalid responses identify `argIndex`, expected type and allowed values where applicable.

### Versioning, transport and security

- `apiVersion` uses major.minor. Major versions are incompatible; minor versions add optional fields or operations.
- Every request, response and event carries `apiVersion`. Provider rejects incompatible major versions before any partial mutation.
- HTTP/JSON is MVP request/response transport (POST `/api/v1/agent`); WebSocket uses the same logical event envelope for subscriptions.
- Core API semantics depend only on request/response and event abstractions, not HTTP/WebSocket internals.
- Local Agent authentication token is scoped, excluded from VFS/logs and authorized by namespace/capability. CLI host binds to loopback by default, validates browser Origin, audits mutations and does not expose arbitrary network proxy or unrestricted filesystem access. LAN use requires explicit pairing and transport protection.

## Existing domain contracts

### Memory and variables

Read/write requests identify processorId, either memoryId or linkName, and an address. The target must be an actual configured link of that processor; being on the same team and within link range is not sufficient. Bounds come from provider schema (Cell 0–63, Bank 0–511 in the current baseline). Writes report observed old/new values where supported.

Variables use stable symbol/native name and processor target. Native Object results return typed descriptors/session-scoped object IDs, never raw pointers. Get/set reports unsupported variables, non-writable symbols and stale object IDs.

### Object property schemas

`objects.getSchema` accepts `objectType` (`building` or `unit`) or a live `objectId`. `objects.getState` returns the same versioned `schemaRevision` plus a `properties[]` list with typed values and explicit `readable`/`writable` flags. The allow-list is pinned to Mindustry 160.5 and its revisions are advertised under `objectSchemaRevisions` in capabilities. Building exposes identity, block, tile, team and health fields plus writable `enabled`; Unit exposes identity, type, world position, team, health and rotation as read-only fields. Unknown native internals are never exposed through reflection. A field not explicitly marked writable is rejected even if the underlying Java object happens to have a public field.

### Object state

Object operations declare object identity, field/property and expected revision. Only provider-exposed writable properties may be modified. Stale revision and invalid field return structured errors.

### Processor control

Stop terminates execution but does not imply clearing memory. Pause suspends according to game-side capability; restart follows actual game semantics. API reports observed status only after game confirms it.

### Structured program patches

`build.patchProgram` applies a bounded list of line edits to a processor program. Patch previews include `previewSource` so clients can inspect the complete resulting program before commit. Payload:

- `processorId`, `expectedProgramRevision`
- `edits[]` entries: `startLine` (0-based), `deleteLineCount`, `insertText`
- optional `commit` (defaults to `false`)

Edits are interpreted against the original source, must be non-overlapping and have unique insertion points, and are applied bottom-up. The patcher preserves the source newline convention and final-newline bit. The resulting source is reassembled with Mindustry's active processor privilege level. Preview never changes processor state; `commit=true` requires an idempotency key and performs optimistic revision checking. Limits: 256 edits, 10,000 lines and the provider's 100,000-character source ceiling.

### Build block/program

Accepts a validated structured block/program representation and target processor. Result includes accepted/rejected, generated/normalized MLOG if available, required links, instruction count and diagnostics. **OPEN:** whether “build block” replaces full processor program or updates a bounded structure; destructive replacement semantics must not be assumed.

### Mindustry schematic Base64

Schematic operations use Mindustry's native `.msch` codec, not a Mlogly-specific container:

- `schematics.inspectBase64`: validates and decodes `payload.base64`, returning name, description, dimensions, tile count, block counts and SHA-256. It never writes to the schematic library.
- `schematics.importBase64`: accepts `base64`, optional `name`, and optional `commit` (default `false`). Preview is read-only. `commit=true` persists the native `.msch` file; it is a mutation and requires `meta.idempotencyKey`. Headless servers write atomically into Mindustry's configured schematic directory so the client can load it later.
- `schematics.exportBase64`: accepts either inclusive world-selection coordinates `x`, `y`, `x2`, `y2`, or a plain `libraryFile` filename ending in `.msch`; it returns native Base64 plus metadata and hash. Coordinates, selection dimensions and library path resolution are bounded before scanning or reading.

Provider limits are advertised through `core.getCapabilities`: 950,000 Base64 characters, at most 16 MiB of decompressed data, at most 128×128 imported dimensions / 16,384 tiles, and Mindustry's active `maxSchematicSize` (64 on the pinned 160.5 target) for world exports. Invalid alphabets, magic headers, unsupported format versions, oversized payloads, and malformed native schematics fail before persistence. The native Mindustry `Schematics.readBase64` / `writeBase64` methods remain authoritative for binary decoding and encoding.

### Trace schema

sequence, processorId, taskId, taskInstanceId/threadId, segmentId, programCounter/instructionIndex, tick/timestamp, commandId, eventType and optional memory/variable/object refs. Trace storage is bounded by an explicit user retention policy; dropped spans and backpressure are visible.


### Durable sampled trace history

The sampled event ring is persisted to `trace-history.json` in the mod config directory (5,000 events / 4 MiB), with atomic replacement and 250 ms background flushes. Sequence numbers continue across provider restarts; each event carries `providerInstanceId` so clients can identify the runtime generation. Abrupt termination may lose up to roughly one flush interval of recent samples. Debug sessions and live WebSocket subscriptions still expire on restart and must be recreated.
