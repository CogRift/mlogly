# ADR-0014: Declarative effect manifests and safe-point join algebra

**Status: PROPOSED. Compiler-side manifest/effect pipeline is not yet implemented.**

## Context

The compiler must reason about replay safety, externally visible effects and safe-point placement without hardcoding every built-in or library block ID in compiler logic.

## Proposed decision

- Each IDE block family publishes a versioned manifest with blockManifestVersion and effectSchemaVersion.
- Primitive block entries declare lowering, input/output types, effectClass, safePointAfter, serializability, required capabilities, cost model and replay policy.
- The v1 effect classes are pure, readOnly, idempotentWrite, nonIdempotentWrite, blocking and throws.
- Composite operations carry normalized effectClasses[] derived by the versioned effects.join.table.
- nonIdempotentWrite dominates idempotentWrite for replay classification; blocking and throws remain orthogonal traits.
- safePointAfter is one of always, afterCommit, never or conditional. Yield Inserter proves the candidate against CFG, liveness, effects and exception regions.

## Trade-offs

- Cost: manifest/schema compatibility and join algebra must be versioned and validated.
- Benefit: new blocks/families can be added without modifying compiler passes.
- Cost: conservative defaults may restrict optimization or replay.
- Benefit: failover, Yield Inserter and Splitter consume the same effect facts rather than divergent heuristics.

## Acceptance gate

Require join algebra property tests, manifest compatibility tests, effect preservation through L4, replay classification tests and safe-point tests for branches, loops, recursion and try/catch.
