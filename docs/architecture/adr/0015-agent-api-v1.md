# ADR-0015: Namespaced Agent API v1 wire contract

**Status: PROPOSED. Candidate implementation exists; owner acceptance is pending.**

## Context

The IDE must integrate with a game-side Agent through a stable protocol while transports and operation sets evolve independently. Ad hoc HTTP endpoints and unversioned events make clients brittle and mutation retries unsafe.

## Proposed decision

- Requests, responses and events use a common versioned envelope with apiVersion, requestId, namespace-qualified op/event, payload and metadata.
- API operations are grouped under core, processors, commands, memory, objects, debug and build namespaces.
- core.getCapabilities advertises supported versions, operation names, limits, game/mod versions and provider schema. It describes actual provider/game capabilities; it does not require a wall-clock `@second` source or a special processor-yield instruction. Language wait/Yield semantics remain governed by ADR-0011.
- HTTP/JSON is the MVP request/response transport; WebSocket carries events/subscriptions using the same API version.
- Every mutation requires idempotencyKey. Mutation timeout is ambiguous and must be resolved using operation status before retry.
- Events carry monotonic sequence numbers; gaps and backpressure are explicit.
- Command validation and effect/cost metadata come from the active game/mod command registry.
- Scoped authentication, loopback binding, Origin validation, capability authorization and mutation audit are mandatory baseline protections.

## Trade-offs

- Cost: explicit envelopes, schemas, capability negotiation and operation-status storage add protocol and server complexity.
- Benefit: clients can discover optional operations, reject incompatible versions and retry mutations safely.
- Cost: sequence retention and backpressure require bounded server resources.
- Benefit: live trace/state streams can reconnect without silently losing events.

## Current verification coverage

The game-side provider now publishes request, response and WebSocket event JSON Schemas under `src/main/resources/agent-api/v1`. Unit tests exercise valid and invalid envelopes; separate tests cover capability discovery revisions, custom parser schema API v2 type/effect/cost validation, duplicate/idempotent mutations, ambiguous timeout/retry, durable restart recovery, trace gaps and slow-client backpressure. The official Mindustry 160.5 headless test covers a constructed live world with two processor types, linked memory cell/bank operations, variable/lifecycle/object mutations, native build/patch preview+commit and debug trace, as well as HTTP/WS authentication, Origin rejection, subscribe/unsubscribe, native schematic exchange and a second-process idempotency replay. This evidence is not itself an ADR acceptance decision; all gate rows below must still be reviewed as a whole before changing status to ACCEPTED.

## Acceptance gate

Require JSON schema tests, capability discovery compatibility tests, idempotency/retry tests, timeout ambiguity tests, event-gap/backpressure tests, security tests and HTTP/WebSocket transport conformance before ACCEPTED.
