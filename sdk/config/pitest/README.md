# Mutation-testing records — `sdk`

This file registers what the mutation ratchet accepts in this module and why: the arguments behind
each family label the accepted-baseline rows carry, the audited timeout set, and the measurements
behind the suite's mutator set. The rules it applies, from triage and relabelling to what an
acceptance or a timeout cause must argue, are sava-build's `HARDENING.md`; the task and option
surface is `hardeningHelp`; the counts are what `pitestSdkVerify` and `pitestSdkDebt` print. The
journal this registry replaced, with every dated pass, is `HISTORY.md` beside it, kept verbatim and
unmaintained; how prose is added here is in the repository's `AGENTS.md`.

Rows in `sdk-accepted.csv` read `class,method,mutator,STATUS # <family> # line N`. The arguments
below name classes, methods and branches, never source lines. Each family bullet ends with
"Covers", the members it was argued for.

## Suite

The `hardening {}` block of `sdk/build.gradle.kts` is the authoritative declaration of the suite, its targets, exclusions and mutators, and of the module's fuzz target; this is the reading guide.

- `pitestSdk` mutates `systems.glam.sdk.*` by wildcard with exclusions, as HARDENING.md's "Targeting policy" asks, and selects every `systems.glam.sdk.*Test*` class as its tests; each mutant runs the selected tests that cover it. Excluded: the generated per-program trees, `systems.glam.sdk.idl.*.gen.*`, whose correctness belongs to idl-src-gen, which generates and tests the emitter; mutating that boilerplate would measure the generator's output and bury the hand-written signal, and the block records the opt-out, with that reason, through `declineExclusionAudit`. Excluded too, because the test sources share the recompiled root: `*Test*` and `*Fuzz*`, the test classes and the fuzz harness, and `systems.glam.sdk.tests.*`, the shared fixture readers no `*Test*` name matches. Those name patterns do not cover the whole test source set: `StateAccountFixture`, the staging state-account snapshot `GlamStagingAccountClientTests` reads, sits in the root package, matches none of them and is in the target set; it yields no mutants only because it holds nothing but a compile-time constant and a private constructor, so a method added to it would be mutated as production code. Besides it, what remains is the hand-written layer: `GlamAccounts` with its builder and record, `GlamVaultAccounts` with its record, `GlamEnv`, `Protocol` and `ProtocolPermissions`, `GlamUtil` and `EmbeddedMappings`; the production and staging account clients and state clients, with `DelegateEntry`; the supplied-account resolvers under `mapping`; and the hand-written Jupiter swap client under `idl.programs.glam.jupiter`.
- Mutators: `STRONGER,EXPERIMENTAL_NAKED_RECEIVER`, measured under "Mutator trials".
- The block sets no `timeoutFactor` or `timeoutConst`, so the suite runs on the plugin's conventions for both, documented on sava-build's `MutationSuite.timeoutFactor`.
- When the build is pointed at a local mapping root with `-PglamMappingsDir`, the block hands PIT's minions the same root as `-Dglam.mappings.dir`, the system property the `Test` tasks get: the jar's embedded documents were built from that root, and `EmbeddedMappingsTests.theEmbeddedSetEqualsTheDownloadedSet` compares them with it byte for byte, so a minion reading the tracked set instead would fail before any mutant ran. Without the property the minions get nothing extra.
- `fuzzMappingIndex` drives `EmbeddedMappings.parseIndex`, the reader of the jar's `index.json` on the mapper's startup path, through `MappingIndexFuzz`, seeded from `src/test/resources/fuzz/mappingIndex`; `maxLen` leaves headroom past the index the build writes, for long names and deep nesting. The mapping documents themselves are parsed by ix-proxy, whose own fuzz targets cover them.

## Mutator trials

Each candidate below was trialled on this suite, and its numbers are kept even where nothing fired (sava-build's HARDENING.md, "The mutator set bounds what the ratchet can see"). Format: generated / detected by existing tests / unkilled; the `NAKED_RECEIVER` numbers are the differences between the suite's totals before and after it was enabled.

| Candidate | Trialled | Result | Decision |
|---|---|---|---|
| `EXPERIMENTAL_NAKED_RECEIVER` | 2026-07-22 | 45 / 27 / 18 | enabled |
| `EXPERIMENTAL_BIG_INTEGER` | 2026-07-22, again 2026-10-09 | 0 each time | not enabled |
| `EXPERIMENTAL_BIG_DECIMAL` | 2026-07-22, again 2026-10-09 | 0 each time | not enabled |

`NAKED_RECEIVER` is on because it fires: it replaces a call whose return type is its receiver's type with the receiver, which `STRONGER` cannot express (HARDENING.md, "The mutator set bounds what the ratchet can see"), and here such calls include the builder's `String` setters' calls into their `PublicKey` overloads, `Instruction.extraAccount` and `extraAccounts`, and `Stream.flatMap` and `mapMulti` in the state clients' constructors. At the trial, every mutant it added that went unkilled was `NO_COVERAGE` in a class that already carried untriaged debt, and none survived under coverage, so it added rows without triage. Those numbers measure the suite of that date, which still held the since-deleted lookup-table builder and proxy factory. The `BigInteger` and `BigDecimal` mutators rewrite only arithmetic calls on those types, and no class this suite mutates references either type, so they cannot fire here, and with no such references the blind-spot scan has nothing to report; neither mutator is enabled and no `declineMutator` is recorded or owed.

## Families

- `# unreachable type-check arm` — `protocolBitmask` matches `integrationAclMap.get(integrationProgram)` against the record pattern `IntegrationAcl(_, final int protocolsBitmask, _)`. javac compiles the match to an `instanceof IntegrationAcl` test and, after reading the `int` component, a constant test (`iconst_1; ifeq`) that it emits for that unconditional primitive pattern; both jump to the `return 0` arm, and the constant one can never be taken. The accepted member is that constant test, not the type check the label's name suggests: `RemoveConditionalMutator_EQUAL_IF` removes the jump so the match arm always runs, which is the branch every input already takes, so the mutated method executes the original's instructions for every argument. No assertion can tell them apart: the jump tests a constant pushed just before it, not the program key or the map, so for every key, with an ACL or without, the bitmask returned and any exception thrown are the original's. The same key's other mutant, on the `instanceof` test, is killable and killed: forced to fall through, an absent program's null reaches the component accessors, and the pattern rethrows their `NullPointerException` as a `MatchException` where 0 was due, which the queries for a program without an ACL in `StateAccountClientTests.integrationEnabledChecksTheProgramBitmask` and `GlamStagingAccountClientTests.createStateAccountClientFromRealStagingAccount` catch. Each jump's `RemoveConditionalMutator_EQUAL_ELSE` mutant, which always jumps and answers 0 for every program, is killed by the tests that assert a granted integration, `StateAccountClientTests.createStateAccountClientFromAccountInfo` and the same staging test. Escape: none by test; reading the component through a type pattern and its accessor (`instanceof IntegrationAcl acl ? acl.protocolsBitmask() : 0`), or a javac that stops emitting the constant test, removes the mutant. Covers: `StateAccountClientImpl.protocolBitmask` and `StagingStateAccountClientImpl.protocolBitmask`, the `int` component's constant test forced true (`RemoveConditionalMutator_EQUAL_IF`).

## Timed-out mutants (audited set)

`sdk-timeouts.csv` holds no members: this suite's audited timeout set is empty.
