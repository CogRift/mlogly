# Mindustry command registry

## Source of truth

Active game/mod is authoritative for all supported MLOG commands and serialization keys; argument names, arity, parameter types and optionality; allowed enum values, numeric bounds, integer constraints and symbol references; processor-kind/capability compatibility; stateful semantic preconditions and validation; current program instruction limit and throughput/capability profile.

IDE must not ship a permanent hand-maintained production command table. Test fixtures can exist for unit tests/offline UI but must display fixture version and cannot certify deployment.

## Provider contract

Registry core calls a provider interface. The minimal game-side mod/provider core and its test harness start in Phase 1, without modifying the built-in Logic Editor. The provider contract is implemented incrementally: early milestones expose version/capability identity and test endpoints, then the live command schema and command validation consumed by compiler work. The built-in Logic Editor bridge and invasive editor integration remain in the final ROADMAP phase.

Before the live provider exposes a required schema surface, compiler work may use fixtures or an explicitly marked temporary CLI adapter. Such data is test-only, carries an explicit fixture/version identity and cannot certify deployment. The production provider returns a complete schema revision and supports live validation of a command in target game context.

## Command descriptor

Stable command ID and native syntax/serialization key; display name/category; min/max arity and named argument list; argument IDs/names, requiredness, types and defaults; enum choices/ranges/allowed references; processor requirements and capabilities; side-effect class and output type; memory/link/variable restrictions; semantic constraints and validator revision; game/mod/API/schema identity.

Runtime variable types remain distinct from parameter-only types such as BuildingType, UnitType, Senseable, Target, Op and Comp.

## Mod parser schema registration

A mod that registers a parser in `LAssembler.customParsers` can publish its metadata through the public `com.cogrift.mlogly.agent.CommandSchemaRegistry` extension point. The registry does not register parsers or change their runtime behavior; it only binds typed metadata to an already active parser.

Each descriptor provides a stable lower-case `commandId`, owning `sourceModId`, native `syntaxKey`, display/category, min/max arity, ordered argument descriptors, required processor capabilities, schema revision, validator revision and an optional semantic validator. Argument descriptors carry stable names, parameter types, requiredness/default, enum values, numeric bounds and descriptions. Registration rejects duplicate IDs, invalid arity, invalid names, inconsistent defaults and invalid bounds.

During validateCommand, the provider also reads the parsed statement's declared public argument fields and checks enum membership, primitive types and numeric literal bounds. Non-literal expressions remain explicitly incomplete until a semantic validator can resolve them; argumentDiagnostics and argumentValidationComplete expose that distinction. A custom schema that references a missing statement field is rejected. The optional validator receives the original source plus a processor validation context (processor ID/kind and privilege). It returns machine-readable diagnostics. Capability mismatches and validator diagnostics make `validateCommand.valid=false`. When the schema is present but no semantic validator is registered, the provider explicitly returns `semanticValidationComplete=false`; native parser acceptance alone must not be mistaken for full semantic validation.

The v2 extension API also requires an explicit effect contract for custom commands: a non-empty subset of the closed ADR-0014 effect taxonomy, safePointAfter, replayPolicy, and an optional versioned instruction cost model. Unknown effect/cost facts remain unknown; they are never inferred from command names. Argument types are validated against a closed parameter-type catalog, including enum defaults and numeric bounds. The legacy registration constructor remains source-compatible but advertises effect and cost metadata as unknown.

A command parser with no registered descriptor remains `schemaAvailable=false` and `schemaComplete=false`. It is never upgraded to a complete schema by guessing from source text.

Example registration (call after the mod has registered its matching custom parser):

```java
CommandSchemaRegistry.register(new CommandSchemaRegistry.Descriptor(
    "example_build", "example-mod", "example-build", "Example build", "construction",
    1, 2,
    List.of(
        new CommandSchemaRegistry.Argument("target", "building", true, null,
            List.of(), null, null, "Target building"),
        new CommandSchemaRegistry.Argument("mode", "enum", false, "safe",
            List.of("safe", "fast"), null, null, "Build strategy")
    ),
    List.of("logic-processor"), "example-build-v1", "example-validator-v1", "void",
    new CommandSchemaRegistry.EffectMetadata(
        List.of("nonIdempotentWrite"), "afterCommit", "unsafe",
        new CommandSchemaRegistry.CostModel("example-cost-v1", 1, "estimated")
    ),
    (source, context) -> List.of()
));
```

The example validator is intentionally minimal; production mods should return diagnostics for world-dependent rules and unregister or replace their descriptor when their parser/schema version changes.

## Validation

1. Command identity and syntax.
2. Arity and required/optional arguments.
3. Expression output type vs argument contract.
4. Enum/range/integer/value restrictions.
5. Variable/link/object/memory symbol existence.
6. Cell/bank bounds and connection state.
7. Processor capability and privilege requirements.
8. Cross-argument/stateful semantics.
9. Game-side live validation.

Local editor validation is immediate and uses cached metadata. Game-side validation is authoritative for current world/mod context.

## Cache

Key fields: gameVersion, modSet/version, AgentApiVersion, commandSchemaVersion, processorProfileVersion and schemaHash. Store snapshot in IndexedDB with fetchedAt, provider identity, content hash and verification status.

Invalidate on any key/hash mismatch, provider rejection or version change. Offline mode can display a stale snapshot but must label it stale/unverified. It cannot certify deployment.

The same descriptor revision drives Toolbox sockets, compiler argument lowering and Agent API validateCommand. Schema changes invalidate dependent blocks, compiler caches and generated outputs.
