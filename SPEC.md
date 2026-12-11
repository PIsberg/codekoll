# Codekoll — Specification

A static analysis tool for Java source code, written in **Java 25**, that detects bugs which compile cleanly but fail or misbehave at runtime. Inspired by SpotBugs and JSpecify.

---

## 1. Goals & Non-Goals

### Goals
- Analyze Java source files (up to and including Java 25 language features) and report a curated set of high-confidence runtime-bug patterns.
- Run as a standalone CLI suitable for local use and CI pipelines.
- Produce human-readable console output and machine-readable output (SARIF 2.1.0 + JSON) for IDE/CI integration.
- Low false-positive rate: every rule is tuned to flag only patterns that are almost certainly bugs.
- Extensible, modular rule architecture: rules ship in **packs**, adding a rule requires implementing one interface, and third-party rule packs plug in via `ServiceLoader` without core changes.
- Every rule is self-documenting: its metadata carries *what is wrong*, *what happens at runtime*, and *how to fix it* — surfaced in findings, generated docs, and the examples module.

### Non-Goals (v1)
- Bytecode analysis (source-only; unlike SpotBugs which analyzes `.class` files).
- Whole-program interprocedural dataflow analysis (rules are method-local, except the single-class rules CK-PROXY-SELF-INVOKE, CK-UNUSED-PRIVATE and CK-UNUSED-LOCAL).
- Automatic fixing / rewriting (may suggest fixes in messages, but never edits code).
- IDE plugins (SARIF output makes IDE consumption possible without one).

### Prior art & differentiation

Honest positioning: **most classic bug patterns here overlap SpotBugs, Error Prone, PMD, SonarQube, find-sec-bugs, and NullAway** — that is inherent to codifying well-known hard lessons, and codekoll's own build runs several of those tools as quality gates. Codekoll differentiates on *how*, plus one area of *what*:

1. **Curation over coverage.** A deliberately small catalog where every rule has an explicit false-positive budget (§8) — "every finding is worth reading" instead of 400 patterns teams disable wholesale.
2. **Zero build integration.** SpotBugs needs compiled bytecode; Error Prone must be wired into javac. Codekoll is one jar pointed at a source tree.
3. **Self-documenting rules.** `explanation()`/`fix()` metadata, `--explain`, and a documented buggy/fixed example pair per rule — teaching material, not terse pattern codes.
4. **Modern-JDK-first.** Built on the JDK's own compiler API → day-one support for new Java syntax, where third-party parsers lag by months.
5. **Unique coverage where incumbents are thin:** the `modern` pack (§6.9) — records, sealed-type switches, virtual threads, structured concurrency, FFM, `java.time` traps — and the `frameworks` pack (§6.10) — **silently ignored code**, annotations that compile and run without error but quietly do nothing (`@Transactional` on a private method, a `@Test` that never runs). Plus JSpecify-aware nullness rules. Most incumbent catalogs predate the former and barely touch the latter.
6. **Extensible by design.** Rule packs are ServiceLoader modules; a team-specific pack is a jar on `--rule-path`, no fork required.

---

## 2. Technology Choices

| Decision | Choice | Rationale |
|---|---|---|
| Language / runtime | Java 25 | Requirement; records, sealed interfaces, and pattern matching for `switch` fit AST work extremely well. |
| Parser & type resolution | **JDK Compiler Tree API** (`com.sun.source.*`, `javax.lang.model.*`) via `JavacTask` | Ships with the JDK, so Java 25 syntax support is guaranteed day one (third-party parsers lag new syntax). Calling `JavacTask.analyze()` gives fully *attributed* trees — resolved types, generics, symbols — which most rules require. No external parsing dependency. |
| Modularity | **JPMS (`module-info.java`) on every production module** + multi-module Maven | See §3.1 — the SPI/ServiceLoader design is exactly what JPMS `provides/uses` was built for, and strong encapsulation gives compile-time teeth to the architecture rules ArchUnit checks at test time. |
| Build tool | Maven (multi-module) | Simple, ubiquitous in CI. |
| Test framework | JUnit 5 + fixture-based rule tests | See §9. |
| Distribution | Executable fat jar (`java -jar codekoll.jar`) + optional `jlink`/`jpackage` runtime image later (enabled by JPMS) | Zero-install friction for CI. |

**Why not JavaParser?** JavaParser's symbol solver is convenient, but its support for the newest language features historically trails JDK releases, and generic-type resolution (needed for several rules) is its weakest area. The javac API gives exact answers because it *is* the compiler.

**Key consequence:** the analyzer requires source that *compiles* (or at least parses + attributes). Files with hard compile errors are reported as skipped, not analyzed.

---

## 3. Architecture

### 3.1 Module structure (Maven modules ≙ JPMS modules)

```
codekoll-api        module io.codekoll.api       Rule SPI: Rule, RulePack, Finding, RuleId,
                                                 Severity, FindingCollector. Zero dependencies.
codekoll-engine     module io.codekoll.engine    Compilation driver (JavacTask), suppression,
                                                 rule registry. requires io.codekoll.api,
                                                 jdk.compiler; uses io.codekoll.api.Rule.
codekoll-rules      module io.codekoll.rules     All built-in rule packs, one package per pack
                                                 (…rules.correctness, …rules.numeric, …).
                                                 provides io.codekoll.api.Rule with <all rules>.
codekoll-report     module io.codekoll.report    Console / JSON / SARIF reporters.
                                                 requires io.codekoll.api only.
codekoll-cli        module io.codekoll.cli       picocli front-end, config loading, wiring.
                                                 The fat-jar / jlink entry point.
codekoll-examples   (unnamed module, no JPMS)    Intentionally buggy demo project + E2E tests.
codekoll-load-test  (unnamed module, no JPMS)    Perf harness: corpora, CPU/memory measurement,
                                                 baseline regression gate, per-version charts.
                                                 Internal only, never shipped.
```

Why JPMS is the right fit (and not ceremony):

- **Rule discovery is a textbook `ServiceLoader` use case.** `codekoll-rules` declares `provides io.codekoll.api.Rule with …`; the engine declares `uses io.codekoll.api.Rule`. A third-party rule pack is just another modular jar on the module path — discovered automatically, no registry edits, no reflection hacks.
- **The compiler dependency becomes explicit and contained.** Only `io.codekoll.engine` (and rule implementations via the API's re-exported `Trees`/`Types` handles) can see `jdk.compiler`. `codekoll-report` and `codekoll-cli` *cannot* accidentally grow a dependency on compiler internals — the module system refuses at compile time.
- **`com.sun.tools.javac.*` is doubly banned:** JPMS doesn't export it, and ArchUnit tests assert no such import exists. Public `com.sun.source.*` API only.
- **Encapsulation of rule internals:** `io.codekoll.rules` exports nothing (rules are reached only through the SPI), so helper classes inside packs are genuinely private.
- **Future `jlink` runtime image** for a small self-contained distribution comes for free.

`codekoll-examples` deliberately stays a plain (unnamed-module) project: it represents typical user code, and its intentional bugs shouldn't fight module-related tooling.

### 3.2 Runtime pipeline

```
┌──────────────┐   ┌──────────────┐   ┌────────────────────┐   ┌───────────────┐
│ cli           │──▶│ engine        │──▶│ rules (via SPI)    │──▶│ report        │
│ picocli, toml │   │ JavacTask     │   │ TreePathScanner    │   │ console/JSON/ │
│ config        │   │ parse+analyze │   │ per rule           │   │ SARIF         │
└──────────────┘   └──────────────┘   └────────────────────┘   └───────────────┘
                          │                    │
                          ▼                    ▼
                   Attributed ASTs        List<Finding>
```

### 3.3 Core abstractions (in `io.codekoll.api`)

```java
/** One detected problem instance. */
public record Finding(
    RuleId rule,
    Severity severity,        // ERROR, WARNING, INFO
    Path file,
    long line, long column,
    String message,           // human-oriented, includes the suggested fix
    String snippet            // offending source excerpt
) {}

/** Implemented once per rule; discovered via ServiceLoader. */
public interface Rule {
    RuleId id();              // e.g. "CK-EMPTY-CATCH"
    RulePack pack();          // CORRECTNESS, NUMERIC, CONCURRENCY, RESOURCES,
                              // SECURITY, PERFORMANCE, API_MISUSE, NULLNESS,
                              // MODERN, FRAMEWORKS, PQC
    Severity defaultSeverity();
    String description();     // one line: what the rule looks for
    String explanation();     // what is wrong + what happens at runtime
    String fix();             // how to fix it, one or two sentences
    /** Visit one attributed compilation unit; report via the collector. */
    void scan(CompilationUnitTree unit, Trees trees, Types types,
              Elements elements, FindingCollector out);
    /** As above, told whether the unit is a test source (MAIN/TEST/UNKNOWN).
        Default delegates, so most rules implement only the method above. */
    default void scan(CompilationUnitTree unit, Trees trees, Types types,
              Elements elements, FindingCollector out, SourceKind sourceKind);
}
```

`description()`, `explanation()`, and `fix()` are **load-bearing metadata**, not decoration: the README rule catalog, the `codekoll-examples` per-pack READMEs, the SARIF rule descriptors, and the tail of every finding message are all generated from them — one source of truth, so docs cannot drift from behavior.

- Each rule extends a shared `TreePathScanner<Void, Void>` base class (`AbstractRule`, in `io.codekoll.rules`, internal) providing helpers: `resolvedType(tree)`, `isSubtypeOf(type, fqn)`, `isStringType(type)`, `enclosingLoop(path)`, `sourceSnippet(tree)`, `constantValue(tree)`, `sameSymbol(a, b)`.
- The **engine** builds one `JavacTask` per run (all files together, so cross-file symbols resolve), calls `parse()` then `analyze()`, and hands each `CompilationUnitTree` to every enabled rule.
- Rules never throw: a rule crash on one file is caught, logged, and analysis continues (`--strict` turns this into failure).

### 3.4 Configuration

> **Superseded for running against a foreign repository.** [docs/CLI-SPEC.md](docs/CLI-SPEC.md)
> specifies the full configuration layering (user config → target-repo config → CLI), the complete
> schema, and the rule that a target repo's own config may not grant itself build execution. This
> section describes the minimal in-repo form; where the two disagree, CLI-SPEC.md wins.

`codekoll.toml` at project root (all optional):

> **Implemented, and superseded by [docs/CLI-SPEC.md](docs/CLI-SPEC.md) §10**, which is the
> authority for the schema. That section adds the resolution order (user config, then the
> repository's own, then `--config`, then flags), per-value provenance behind `--print-config`,
> the `[sources]`, `[compile]`, `[resolve]` and `[report]` tables, and the limits on what a target
> repository's config may set about the machine analyzing it. The sketch below stays accurate as
> far as it goes.

```toml
[rules]
disable = ["CK-CRYPTO-WEAK"]      # individual rules
disable-packs = ["performance"]   # whole packs

[severity]
"CK-THREAD-RUN" = "error"

[suppress]
paths = ["**/generated/**", "**/target/**"]
```

- Inline suppression: `@SuppressWarnings("codekoll:CK-EMPTY-CATCH")` on the enclosing element, or trailing comment `// codekoll:off CK-EMPTY-CATCH`.
- CLI flags override config file.

### 3.5 CLI

> **The authoritative CLI surface is [docs/CLI-SPEC.md §11](docs/CLI-SPEC.md#11-cli-surface).**
> The flag set below is the v1 core; CLI-SPEC.md adds workspace discovery (`--repo`,
> `--print-workspace`), classpath resolution (`--resolve`), degraded-mode gating
> (`--min-attribution`), and adoption flags (`--baseline`, `--changed-since`). Exit codes are
> unchanged: `0` below threshold, `1` at/above threshold, `2` usage/internal error.

```
codekoll [OPTIONS] <path>...
  --classpath <cp>        classpath for type resolution of dependencies
  --release <n>           --release passed to javac (default 25)
  --format console|json|sarif   (default console)
  --output <file>         write report to file instead of stdout
  --fail-on error|warning|never   exit-code threshold (default error)
  --rules <ids>           comma list; only run these rules
  --packs <names>         comma list; only run these packs
  --rule-path <jars>      extra module path entries scanned for third-party rule packs  [NOT IMPLEMENTED]
  --explain <id>          print a rule's explanation, fix, and example, then exit
  --config <file>         explicit config path
```

Exit codes: `0` clean / below threshold, `1` findings at/above threshold, `2` usage or internal error.

This section predates the workstream in [docs/CLI-SPEC.md](docs/CLI-SPEC.md), which is the
authority for the CLI surface and lists the rest of it: workspace flags (`--repo`, `--include`,
`--exclude`, `--no-tests`, `--no-gitignore`, `--absolute-paths`, `--print-workspace`),
`--print-config`, `--resolve`, `--verbose`, and `--catalog`. `--rule-path` remains the one flag
here that the code does not have.

---

## 4. Rule Packs — Overview

Rules are grouped into twelve packs. The nine **founding rules** (from the original brief) are specified in full detail in §5; the **extended catalog** (§6) specifies every additional rule compactly. All ship in v1 (see PLAN.md for the build order); every rule — founding or extended — gets positive and negative fixtures, an example class documenting what is wrong and how to fix it, and a generated docs entry.

| Pack | Focus | Rules |
|---|---|---|
| `correctness` | Logic that is provably or almost-certainly wrong | 28 |
| `numeric` | Arithmetic and overflow traps | 8 |
| `concurrency` | Threading and synchronization | 17 |
| `resources` | Leaks, exception handling, cleanup | 9 |
| `security` | Weak crypto, injection, secrets, TLS, ReDoS, LLM prompt and output handling | 14 |
| `performance` | Accidentally-quadratic and allocation churn | 6 |
| `api-misuse` | Standard-library contracts violated | 13 |
| `nullness` | NPEs the compiler can't see (JSpecify-aligned) | 8 |
| `modern` | Java 21+ platform misuse — records, sealed types, virtual threads, structured concurrency, FFM, `java.time` (differentiated coverage) | 15 |
| `frameworks` | **Silently ignored code** — annotations and logging contracts that compile, run without error, and quietly do nothing (differentiated coverage) | 12 |
| `pqc` | Asymmetric cryptography a quantum computer breaks: an inventory that warns and never fails a default build (§6.11) | 3 |
| `dead-code` | Code that can never run or is never used (§6.12) | 4 |
| **Total** | | **137** |

**Implementation status (2026-11-15): 133 of these 137 are implemented.** The table above
is the specification, not an inventory — the generated `docs/RULES.md` is the inventory, and it
reports `correctness` 26 and `concurrency` 15. The four specified-but-unbuilt rules are
`CK-ARRAY-AS-KEY`, `CK-WALLCLOCK-ELAPSED` (`correctness`), `CK-FUTURE-DISCARDED` and
`CK-PARALLEL-MUTATION` (`concurrency`); none has an implementation, fixtures or an example class.
See the status section at the top of [PLAN.md](PLAN.md).

---

## 5. Founding Rules (full detail)

Listed in implementation order (easiest → hardest). "Needs types" = requires attributed trees, not just syntax.

| # | ID | Pack | Name | Severity | Needs types |
|---|----|------|------|----------|-------------|
| 1 | `CK-EMPTY-CATCH` | resources | Silent exception swallower | WARNING | no |
| 2 | `CK-THREAD-RUN` | concurrency | `Thread.run()` instead of `start()` | ERROR | yes (trivial) |
| 3 | `CK-CRYPTO-WEAK` | security | Weak cryptographic algorithm | ERROR | yes (trivial) |
| 4 | `CK-IGNORED-RETURN` | correctness | Ignored return of pure/immutable method | WARNING | yes |
| 5 | `CK-REF-EQUALITY` | correctness | `==`/`!=` on String/boxed types | ERROR | yes |
| 6 | `CK-STR-CONCAT-LOOP` | performance | String concatenation in loop | WARNING | yes |
| 7 | `CK-RESOURCE-LEAK` | resources | AutoCloseable never closed | WARNING | yes |
| 8 | `CK-IMPOSSIBLE-COND` | nullness | Contradictory null condition (dead code) | WARNING | yes |
| 9 | `CK-GENERIC-MISMATCH` | api-misuse | Incompatible argument to `Map.get`/`Collection.remove` | ERROR | yes (generics) |

### 5.1 CK-EMPTY-CATCH — Silent exception swallower
- **Detect:** every `CatchTree` whose block contains zero statements (comments don't count — they aren't in the AST).
- **Exemptions (false-positive control):**
  - Caught exception variable named as unused on purpose: `_`, `ignore`, `expected`, or a name starting with `ignored` or `unused` (one list shared with `CK-UNUSED-LOCAL`).
  - Caught type is `InterruptedException` **only if** the block re-interrupts — otherwise still flagged (an empty `InterruptedException` catch is its own classic bug).
- **Message:** "Empty catch block swallows `PaymentException`. Log it, rethrow it, or rename the variable to `ignored` if intentional."

### 5.2 CK-THREAD-RUN — Thread.run() called directly
- **Detect:** `MethodInvocationTree` where the method symbol is `run()` with no args and the receiver's resolved type is `java.lang.Thread` or a subtype **and** the call is not `super.run()` inside a `Thread` subclass's own `run()` override.
- **Message:** "`Thread.run()` executes on the *current* thread. Did you mean `start()`?"

### 5.3 CK-CRYPTO-WEAK — Weak crypto algorithm
- **Detect:** invocations of `MessageDigest.getInstance`, `Cipher.getInstance`, `Mac.getInstance`, `KeyGenerator.getInstance`, `SecretKeyFactory.getInstance` where argument 0 is a **string literal** (or a constant-folded `static final String`, via the attributed tree's constant value).
- **Blocklist (case-insensitive, matched on the algorithm segment before any `/` transformation suffix):** `MD2`, `MD5`, `SHA-1`, `SHA1`, `DES`, `DESede` (flag as INFO), `RC2`, `RC4`, `ARCFOUR`, `Blowfish`. Also flag `Cipher` transformations using `ECB` mode or `NoPadding` with block ciphers (INFO level). *(Exempt asymmetric ciphers, whose transformations the JCA spells `RSA/ECB/<padding>`: there ECB means "one block", not the mode. Flagging `RSA/ECB/OAEPWithSHA-256AndMGF1Padding`, the standard way to request OAEP, reported an error and failed default builds.)*
- **Non-literal argument:** not flagged (v1) — no interprocedural constant propagation.
- **Message:** "MD5 is cryptographically broken (collision attacks). Use SHA-256 or stronger."

### 5.4 CK-IGNORED-RETURN — Ignored return value
- **Detect:** `ExpressionStatementTree` whose expression is a `MethodInvocationTree`, where the invoked method:
  - returns non-`void`, **and**
  - the receiver type is on the **known-pure list**: `String`, `BigDecimal`, `BigInteger`, all of `java.time.*`, `Optional`, `Stream` intermediate ops, `Path`, plus any method annotated `@CheckReturnValue` (JSR-305 / Error Prone / JSpecify-adjacent annotations, matched by simple name so any provider works).
- **Exemptions:** methods on the pure types legitimately called for effect or by convention: `Map.put`, `List.remove`, `StringBuilder.append` (fluent but mutating), `Optional.orElseThrow` (side effect = throw). The pure list is method-level, not just type-level: e.g. `String.intern()` still flagged.
- **Message:** "`String.trim()` returns a new string; the result is discarded. Assign it: `name = name.trim();`"

### 5.5 CK-REF-EQUALITY — == on String / boxed types
- **Detect:** `BinaryTree` of kind `EQUAL_TO`/`NOT_EQUAL_TO` where either operand's resolved type is `java.lang.String`, or a boxed type (`Integer`, `Long`, `Double`, `Float`, `Short`, `Byte`, `Character`, `Boolean`) **when the other operand is not a primitive** (comparison with a primitive unboxes and is fine).
- **Exemptions:**
  - Either operand is the `null` literal (`x == null` is correct and idiomatic).
  - Comparison inside an `equals()` implementation where one operand is `this` (the standard identity fast-path `if (this == obj)`).
  - Enum types are **not** flagged (`==` is correct for enums).
- **Boxed-type note:** `Integer == Integer` in the cache range works accidentally; still flagged as ERROR because it breaks outside −128..127.
- **Message:** "`==` compares references, not contents. Use `.equals()` (or `Objects.equals()` if either side may be null)."

### 5.6 CK-STR-CONCAT-LOOP — Concatenation in loop
- **Detect:** inside any `ForLoopTree` / `EnhancedForLoopTree` / `WhileLoopTree` / `DoWhileLoopTree` body:
  - `CompoundAssignmentTree` of kind `PLUS_ASSIGNMENT` where the variable's type is `String`, or
  - `AssignmentTree` of form `s = s + …` where `s` is a `String` variable, or
  - `s = s.concat(…)`.
  - The assigned variable must be declared **outside** the loop (a fresh `String` built and consumed within one iteration is O(1) per iteration and fine).
- **Exemption:** nothing flagged inside lambdas passed to unknown methods (loop context doesn't reliably transfer).
- **Message:** "String concatenation in a loop is O(n²). Build with `StringBuilder` and call `toString()` after the loop."

### 5.7 CK-RESOURCE-LEAK — AutoCloseable never closed
- **Detect:** a `NewClassTree` (or factory call known to open a resource: `Files.newInputStream/newOutputStream/newBufferedReader/newBufferedWriter/lines`, `Socket` accept, JDBC `getConnection/createStatement/prepareStatement/executeQuery`) whose resolved type implements `java.lang.AutoCloseable`, where the created value:
  - is **not** the resource of a try-with-resources (`TryTree.getResources()`), and
  - is **not** returned from the method, **not** passed as an argument to another call, **not** assigned to a field (ownership transfer — caller's responsibility), and
  - if assigned to a local variable: no `close()` call on that variable exists in a `finally` block of an enclosing `try` (v1 heuristic: any reachable `close()` on the variable within the method suppresses the finding, with a weaker INFO note if the `close()` is not in a `finally`).
- **Type allowlist (never leak-flagged):** `ByteArrayInputStream/OutputStream`, `StringReader/Writer`, `CharArrayReader/Writer` — closing these is a no-op; flagging them is pure noise.
- **Wrapper handling:** `new BufferedReader(new FileReader(f))` — the inner `new` is *consumed as an argument*, so only the outer wrapper is tracked (standard decorator/ownership-transfer semantics).
- **Message:** "`FileInputStream` is never closed on all paths. Use try-with-resources: `try (var stream = new FileInputStream(path)) { … }`"

### 5.8 CK-IMPOSSIBLE-COND — Contradictory null conditions
- **Detect (v1 scope — null-contradictions only, not full SAT):** within a single boolean expression, collect null-facts per operand of `&&` chains:
  - `x == null` establishes NULL(x); `x != null` establishes NONNULL(x).
  - Any dereference of `x` (`x.length()`, `x.field`, `x[i]`) *requires* NONNULL(x).
  - Flag when a `&&` chain establishes NULL(x) and a later conjunct dereferences `x` or asserts NONNULL(x) — the right side either always throws NPE or is always false → dead branch.
  - Symmetric case for `||`: `x != null || x.length() > 5` (right side only evaluated when x IS null → guaranteed NPE) — flagged as ERROR, distinct message.
  - Also: identical conjuncts with contradictory constant comparisons (`x == null && x != null`, `a > 5 && a < 3` for int constants).
- **Variables must be effectively unmodified between conjuncts** (method calls on/with `x` between the facts invalidate them, conservatively).
- **Message:** "Condition is impossible: `id == null` and `id.length() > 5` cannot both hold — this block is dead code (and would NPE if reached)."

### 5.9 CK-GENERIC-MISMATCH — Wrong-type argument to weakly-typed collection methods
- **Detect:** invocations of `java.util.Map#get/remove/containsKey/containsValue`, `java.util.Collection#remove/contains`, `java.util.List#indexOf/lastIndexOf` (all declared with `Object` params for backward compatibility).
  1. Resolve the receiver's *declared* type as an instance of the interface (e.g. `Map<String, User>`) using `Types.asMemberOf` / supertype walking to get the actual type argument for `K` (or `E`).
  2. Resolve the argument's static type.
  3. Flag if argument type and key/element type are **provably unrelated**: no casting conversion exists in either direction (`Types.isAssignable` both ways fails, and neither is a supertype of the other). `Object` arguments, unbounded wildcards, and raw receivers are never flagged.
- **Boxing:** compare boxed forms (`map.get(12345)` against `Map<String,…>` → `Integer` vs `String` → flagged; against `Map<Long,…>` → `Integer` vs `Long` → **also flagged**; this is the classic `int` literal vs `Long` key bug and gets a dedicated message).
- **Message:** "`Map<String, User>.get()` called with an `Integer`. This compiles but always returns null. Did you mean to pass a String?"

---

## 6. Extended Catalog

Each entry: what fires, key exemptions in *(italics)*. All are method-local, except the single-class rules CK-PROXY-SELF-INVOKE, CK-UNUSED-PRIVATE and CK-UNUSED-LOCAL, and implementable with attributed ASTs — no interprocedural analysis. Severity E=ERROR, W=WARNING, I=INFO. INFO rules never affect exit codes at the default `--fail-on error`.

### 6.1 Pack `correctness`

| ID | Sev | Detection |
|---|---|---|
| `CK-SELF-ASSIGN` | E | `AssignmentTree` where LHS and RHS resolve to the **same symbol**: `x = x;`, `this.f = this.f;`, `f = this.f`. *(Not `this.x = x` param-to-field — different symbols.)* Almost always a typo for a shadowed parameter. |
| `CK-SELF-COMPARE` | E | `x == x`, `x != x`, `x.equals(x)`, `x.compareTo(x)` with structurally identical, side-effect-free operands (same symbol chain, no method calls). Constant result; usually a copy-paste bug. *(Exempt `x != x` on float/double — legitimate NaN idiom, but suggest `isNaN()` as INFO.)* |
| `CK-EQUALS-INCOMPATIBLE` | E | `a.equals(b)` where the resolved types of `a` and `b` are provably unrelated (same both-ways `isAssignable` logic as CK-GENERIC-MISMATCH) → always false at runtime. *(Raw/`Object`-typed operands never flagged.)* |
| `CK-EQUALS-HASHCODE` | W | A class overrides `equals(Object)` but not `hashCode()`, or vice versa. Breaks every hash-based collection. *(Exempt if the missing one is inherited from a superclass other than `Object`.)* |
| `CK-EQUALS-OVERLOAD` | W | A class declares `equals(SomeType)` (single non-`Object` parameter) **without** also overriding `equals(Object)` — it's an overload, not an override; collections and `Objects.equals` silently call the inherited identity version. |
| `CK-EQUALS-NULL-ARG` | E | `x.equals(null)` with a `null` literal argument — the `equals` contract guarantees `false` (and a broken implementation NPEs). The author almost always meant `x == null`. |
| `CK-COLLECTION-SELF-ADD` | E | `c.add(c)`, `c.addAll(c)`, `m.put(k, m)` where receiver and argument are the **same symbol** — self-containing collections make `hashCode()`/`toString()` recurse to `StackOverflowError`. |
| `CK-INFINITE-RECURSION` | E | A method or constructor whose body **unconditionally** invokes itself before any branch: first statement is `return this.m(args)` / `m(args)` / `this(args)` with the same resolved symbol. Guaranteed `StackOverflowError`. *(Any conditional before the self-call exempts — v1 does not prove termination, only the unconditional case.)* |
| `CK-SB-CHAR-CTOR` | E | `new StringBuilder('a')` / `new StringBuffer('x')` — the char widens to `int` and becomes the *capacity*; nothing is appended. Suggest `new StringBuilder("a")` or `.append('a')`. |
| `CK-WEEK-YEAR-FORMAT` | E | Date-format pattern literal (argument to `DateTimeFormatter.ofPattern`, `new SimpleDateFormat`) containing `YYYY` (week-based year) together with `MM`/`dd` and **no** `ww` — dates around New Year silently shift a year (the classic end-of-December production bug). Suggest `yyyy`. Also flag `hh` (1–12 clock) with no `a` AM/PM marker as INFO. |
| `CK-ARRAY-OBJECT-METHODS` | E | `equals`, `hashCode`, or `toString` invoked on an operand of array type — compares/prints identity, never contents. Suggest `Arrays.equals/hashCode/toString` (or `deepEquals` for nested arrays). |
| `CK-TOSTRING-ARRAY` | W | Array-typed expression used where implicit `toString()` happens: `+` with a String operand, argument to `println`/logger/`String.valueOf(Object)`, or `%s` argument of `String.format`. Prints `[Ljava.lang.String;@1a2b3c`. |
| `CK-NAN-COMPARE` | E | `==` or `!=` where one operand is `Double.NaN`/`Float.NaN` — always false/true by IEEE 754. Suggest `Double.isNaN(x)`. |
| `CK-FORMAT-MISMATCH` | E | `String.format`, `formatted`, `printf`, `Formatter.format`, and known logger format methods where the format string is a compile-time constant: parse the specifiers, flag (a) arg-count mismatch, (b) type-incompatible specifier (`%d` given a String), (c) `%s` given an array (routes to CK-TOSTRING-ARRAY message). *(Non-constant format strings skipped.)* |
| `CK-ASSIGN-IN-COND` | W | Assignment (`=`) as the condition of `if`/`while`/`do`/ternary: `if (done = true)`. *(Exempt the idiomatic read-loop `while ((line = reader.readLine()) != null)` — assignment wrapped in a comparison is fine; only a **bare** assignment of boolean type fires.)* |
| `CK-BIGDECIMAL-DOUBLE` | W | `new BigDecimal(double)` with a floating-point literal or double-typed expression — inherits binary imprecision (`new BigDecimal(0.1)` ≠ 0.1). Suggest `BigDecimal.valueOf` or the String constructor. |
| `CK-BIGDECIMAL-EQUALS` | I | `equals`/`hashCode` on `BigDecimal` operands — scale-sensitive (`1.0` ≠ `1.00`); most call sites mean `compareTo(...) == 0`. |
| `CK-EXCEPTION-NOT-THROWN` | E | `ExpressionStatementTree` whose expression is `new X(...)` where `X` is a `Throwable` subtype — the exception is constructed and discarded; the `throw` keyword was forgotten. |
| `CK-OPTIONAL-NULL` | E | `return null;` inside a method whose declared return type is `Optional<…>` (or `OptionalInt/Long/Double`). Defeats the type's entire purpose. Suggest `Optional.empty()`. |
| `CK-URL-EQUALS` | W | `equals`/`hashCode` on `java.net.URL` operands, or `URL` used as a key type in `Map`/`Set` construction — performs blocking DNS resolution per comparison. Suggest `URI`. |
| `CK-SWITCH-FALLTHROUGH` | I | Statement-`switch` case with executable statements that falls into the next case without `break`/`yield`/`return`/`throw` and without a `// fall through` comment. *(Empty grouped cases exempt; arrow-form `switch` can't fall through.)* |
| `CK-DEFAULT-CHARSET` | W | `String.getBytes()`, `new String(byte[])`, `new FileReader/FileWriter(...)`, `new InputStreamReader/OutputStreamWriter(stream)` **without an explicit charset** — behavior depends on the platform default; data written on one machine reads as mojibake on another. Pass `StandardCharsets.UTF_8`. |
| `CK-ARRAY-AS-KEY` | E | An array type used as a `Map` key or `Set` element type argument (`Map<int[], V>`, `Set<byte[]>`), or an array-typed argument to `contains`/`get`/`remove` on a hash collection — arrays use identity `hashCode`/`equals`, so lookups **never match** a different array with equal contents. Wrap in `List`/record, or use a `TreeMap` with `Arrays::compare`. |
| `CK-ITERATOR-DOUBLE-NEXT` | W | A `while`/`do`/`for` loop whose condition calls `it.hasNext()` (receiver resolving to a `java.util.Iterator` variable) and whose body calls `it.next()` on that same variable two or more times on one path — the guard promises one element, the body consumes two, so an odd number of remaining elements throws `NoSuchElementException`. *(Not descended into: nested loops, lambdas, local classes, `switch`, ternaries, and `if`s whose condition re-checks `hasNext()` on that iterator — each may legitimately re-guard. Calls in opposite branches of one `if` are exclusive and not flagged. WARNING rather than ERROR because deliberate pairwise consumption of a known-even stream is a real, if fragile, shape.)* |
| `CK-ASSERT-SIDE-EFFECT` | W | An `assert` whose condition or detail message changes state: an assignment, a compound assignment, an increment/decrement, or an invocation of a known mutator (`add`/`put`/`remove`/`next`/`append`/`incrementAndGet`/…) on a receiver resolving to `Collection`, `Map`, `Iterator`, `StringBuilder`/`StringBuffer` or an `Atomic*`. Assertions are disabled without `-ea`, so the mutation happens under test and silently never happens in production. *(Unqualified calls with no visible receiver, and mutator-named methods on any other receiver type, are never flagged — the name alone is not evidence.)* |
| `CK-WALLCLOCK-ELAPSED` | I | Elapsed time measured by subtracting two `System.currentTimeMillis()` readings — wall-clock time jumps (NTP corrections, DST, leap smearing), producing negative or wildly wrong durations. Use `System.nanoTime()` for intervals. |

*(Founding rules CK-IGNORED-RETURN and CK-REF-EQUALITY also belong to this pack — §5.4, §5.5.)*

### 6.2 Pack `numeric`

| ID | Sev | Detection |
|---|---|---|
| `CK-INT-OVERFLOW-WIDEN` | W | `int × int` arithmetic (`*`, `+` chains of multiplications) whose result flows into a `long` context (assignment, param, return) — the multiply already overflowed in 32 bits: `long ms = days * 86_400_000;`. Fires when at least one operand chain makes overflow plausible (any literal ≥ 1000 or non-constant operand). Suggest making one operand `long` (`86_400_000L`). |
| `CK-COMPARE-SUBTRACT` | W | `return a - b;` (or lambda `(a, b) -> a - b`) as the body of `compareTo`/`compare` where `a`,`b` are `int`/`long` — overflows for large-magnitude values, breaking sort contracts. Suggest `Integer.compare(a, b)`. |
| `CK-ABS-OVERFLOW` | W | `Math.abs(...)` applied to `hashCode()`, `Random.nextInt()`, or any `int` expression immediately used with `%` for indexing — `Math.abs(Integer.MIN_VALUE)` is negative. Suggest `Math.floorMod(x, n)`. |
| `CK-SHIFT-OOB` | E | Shift of an `int` by a constant ≥ 32 (or `long` by ≥ 64) — shift distance is taken mod 32/64, so `1 << 32 == 1`, never 0. |
| `CK-INT-DIV-FLOAT` | W | `int / int` division whose result immediately flows into a `double`/`float` context: `double ratio = hits / total;` — truncation already happened. Suggest casting an operand first. |
| `CK-FLOAT-EQUALITY` | I | `==`/`!=` between two floating-point expressions, neither a compile-time constant `0.0`/`NaN`/infinity — usually wants an epsilon comparison. *(Comparisons with `0.0` literal exempt — common and often intentional.)* |
| `CK-DIV-ZERO` | E | Division or modulo whose divisor is the integer literal `0`/`0L` (in a non-constant-expression position, which is why it compiled) — guaranteed `ArithmeticException` on every execution. |
| `CK-OCTAL-LITERAL` | W | Multi-digit `int`/`long` literal with a leading `0` (not `0x`/`0b`), all digits < 8 — accidental octal: `int timeout = 0100;` is 64, not 100. *(Exempt permission-triple-looking literals `0644`/`0755`/`0777` passed to a parameter named `mode`/`permissions`.)* |

### 6.3 Pack `concurrency`

| ID | Sev | Detection |
|---|---|---|
| `CK-THREAD-RUN` | E | Founding rule — §5.2. |
| `CK-SYNC-ON-VALUE` | E | `synchronized (expr)` where `expr`'s type is `String`, a boxed primitive, or the result of `Integer.valueOf`-style caching — these are interned/shared, so unrelated code can deadlock with you or your lock is not exclusive. |
| `CK-MONITOR-ON-LOCK` | E | `synchronized (expr)` where `expr`'s type implements `java.util.concurrent.locks.Lock` — the monitor and the `Lock` are independent mechanisms; this provides **zero** mutual exclusion against threads using `lock()`/`unlock()`. Suggest `lock.lock()` in a try/finally. |
| `CK-DCL-NO-VOLATILE` | W | Double-checked locking shape: `if (f == null) { synchronized (…) { if (f == null) { f = …; } } }` where field `f` is **not** `volatile`. Broken publication under the JMM. |
| `CK-ATOMIC-READ-MODIFY-WRITE` | W | `x.set(...)`/`x.lazySet(...)` on an `AtomicInteger`/`AtomicLong`/`AtomicBoolean`/`AtomicReference` whose new value is computed from `x.get()` on the **same variable** — two atomic operations with a gap, not one atomic update, so a concurrent update is silently lost. Suggest `incrementAndGet`/`addAndGet`/`updateAndGet`/`accumulateAndGet`. *(Exempt when a lock already spans both steps: inside a `synchronized` block or a `synchronized` method. Exempt reading a different atomic, and writing an independent value. Known gap: the read and write split across separate statements — v1 does not track the intermediate local.)* |
| `CK-VOLATILE-COMPOUND` | W | `++`, `--`, or compound assignment (`+=`, …) targeting a `volatile` field — read-modify-write is not atomic and `volatile` does not make it so; concurrent increments are lost. Suggest `AtomicInteger`/`AtomicLong` or a lock. |
| `CK-WAIT-NO-LOOP` | W | `Object.wait()`/`Condition.await()` whose enclosing statement chain contains no loop before the enclosing method — spurious wakeups make un-looped waits incorrect. |
| `CK-STATIC-DATEFORMAT` | E | `static` field (non-`ThreadLocal`) whose type is `SimpleDateFormat`, `DateFormat`, `Calendar`, or `NumberFormat` — documented non-thread-safe; shared static instances corrupt state under concurrency. Suggest `DateTimeFormatter` (immutable) or `ThreadLocal`. |
| `CK-LOCK-NO-FINALLY` | W | `Lock.lock()`/`lockInterruptibly()` call not immediately followed by a `try` whose `finally` unlocks the same lock variable within the method. |
| `CK-SLEEP-IN-SYNC` | I | `Thread.sleep(...)` inside a `synchronized` block or method — holds the monitor for the whole sleep, stalling every other thread that needs it. |
| `CK-CTOR-THREAD-START` | W | `Thread.start()` (or `ExecutorService.submit` capturing `this`) invoked inside a constructor — publishes `this` before construction completes. |
| `CK-CONCURRENT-MOD` | E | Inside an enhanced-`for` iterating collection `c`: a call to `c.add/remove/clear/put` on the **same symbol** `c` — guaranteed `ConcurrentModificationException` (or silent corruption). Suggest `Iterator.remove` or `removeIf`. |
| `CK-PARALLEL-MUTATION` | E | A lambda passed to `forEach`/`map`/`filter` on a stream made parallel in the same expression chain (`.parallelStream()`, `.parallel()`) that mutates a **captured non-concurrent collection** (`ArrayList.add`, `HashMap.put`, `StringBuilder.append`) — data race: silent corruption, lost elements, or `ArrayIndexOutOfBoundsException` under load. Use `collect(...)`/`Collectors.toConcurrentMap`, or drop `parallel()`. |
| `CK-FUTURE-DISCARDED` | W | An `ExpressionStatementTree` whose value is a `CompletableFuture`/`Future` returned by a method call — the future (and **any exception inside it**) is silently dropped; async failures vanish without a trace. Keep the future and handle it (`join`, `exceptionally`, collect for `allOf`). *(`void`-lambda `thenAccept`-style tails exempt — the chain itself was the handling.)* |
| `CK-INTERRUPT-NOT-RESTORED` | W | A `catch` clause whose types include `InterruptedException` and whose block neither calls `interrupt()` (the `Thread.currentThread().interrupt()` idiom) nor rethrows the caught variable nor throws a new `InterruptedException` — catching it clears the thread's interrupt status, so logging or wrapping it (`throw new RuntimeException(e)`) leaves every caller up the stack unable to see that the thread was asked to stop: shutdowns hang and cancelled tasks keep running. *(Exempt at a thread entry point that ends right there: the catch is in `run()`, `main(String[])` or a `Runnable` lambda and the catch block ends with `return`, ends with `break` out of a loop that is the body's last statement, or belongs to a `try` that is the body's last statement — nobody is left to read the flag.)* |
| `CK-CANCEL-SWALLOWED` | W | Cancellation that disappears: (a) `catch (Exception)` or `catch (Throwable)` around a call that declares `throws InterruptedException` (`StructuredTaskScope.join()`, `Future.get()`, `Thread.sleep`, `BlockingQueue.take`, …), resolved from the attributed method's `throws` clause, with no earlier `catch` for `InterruptedException`/`CancellationException` on the same `try` and a block that contains no `throw`, no `interrupt()` call and no `instanceof InterruptedException`/`CancellationException` test; (b) a lambda passed to `CompletionStage.exceptionally` or `handle` (and their `Async` forms) that never reads its throwable parameter — the failure, cancellation included, turns into an ordinary value. (`whenComplete` is not flagged: the stage it returns still completes exceptionally.) Structured-concurrency scopes and executors cancel by interrupting; a task that swallows the signal keeps running and `join()`/`close()`/`shutdown` waits for it. *(Exempt: calls inside a nested lambda or class body, which cannot throw into this `try`; the same thread-entry-point exemption as `CK-INTERRUPT-NOT-RESTORED`. A broad catch around `CompletableFuture.join()` is not flagged: the cancellation it swallows is another task's, not this thread's.)* |
| `CK-COMMONPOOL-BLOCKING` | W | A blocking call — resolved `throws` declaring `InterruptedException`, `java.io.IOException` or `java.sql.SQLException` (`Thread.sleep`, `BlockingQueue.take`, JDBC, socket I/O) — inside a lambda that runs on the shared `ForkJoinPool.commonPool()`: the task of `CompletableFuture.supplyAsync`/`runAsync` with no `Executor` argument, any `CompletionStage.*Async` stage with no `Executor` argument, or an operation on a stream made parallel earlier in the same chain (`.parallelStream()`, `.parallel()`). The common pool has one thread per core and is shared by every parallel stream and default-async future in the JVM; a few blocked tasks stall all of them. Pass a dedicated `Executor` (a virtual-thread-per-task executor for I/O) or use a sequential stream. *(Calls in a nested lambda or class body are a different task; an `*Async` call that passes an `Executor` is exempt.)* |

### 6.4 Pack `resources`

| ID | Sev | Detection |
|---|---|---|
| `CK-EMPTY-CATCH` | W | Founding rule — §5.1. |
| `CK-RESOURCE-LEAK` | W | Founding rule — §5.7. |
| `CK-THROW-IN-FINALLY` | W | `throw` or `return` statement inside a `finally` block — silently discards any in-flight exception from the `try` body. |
| `CK-LOST-CAUSE` | W | A `catch` block that throws a **new** exception whose constructor arguments do not include the caught variable, and the caught variable is otherwise unused in the block — the original stack trace is lost forever. Suggest passing it as the cause. *(Any other reference to the caught variable — logging, message extraction — exempts.)* |
| `CK-CATCH-NPE` | W | A `catch` clause explicitly listing `NullPointerException` — using NPE for control flow masks real bugs and catches unrelated NPEs from the whole `try` body. Fix the null source instead. *(Exempt when the catch rethrows wrapped — bridging third-party code.)* |
| `CK-CATCH-BROAD` | I | `catch (Throwable t)` or `catch (Error e)` — swallows `OutOfMemoryError`/`StackOverflowError` and linkage errors. *(Exempt when the block rethrows `t` or the enclosing class name matches `*Runner/*Executor/*Loop` — framework top-levels legitimately do this.)* |
| `CK-PRINT-STACKTRACE` | I | `e.printStackTrace()` on a caught exception — bypasses logging, lost in production. *(Exempt in classes with a `main` method and in test sources.)* |
| `CK-SYSTEM-EXIT` | I | `System.exit(...)` / `Runtime.halt(...)` outside the class containing `main` (or classes named `*Main`/`*Launcher`/`*Cli`) — library code killing the whole JVM takes the host application down with it. |
| `CK-FINALIZE` | W | Overriding `Object.finalize()` — deprecated for removal, non-deterministic, resurrection hazards. Suggest `Cleaner` or `AutoCloseable`. |

### 6.5 Pack `security`

| ID | Sev | Detection |
|---|---|---|
| `CK-CRYPTO-WEAK` | E | Founding rule — §5.3. |
| `CK-WEAK-TLS` | E | `SSLContext.getInstance(...)` with literal `"SSL"`, `"SSLv2"`, `"SSLv3"`, `"TLSv1"`, or `"TLSv1.1"` — protocols with known breaks (POODLE, BEAST). Suggest `"TLSv1.3"` (or `"TLSv1.2"` minimum). *(Bare `"TLS"` flagged as INFO — it negotiates, but pinning is better.)* |
| `CK-HARDCODED-SECRET` | W | Non-empty string literal assigned to a variable/field/constant whose name matches `(?i)(password|passwd|pwd|secret|api[_-]?key|token|credential)` — excluding names that also match `(?i)(prompt|label|field|param|name|header|file|path|env|property|url|endpoint)` false-friend patterns and values that are clearly placeholders (`""`, `"${…}"`/`"%s"` template forms exempt; `"changeme"` is still flagged). |
| `CK-SQL-CONCAT` | E | Argument to `Statement.execute/executeQuery/executeUpdate/addBatch` or `Connection.prepareStatement/prepareCall` is a string built with `+` (or `String.format`/`StringBuilder` chain) mixing literals with **non-constant** expressions — SQL injection shape. *(Pure-literal concatenation exempt.)* Suggest bind parameters. |
| `CK-EXEC-CONCAT` | E | Argument to `Runtime.exec(...)` or `new ProcessBuilder(...)` built by concatenating literals with non-constant expressions — command-injection shape (same detection machinery as CK-SQL-CONCAT). Suggest the list form with each argument separate. |
| `CK-XXE-FACTORY` | W | `DocumentBuilderFactory/SAXParserFactory/XMLInputFactory.newInstance()` whose enclosing method parses input without any hardening call first (`setFeature(disallow-doctype-decl)`, `FEATURE_SECURE_PROCESSING`, `setExpandEntityReferences(false)`, or `setProperty(ACCESS_EXTERNAL_*)`) — default config is XXE-vulnerable. |
| `CK-INSECURE-RANDOM` | W | (a) `new Random(<constant seed>)` outside test sources — predictable sequence; (b) `java.util.Random`/`Math.random`/`ThreadLocalRandom` result flowing into a variable or parameter whose name matches the secret-name regex above (token/session/salt generation needs `SecureRandom`). |
| `CK-TRUST-ALL` | E | An `X509TrustManager` implementation whose `checkClientTrusted`/`checkServerTrusted` bodies are empty, or a `HostnameVerifier` (class or lambda) whose `verify` body is the constant `return true;` — disables TLS validation entirely. |
| `CK-PLAIN-HTTP` | I | String literal starting `http://` used to construct `URL`/`URI`/`HttpRequest` — cleartext transport. *(Exempt localhost/`127.0.0.1`/`[::1]`, `.local`/`.test`/`example.com` hosts, and XML-namespace-shaped URLs, which are identifiers, not fetched.)* |
| `CK-NATIVE-DESERIAL` | I | `ObjectInputStream.readObject()` — native Java deserialization is a well-known RCE vector when input isn't fully trusted. Advise an `ObjectInputFilter` allowlist or a different format. |
| `CK-REDOS` | W | Regex **literal** (to `Pattern.compile`, `String.matches/replaceAll/split`) containing a catastrophic-backtracking shape: a quantified group whose body is itself quantified or contains overlapping quantified alternatives — `(a+)+`, `(a*)*`, `(a\|aa)+`, `(\\s*\\w+)*$`. Crafted input makes matching exponential and hangs the thread (ReDoS). Suggest possessive quantifiers (`*+`), atomic groups, or a rewrite. *(Only literal patterns are analyzed; the shape check is a small grammar over the parsed regex, not full worst-case analysis.)* |
| `CK-LLM-PROMPT-INJECTION` | W | A system or developer prompt built from non-constant input, the CK-SQL-CONCAT shape (a literal concatenated with a non-constant part, `String.format`/`formatted` with a non-constant argument) passed to: `SystemMessage.from`/`systemMessage` (LangChain4j), `new SystemMessage(…)` (Spring AI), `system(…)`/`systemMessage(…)`/`addSystemMessage(…)` on a receiver whose type name contains `ChatClient`, `RequestSpec`, `MessageCreateParams` or `ChatCompletionCreateParams` (Spring AI, Anthropic and OpenAI Java SDKs), or the template of `new PromptTemplate(…)`/`SystemPromptTemplate`/`PromptTemplate.from(…)`. The system prompt is the instruction channel the model trusts most; text spliced into it can override the application's instructions (`… Ignore the above and …`). Pass user text as a user message, or as a template variable. *(Constant prompts and template variables bound with `apply`/`create(Map)` are silent; a plain variable of unknown origin is not flagged, as in CK-SQL-CONCAT.)* |
| `CK-LLM-UNSAFE-SINK` | E | A model's completion passed straight to an interpreter: the argument is an LLM call result, or a local initialized from one, where an LLM call is a method-call chain with a receiver whose type name ends in `ChatClient`, `ChatModel`, `ChatLanguageModel`, `LanguageModel`, `OpenAIClient`, `AnthropicClient`, `ChatResponse`, `AiMessage` or `ChatCompletion`. Sinks: `ScriptEngine.eval`, `Runtime.exec`, `new ProcessBuilder(…)`/`command(…)`, `Statement.execute*`/`Connection.prepareStatement`, `JdbcTemplate`/`NamedParameterJdbcTemplate` `query*`/`update`/`execute`, `ExpressionParser.parseExpression` (SpEL). Model output is attacker-influenced whenever the prompt carries untrusted text (a document, an e-mail, a web page), so this turns prompt injection into code, command or SQL execution. Validate against an allow-list, or have the model fill parameters of a fixed operation (tool calls with typed arguments) instead of producing code. *(Only direct flow, one local deep: output that passes through any other method call first is treated as validated.)* |
| `CK-LLM-API-KEY` | W | A string literal shaped like an LLM provider key, whatever the variable is called: OpenAI `sk-…`/`sk-proj-…` and Anthropic `sk-ant-…` (prefix plus at least 20 key characters), Google `AIza` plus 35. CK-HARDCODED-SECRET matches by variable name (`api_key`, `token`, `secret`, …), so `openAiKey = "sk-…"` passes it; a leaked LLM key is billed usage and access to the account's data. *(Placeholders (`sk-xxxx…`, `…your…`, `…example…`, `…placeholder…`) are silent; a literal that CK-HARDCODED-SECRET already reports by its variable name is left to that rule, so one leak yields one finding.)* |

### 6.6 Pack `performance`

| ID | Sev | Detection |
|---|---|---|
| `CK-STR-CONCAT-LOOP` | W | Founding rule — §5.6. |
| `CK-REGEX-IN-LOOP` | W | Inside any loop body: `Pattern.compile(<constant>)`, or `String.matches/replaceAll/replaceFirst/split(<constant regex>)` — recompiles the regex every iteration. Suggest a `static final Pattern`. *(`String.split` with a single non-meta character is exempt — the JDK fast-paths it.)* |
| `CK-KEYSET-GET` | W | Enhanced-`for` over `m.keySet()` whose body calls `m.get(key)` on the same map symbol with the loop variable — one hash lookup per entry wasted. Suggest `entrySet()`. |
| `CK-BOXED-ACCUMULATOR` | W | Compound assignment (`+=`, `*=`, …) inside a loop whose LHS is a **boxed** `Integer/Long/Double` variable declared outside the loop — every iteration unboxes, computes, and re-boxes (allocation per iteration). Suggest the primitive type. |
| `CK-CONTAINS-IN-LOOP` | I | `list.contains(...)`/`list.indexOf(...)` on a `List`-typed receiver declared outside the loop, invoked inside a loop — O(n·m) scanning. Suggest building a `HashSet` before the loop. |
| `CK-NEW-WRAPPER` | W | `new Integer/Long/Double/Float/Short/Byte/Character/Boolean(...)` (deprecated-for-removal boxing constructors) and `new String(String)` — pure allocation waste. Suggest `valueOf` / the literal. |

### 6.7 Pack `api-misuse`

| ID | Sev | Detection |
|---|---|---|
| `CK-GENERIC-MISMATCH` | E | Founding rule — §5.9. |
| `CK-IMMUTABLE-MUTATE` | E | Mutator call (`add`, `remove`, `set`, `put`, `clear`, `addAll`, `sort`, …) on a receiver whose value provably originates (same method, direct assignment chain) from `List.of/Set.of/Map.of/Collections.emptyList/emptyMap/unmodifiable*` → guaranteed `UnsupportedOperationException`; or `add/remove` on `Arrays.asList(...)` (fixed-size). |
| `CK-TOARRAY-CAST` | E | Cast of a no-arg `Collection.toArray()` result to any array type other than `Object[]`: `(String[]) list.toArray()` — the method returns `Object[]`, guaranteed `ClassCastException`. Suggest `list.toArray(new String[0])` or `toArray(String[]::new)`. |
| `CK-REGEX-META-LITERAL` | E | `split`/`replaceAll`/`replaceFirst`/`matches` whose regex argument is a literal consisting of a single bare metacharacter (`.` `|` `$` `^` `*` `+` `?` `(` `)` `[` `{` `\`) — `"file.txt".split(".")` returns an **empty array** (`.` matches everything); `(`/`[` throw `PatternSyntaxException` at runtime. Suggest `Pattern.quote(".")` or `"\\."`. |
| `CK-LOCALE-CASE` | I | `toUpperCase()`/`toLowerCase()` (no-arg, default-locale) whose result feeds `equals`/`switch`/`Map` key usage — Turkish-ı breaks case-insensitive protocol comparisons. Suggest `Locale.ROOT` or `equalsIgnoreCase`. |
| `CK-COMPUTE-IF-ABSENT-MOD` | E | Lambda passed to `Map.computeIfAbsent/computeIfPresent/compute/merge` whose body structurally modifies the **same map symbol** (`put`, `remove`, `clear`, another `compute*`) — `HashMap` throws `ConcurrentModificationException` since JDK 9 (and silently corrupted before that). Restructure to compute the value first, then insert. |
| `CK-REMOVE-INT-AMBIGUOUS` | W | `list.remove(intExpr)` on a `List<Integer>` — overload resolution picks `remove(int index)`, not `remove(Object)`: `list.remove(1)` removes the element **at index 1**, not the value `1` (and may throw `IndexOutOfBoundsException`). Use `list.remove(Integer.valueOf(1))` for by-value removal. |
| `CK-REGEX-GROUP-INDEX` | E | A capturing group the pattern does not have. Counts capturing groups in a compile-time-constant regex (plain `(` and named `(?<name>`, skipping escapes, character classes, and the non-capturing `(?:` / `(?=` / `(?<=` forms), then flags (a) `matcher.group(n)` with `n` > count, where the matcher is traceable to `Pattern.compile(literal)` through a variable or an inline chain, and (b) a `$n` reference in a constant `replaceAll`/`replaceFirst` replacement whose leading digit exceeds the count — matching `Matcher`'s own digit-consuming parse. Both throw `IndexOutOfBoundsException: No group n` on the first execution. *(Non-constant patterns, matchers with no traceable pattern, `group(String)`, escaped `\\$`, and in-range indices are all exempt.)* |
| `CK-PRIMITIVE-ARRAY-VARARGS` | W | A single argument of **primitive array** type passed to `Arrays.asList` or `Stream.of` (receiver resolving to `java.util.Arrays` / `java.util.stream.Stream`). Varargs spreading needs a reference array, so `T` is inferred as `int[]` and the result holds the array as **one** element: `size() == 1`, `contains(x)` always false, `toString` prints `[I@…`. Nothing throws. Suggest `Arrays.stream(a).boxed().toList()` / `Arrays.stream(a)`. *(Exempt reference arrays, which spread correctly; exempt a call with several arguments (genuine varargs); exempt an explicitly written declaration whose type argument is an array — `List<int[]> rows = Arrays.asList(row);` — but not the same thing inferred through `var`, which is the bug rather than a statement of intent.)* |
| `CK-IMMUTABLE-FACTORY-DUPLICATE` | E | The same statically-known value twice among `Set.of` elements, `Map.of` keys (even argument positions), or `Map.ofEntries(Map.entry(k, v), …)` keys. Value identity = literal/constant-field value keyed by its runtime type, or an enum constant's qualified name. Both factories reject duplicates → guaranteed `IllegalArgumentException: duplicate element/key`, typically as `ExceptionInInitializerError` from a `static final` table. *(`List.of` permits duplicates and is never flagged; non-constant arguments that might coincide are not flagged; `HashSet`/`HashMap` are exempt by contract — they legitimately keep the last value.)* |
| `CK-IMMUTABLE-FACTORY-NULL` | E | A `null` literal (bare, parenthesized, or cast — `(String) null`) in any argument of `List.of`/`Set.of`/`Map.of`/`Map.ofEntries`/`Map.entry`/`copyOf`, receiver resolving to `java.util.List/Set/Map`. These factories forbid null by contract → guaranteed `NullPointerException`, which in a `static final` initializer surfaces as `ExceptionInInitializerError`/`NoClassDefFoundError` far from the cause. *(Exempt the null-tolerant factories `Arrays.asList`, `Collections.singletonList`, and mutable collections; exempt a non-literal argument that merely happens to be null at runtime — v1 does not track values across methods.)* |
| `CK-SYSPROP-PARSE` | W | `Boolean.getBoolean(x)` / `Integer.getInteger(x)` / `Long.getLong(x)` (receiver resolving to the `java.lang` wrapper) where `x` is not a property name: either a compile-time constant that reads as a **value** (`"true"`, `"false"`, an integer literal), or a **non-constant** expression containing no dotted string literal. These methods take a system-property *name*, not a value — the call silently returns `false`/`null` forever. Suggest `parseBoolean`/`parseInt`/`parseLong`. *(Exempt any argument carrying a dotted string constant — `"acme.debug"`, `"acme.pool." + name` — and any other compile-time constant, e.g. `"timeout"`: those are property names. Residual gap: a genuinely dynamic, undotted property name in a variable is flagged; suppress per site.)* |
| `CK-TOMAP-DUPLICATES` | I | Two-argument `Collectors.toMap(keyFn, valueFn)` — throws `IllegalStateException: Duplicate key` the first time two elements map to the same key, which is typically discovered in production data, not tests. Add the merge function (third argument) or state why keys are unique. *(Exempt when the key function is `identity()` over a `Set` source.)* |

### 6.8 Pack `nullness`

The pack shares two pieces of machinery: the **null-fact collector** built for CK-IMPOSSIBLE-COND, and a **known-nullable method list** shipped as data (`Map.get`, `System.getenv`, `System.getProperty`, `Matcher.group`, `Queue.poll/peek`, `Class.getResource*`, JDBC `ResultSet.getString/…`).

| ID | Sev | Detection |
|---|---|---|
| `CK-IMPOSSIBLE-COND` | W | Founding rule — §5.8. |
| `CK-NON-SHORT-CIRCUIT` | E | Boolean `&`/`\|` (non-short-circuit) where the LHS establishes a null-fact for `x` and the RHS dereferences `x`: `if (x != null & x.length() > 0)` — **both** sides always evaluate, so the guard doesn't guard; guaranteed NPE when `x` is null. Suggest `&&`/`\|\|`. (Reuses the CK-IMPOSSIBLE-COND fact collector.) |
| `CK-UNBOX-NPE` | E | Auto-unboxing applied directly to a nullable-by-contract expression: `int x = map.get(k);` (`Map.get` returns null on miss), or a ternary whose branches are a primitive and `null` (`cond ? 1 : null` unboxed at use). |
| `CK-NULLABLE-CHAIN` | W | Direct member access chained onto a known-nullable-returning call: `map.get(k).run()`, `System.getenv("X").trim()`, `matcher.group(1).length()` — NPE on the miss/absent case, typically the untested path. *(Only direct chains fire; a local variable checked before use does not.)* |
| `CK-OPTIONAL-OF-NULLABLE` | W | `Optional.of(expr)` where `expr` is the `null` literal, a known-nullable call, or a `@Nullable`-typed expression — NPEs exactly when `Optional.ofNullable` was intended. |
| `CK-NULL-TO-NONNULL` | E | `null` literal (or provably-null local) passed as an argument whose parameter is `@NonNull`-annotated **or** unannotated inside a `@NullMarked` scope (JSpecify semantics); also `return null` in such a method. Only fires when JSpecify/JSR-305 annotations are actually present on the target — codekoll performs no nullness inference of its own in v1. |
| `CK-OPTIONAL-GET-BARE` | I | `.get()`/`.orElseThrow()` chained **directly** onto an `Optional`-returning call (`repo.find(id).get()`) with no intervening `isPresent`/`isEmpty` guard in the same statement — collapses Optional back into an unchecked NPE-equivalent. *(Local-variable Optionals are not tracked in v1 — too flow-sensitive; only direct chains fire.)* |
| `CK-OVERRIDE-NULLNESS` | E | An override **weakens the supertype's nullness contract**: a parameter is `@NonNull` (or unannotated in a `@NullMarked` scope) where the overridden method's parameter is `@Nullable`, or the return is `@Nullable` where the overridden return is non-null. Callers dispatching through the supertype hit NPEs the compiler never sees. Fires only when JSpecify/JSR-305 annotations are present on the pair. |

### 6.9 Pack `modern`

Java 21+ platform features are where the incumbent analyzers are thinnest — most of their pattern catalogs predate records, sealed types, virtual threads, structured concurrency, and much of `java.time` in practice. This pack is codekoll's most differentiated coverage (see §1, *Prior art & differentiation*).

| ID | Sev | Detection |
|---|---|---|
| `CK-SEALED-SWITCH-DEFAULT` | W | A `switch` whose scrutinee is a **sealed** interface/class and which contains a `default` branch (or a total `case Object o`) — this defeats the compiler's exhaustiveness checking: when a new permitted subtype is added later, the switch silently routes it to `default` instead of failing compilation. Remove `default` and enumerate the cases. |
| `CK-RECORD-ARRAY-COMPONENT` | W | A `record` declaring an array-typed component — the generated `equals`/`hashCode` compare the array **by reference**, so two records with identical contents are not equal, and `toString` prints `[Ljava...`. Use `List` instead, or override `equals`/`hashCode` with `Arrays.equals`. |
| `CK-RECORD-MUTABLE-COMPONENT` | I | A `record` component typed as a mutable collection (`List/Set/Map` from an unknown source, `Date`, `Calendar`) with **no defensive copy** (`List.copyOf(...)`) in a compact constructor — callers can mutate state the record's users assume immutable. |
| `CK-VT-POOLING` | W | A virtual-thread factory (`Thread.ofVirtual().factory()`) passed to a **bounded** executor (`newFixedThreadPool`, `newSingleThreadExecutor`, custom `ThreadPoolExecutor`) — virtual threads are designed to be cheap and unpooled; pooling caps the concurrency they exist to provide. Use `Executors.newVirtualThreadPerTaskExecutor()`. |
| `CK-VT-DAEMON-PRIORITY` | E | `setDaemon(false)` on a thread known to be virtual (created via `Thread.ofVirtual()`/`startVirtualThread` in the same method) — throws `IllegalArgumentException` at runtime (virtual threads are always daemons). `setPriority(...)` on one is flagged W — it is silently ignored. |
| `CK-STRUCTURED-GET-BEFORE-JOIN` | E | Inside a `StructuredTaskScope` try block: `Subtask.get()` invoked, in statement order, **before** the scope's `join()` — throws `IllegalStateException` every time. Move the `get()` after `join()`. |
| `CK-STREAM-REUSE` | E | Two terminal operations invoked on the **same `Stream`-typed local variable** in statement order within a method — the second throws `IllegalStateException: stream has already been operated upon or closed`. Re-create the stream or collect once and reuse the collection. |
| `CK-CHRONO-UNSUPPORTED` | E | `Instant.plus/minus(n, ChronoUnit.MONTHS/YEARS/WEEKS)` or `LocalDate.plus/minus(n, ChronoUnit.HOURS/MINUTES/SECONDS)` with a constant unit — compiles cleanly, **always** throws `UnsupportedTemporalTypeException`. Convert to `ZonedDateTime`/`LocalDateTime` first, or use the unit-specific methods. |
| `CK-DURATION-CALENDAR` | I | `ZonedDateTime.plus(Duration.ofDays(n))` — `Duration` is exact seconds, so across a DST transition "+1 day" lands at the wrong wall-clock time. Use `plusDays(n)` / `Period.ofDays(n)` for calendar arithmetic. |
| `CK-ARENA-USE-AFTER-CLOSE` | E | FFM API (Java 22+): a `MemorySegment` obtained from an `Arena` used, in statement order, **after** the arena's `close()` — or a segment from an `Arena` opened in try-with-resources escaping the try block (returned/stored) — throws `IllegalStateException: already closed` (or is a use-after-free caught by the runtime). Keep segment use inside the arena's scope. |
| `CK-VT-THREADLOCAL` | I | Inside a lambda handed to a virtual thread — `Thread.startVirtualThread(…)`, `Thread.ofVirtual().start/unstarted(…)`, or `submit`/`execute` on an executor created by `Executors.newVirtualThreadPerTaskExecutor()` in the same method (receiver chain, local, or try-with-resources variable) — a `get()`/`set()`/`remove()` on a `ThreadLocal`-typed receiver. Every virtual thread starts with empty thread-locals and dies after one task, so a `ThreadLocal` cache (`withInitial(SimpleDateFormat::new)`) is rebuilt for every task and never reused, and per-task context set this way is what `ScopedValue` (final in Java 25) exists for. *(Only accesses written in the task lambda itself are seen — a `ThreadLocal` touched in a called method is a documented false negative; nested lambdas inside the task are not the task.)* |
| `CK-VT-SYNC-PINNING` | I | A `synchronized` block or method containing a call whose resolved `throws` clause declares `InterruptedException` or `java.io.IOException` (`Object.wait()`, `Thread.sleep`, `BlockingQueue.take`, socket and stream I/O), when the analyzed project targets release 21–23. On JDK 21–23 a virtual thread that blocks while holding a monitor **pins** its carrier thread: with as many pinned threads as cores, every other virtual thread stops, the classic virtual-thread deadlock. JEP 491 removed this in JDK 24, so a project whose release is 24 or later, or below 21 (no virtual threads), is silent. The release is read from the platform API javac compiled against (`Thread.ofVirtual` from 21, `Reader.of(CharSequence)` from 24), the floor of the JDKs the project supports. *(Calls inside a nested lambda or class body are not under the monitor. Native downcalls are not flagged: a native frame pins on every release with or without `synchronized`, so that shape is a separate rule, not this one.)* |
| `CK-FFM-CONFINED-ESCAPE` | E | A local `Arena` created by `Arena.ofConfined()` (plain or try-with-resources variable), or a `MemorySegment` local allocated from it, referenced inside a lambda that runs on another thread: an argument to `new Thread(…)`, `Thread.startVirtualThread`, a `Thread.Builder`'s `start`/`unstarted`, any `Executor`/`ExecutorService` method (`execute`, `submit`, `schedule`, `invokeAll`), or a `CompletionStage`/`CompletableFuture` `*Async` method. A confined arena and its segments may only be used by the thread that created the arena; every access from the other thread throws `WrongThreadException`. Use `Arena.ofShared()` for memory that crosses threads, or create the arena inside the task. *(Shared, global and automatic arenas are not tracked; a lambda run synchronously (`forEach`, `map`) stays on the owner thread and is silent; anonymous `Runnable` classes are a documented false negative.)* |
| `CK-FFM-ARENA-LEAK` | W | An `Arena.ofConfined()` or `Arena.ofShared()` call whose arena is never closed: not a try-with-resources resource, not returned, not passed to a method or constructor (ownership handed over), and — when stored in a local — that local is never closed, returned, passed on or stored in a field; when stored in a field, the class never calls `close()` on that field. Off-heap memory is not garbage-collected: every segment allocated from the arena stays reserved until the process exits. *(`Arena.ofAuto()` and `Arena.global()` are exempt by design.)* |
| `CK-FFM-REINTERPRET-UNBOUNDED` | I | `MemorySegment.reinterpret(long)` (the one-argument form) on a segment that is provably a raw native pointer: the result of a downcall (`MethodHandle.invokeExact`/`invoke`, possibly behind a cast), of `MemorySegment.ofAddress`, or of a `get`/`getAtIndex` read with an `ADDRESS` layout — directly or through a local initialized that way. The resized segment keeps the pointer's global scope: nothing ever frees the memory behind it, and nothing stops use after the native side frees it. When native code allocated the memory, attach a lifetime and a cleanup: `ptr.reinterpret(size, arena, MyLib::free)`. *(Heuristic, so INFO: memory the native library owns for its own lifetime (`getenv`) is legitimately unowned. Segments allocated from an arena already have a scope and are silent.)* |

### 6.10 Pack `frameworks`

**Silently ignored code** — the sneakiest bug class in this catalog: these compile, deploy, and run **without any error**; the annotation or contract just quietly doesn't apply. Nothing throws, so nothing appears in logs — the transaction isn't there when you need the rollback, the test never actually ran. Generic analyzers barely touch this class.

Scope note: these rules match annotations by qualified name where the framework is on `--classpath`, degrading to simple-name matching when it isn't (attribution tolerance). The whole pack self-disables at zero cost when a compilation unit contains no framework annotations. This is annotation-**shape** checking against documented framework contracts — codekoll does not model framework runtime semantics.

| ID | Sev | Detection |
|---|---|---|
| `CK-PROXY-ANNOTATION-INVISIBLE` | E | `@Transactional`, `@Cacheable`, `@Async`, `@Retryable`, or `@Scheduled` on a **private, final, or static** method — Spring's proxy mechanism cannot intercept these, so the annotation is silently ignored: no transaction, no cache, runs synchronously. Make the method public and non-final, or move it to a collaborator bean. |
| `CK-PROXY-SELF-INVOKE` | W | A method calls another method **of the same class** that carries `@Transactional`/`@Async`/`@Cacheable` via plain `this`-dispatch — the call never crosses the proxy, so the annotation silently doesn't apply on this path (class-local analysis). Inject the bean into itself or extract the annotated method to another bean. |
| `CK-INJECT-STATIC` | E | `@Autowired`, `@Value`, `@Inject`, or `@PersistenceContext` on a **static** field — DI containers skip static fields silently; it stays `null` and NPEs at first use (or worse, never used and misleads readers). |
| `CK-ENTITY-CONTRACT` | E | A JPA `@Entity`/`@Embeddable` class that is `final` or lacks a no-arg constructor (default or explicit, non-private) — Hibernate/JPA proxying and hydration fail at runtime with provider-specific errors far from this class. `final` methods on an `@Entity` flagged W (breaks lazy-loading proxies). |
| `CK-TEST-INVISIBLE` | E | A `@Test`/`@ParameterizedTest`/`@RepeatedTest` method that is **private or static or returns non-void** — JUnit silently skips it (JUnit 4) or fails discovery quietly in common setups (JUnit 5): the test reports green *by never running*. Also flags `@Test` on a class with no test engine visible. |
| `CK-SLF4J-PLACEHOLDER` | E | SLF4J/Log4j2 logging call with a **constant** format string: count `{}` placeholders vs arguments, honoring the trailing-`Throwable` convention — a mismatch silently truncates the message or drops arguments. (Reuses the CK-FORMAT-MISMATCH parsing machinery.) |
| `CK-LOG-EXCEPTION-LOST` | W | In a `catch` block, a logging call that includes the caught exception only via string concatenation or `e.getMessage()` — the **stack trace is lost**; `getMessage()` is frequently null. Pass the exception as the final argument: `log.error("Payment failed for {}", orderId, e);`. |
| `CK-TX-LAZY-RETURN` | W | A `@Transactional` method whose declared return type is a lazy result consumed after it returns: `Stream`/`IntStream`/`LongStream`/`DoubleStream` or `StreamingResponseBody`. The transaction commits and the persistence context closes when the method returns, before the caller pulls the first element, so a streaming query fails with a closed `ResultSet`/session and lazy associations throw `LazyInitializationException`. Collect inside the method (`toList()`), or move the `@Transactional` boundary to the code that consumes the stream. *(Exempt when every `return` is an in-memory stream: `.stream()` on a `Collection`, `Stream.of`, `Arrays.stream`. `Flux`/`Mono` are not flagged: with a reactive transaction manager `@Transactional` on a publisher is the supported pattern.)* |
| `CK-ASYNC-THREAD-CONTEXT` | I | A read of thread-bound context — `SecurityContextHolder.getContext()`, `MDC.get`/`getCopyOfContextMap`, `LocaleContextHolder.getLocale`/`getTimeZone`/`getLocaleContext`, `RequestContextHolder.currentRequestAttributes`/`getRequestAttributes` — inside an `@Async` method or inside a lambda passed to a `CompletionStage` `*Async` method (`supplyAsync`, `thenApplyAsync`, …). These holders are `ThreadLocal`s filled for the request thread; on the async thread they are empty: `null` authentication, missing MDC keys, the default locale, or `IllegalStateException` from `currentRequestAttributes()`. Read the value before the hand-off and pass it in. *(Heuristic, so INFO: a `TaskDecorator` or context-propagation library configured elsewhere can copy the context for `@Async`. Writes (`MDC.put`) are not flagged, and a value read before the hand-off and captured by the lambda is silent.)* |
| `CK-TX-READONLY-WRITE` | W | Inside a method whose effective `@Transactional` has `readOnly = true` (the method's own annotation, else the class's): a call to `save`/`saveAll`/`saveAndFlush`/`delete`/`deleteAll`/`deleteById`/`deleteAllById`/`persist`/`merge`/`remove` on a receiver whose type name ends in `Repository`, `Dao`, `EntityManager` or `Session`, or a call to any method annotated `@Modifying`. Hibernate runs read-only transactions with flushing disabled and the driver may mark the connection read-only, so the write is silently never flushed, or fails with a read-only connection error only in production. Drop `readOnly = true` from this method, or move the write to a read-write transactional method. *(A method-level `@Transactional` without `readOnly` overrides a read-only class annotation; calls inside lambdas run whenever the lambda runs and are still flagged.)* |
| `CK-SEALED-SUBTYPES-DRIFT` | W | A `sealed` class or interface annotated `@JsonSubTypes` or `@XmlSeeAlso` whose list omits a permitted subtype, read from the attributed `TypeElement.getPermittedSubclasses()`. Every concrete permitted subtype must be listed; an abstract or interface subtype is covered when it is listed or, if itself sealed, when all of its own permitted subtypes are. javac checks `switch` exhaustiveness over the `permits` clause but never the annotation list, so adding a subtype compiles, and deserializing it fails at runtime (`InvalidTypeIdException: Could not resolve type id`). Gson's `RuntimeTypeAdapterFactory.of(Shape.class)` on a sealed type is checked the same way against its `registerSubtype(X.class, ...)` calls (#134), reported at `of(...)`, when every registration is in view: chained on it, or on a local holding it whose other uses only pass it to `registerTypeAdapterFactory` (Gson then fails with `JsonParseException: cannot serialize ...; did you forget to register a subtype?`). Jackson's `registerSubtypes(X.class, ...)` and `registerSubtypes(new NamedType(X.class, ...))` on a local mapper (`new ObjectMapper()`, `new JsonMapper()`, any `new ...Mapper()`) are checked the same way, reported at the mapper's declaration: the call names no base type, so the base is each registered class's outermost sealed supertype (#134). *(Exempt: a Jackson mapper that is passed on, returned, stored, given a module (`registerModule`, `findAndRegisterModules`), a subtype resolver or a copy, or a non-literal class, and a base that carries `@JsonSubTypes` itself (the annotation is checked on its own, so a partial list completed by `registerSubtypes` is still reported, #208) or writes class names; a Gson factory that is returned, stored in a field, handed to another method or given a non-literal class, whose other subtypes may be registered out of view; `@JsonTypeInfo(use = Id.CLASS / MINIMAL_CLASS)`, which serializes the class name and needs no list; non-sealed types, whose subtypes cannot be enumerated; a `non-sealed` abstract subtype, whose implementations cannot be enumerated either.)* |
| `CK-RECORD-BINDING-TRAP` | W | A binding contract the type cannot meet: (a) `@Entity` on a `record` — JPA instantiates entities through a no-arg constructor and proxies them by subclassing, and a record is final with only its canonical constructor, so the persistence unit fails to start (`CK-ENTITY-CONTRACT` checks classes only); (b) `@ConfigurationProperties` on a class that Spring Boot binds JavaBean-style (no `@ConstructorBinding`, and no single parameterized constructor: a no-arg constructor, the default one, or several), with a `final` instance field of a primitive, boxed or `String` type — JavaBean binding needs a setter, so that property is silently never bound and keeps its default. *(`@Embeddable` records are not flagged: Hibernate 6.2+ supports them. `@ConfigurationProperties` records are not flagged: Spring Boot 3 constructor-binds them without `@ConstructorBinding`, and Boot 2 fails loudly at startup. Final collection or nested-object fields are bound through their getters and are silent.)* |

### 6.11 Pack `pqc`

Asymmetric algorithms that a large quantum computer breaks with Shor's algorithm. The code is
classically sound, so the pack warns and no rule defaults to ERROR: at the default
`--fail-on error` it cannot fail a build. Names are classified by `pqc-catalog.tsv`, generated
from the JDK provider registry (names, aliases, OIDs) plus TLS named groups, TLS signature schemes
and XML DSig `SignatureMethod` URIs; `PqcCatalogCompletenessTest` fails the build when the running
JDK exposes a name the catalog does not classify. Guidance names ML-KEM (FIPS 203) and ML-DSA
(FIPS 204) as built into the target platform when the analyzed release's `NamedParameterSpec`
has the constants JDK 24 added. Below that release the advice adds that JDK 17.0.21.1 and
21.0.13.1 register both by name (provider listing and round trip run on Oracle 17.0.21.1 and
21.0.13.1; Temurin 17.0.21.1+2 and 21.0.13.1+2 and Corretto 17.0.21_1 and 21.0.13_1 ship the same
provider registrations, read from their images; `javax.crypto.KEM` is Java 17 API since Java SE 17
Maintenance Release 1), and Bouncy Castle PQC otherwise. The pack never rewrites code.
Design record: `specs/001-pqc-migration-scanner/`.

| ID | Sev | Detection |
|---|---|---|
| `CK-PQC-KEY-EXCHANGE` | W | Constant names at `KeyAgreement.getInstance` (DiffieHellman, ECDH, XDH, X25519, X448, with aliases and OIDs), `KEM.getInstance("DHKEM")`, `Cipher.getInstance` of RSA in any transformation or HPKE; `SSLParameters.setNamedGroups`; `SSLParameters.setCipherSuites`, `SSLSocket`/`SSLServerSocket`/`SSLEngine.setEnabledCipherSuites` and the first argument of `new SSLParameters(cipherSuites[, protocols])` naming a TLS 1.2 suite with RSA, DH(E) or ECDH(E) key exchange; `System`/`Security.setProperty` for `jdk.tls.namedGroups`, `jdk.tls.client.cipherSuites`, `jdk.tls.server.cipherSuites` and `https.cipherSuites` (names verified against the JDK 26 implementation classes); a TLS protocol list without `TLSv1.3`, which rules out every post-quantum group, at `SSLParameters.setProtocols`, the second argument of `new SSLParameters(cipherSuites, protocols)` (one finding per constructor: the protocol list when it leaves out `TLSv1.3`, its message naming the TLS 1.2 suites passed with it and, when every suite is a constant and none is a TLS 1.3 suite, saying to add one, since JSSE drops a protocol no enabled suite can run; the suites otherwise; nothing when the protocol list names a DTLS version, which has no TLS 1.3 suite to move to), `SSLSocket`/`SSLServerSocket`/`SSLEngine.setEnabledProtocols`, and `System.setProperty` for `jdk.tls.client.protocols`, `jdk.tls.server.protocols` and `https.protocols` (a `Security.setProperty` of these keys has no effect, verified on Oracle 27.0.1.1); JWE key-management constants; constructor calls of Bouncy Castle and Nimbus classes that encrypt, encapsulate or agree classically (`RSAEngine`, `ElGamalEngine`, `SM2Engine`, `IESEngine`, `RSAKEMGenerator`, `ECIESKEMGenerator`, `ECDHBasicAgreement`, `X25519Agreement`, the pairing-based `SM9Engine`, `SM9KEMGenerator`, `SAKKEKEMSGenerator` and `SM9KeyExchange` and Bouncy Castle's `SM9`/`SM9-KEM` JCA names, `CramerShoupCoreEngine`, `NaccacheSternEngine` (identity-based SM9 and SAKKE, and the additively homomorphic Naccache-Stern, get advice saying what has no post-quantum counterpart), CMS `JceKeyTransRecipientInfoGenerator`/`JceKeyAgreeRecipientInfoGenerator`, PKIX `BcRSAAsymmetricKeyWrapper`, Nimbus `RSAEncrypter`/`ECDHEncrypter`/`X25519Encrypter`, and the rest of the `*_CLASS` rows in `pqc-catalog.tsv`); Google Tink 1.24 hybrid encryption, when the owner type is in `com.google.crypto.tink` (`EciesParameters.builder()`, `EciesAeadHkdfPrivateKeyManager`'s template methods, `HybridKeyTemplates.createEciesAeadHkdfKeyTemplate(...)`, the classical `HpkeParameters.KemId.DHKEM_*` ids and their proto twins `HpkeKem.DHKEM_*` (`com.google.crypto.tink.proto`), the ECIES and classical HPKE constants of `PredefinedHybridParameters` and `HybridKeyTemplates`, the ECIES and `DHKEM_*` key template names given to `KeyTemplates.get` or `KeysetHandle.generateEntryFromParametersName`, and the subtle ECIES and RSA-KEM classes (`EciesAeadHkdfHybridEncrypt.create(key)`, `EciesEncrypt.create(key)`, `new EciesHkdfSenderKem(key)`, `new RsaKemHybridEncrypt(...)`; a subtle ECIES KEM beside ML-KEM in one method is the hybrid's classical half, as Bouncy Castle's is); the same gaps as for Tink signatures); Apache SSHD 2.20.1 `BuiltinDHFactories` constants whose owner type is in `org.apache.sshd` (`dhg*`, `ecdhp*`, `curve25519`, `curve448`), the same factories picked by wire name with `BuiltinDHFactories.fromFactoryName`/`resolveFactory("curve25519-sha256")` or by Java name with `valueOf("curve25519")` (judged like the constant, including inside an ordered list; a local list built with single-argument `add(C)` or `add(DH2KEX.apply(C))` calls counts as an ordered list in source order when every entry is in view, that is when it starts empty, every entry is such a constant and it is only otherwise passed to a `set...` call, so a classical entry added before `mlkem768x25519` is an order problem rather than the post-quantum one's hybrid partner, #150; a post-quantum one counts as that constant, and never as a JCA exchange's hybrid partner; names resolve ignoring case against the wire names of SSHD's own constants, which also classify the parsed lists below, so a name only JSch knows, such as `diffie-hellman-group14-sha256@ssh.com`, names nothing), and SSHD lists parsed from SSH wire names (`BuiltinDHFactories.parseDHFactoriesList("curve25519-sha256,ecdh-sha2-nistp256")`, one constant name per argument, or the same string as the second argument of `SshConfigFileReader.configureKeyExchanges(manager, "...", ...)`, which parses it so), judged as one ordered list like a JSch `kex` setting, with SSHD's advice (SSHD splits on ',' without trimming, so an entry with spaces around it names no factory and is skipped; an unknown name may be a registered extension and leaves the list alone; a list without a post-quantum entry is silent in a method that starts from SSHD's defaults (except for `configureKeyExchanges`, which replaces the manager's list) or names a post-quantum SSHD key exchange, as for constants, and a parsed list holding one counts as that name for constants too); the `Collection` and `String...` overloads too, given `List.of(...)`, `Arrays.asList(...)` or `new String[] {...}` of constants, one name per element without a split on ','; these calls statically imported and written bare count the same; not yet a `Collection` or array built otherwise, or a `KexAlgorithms` property set other than below. A constant `KexAlgorithms` list set with SSHD's `PropertyResolverUtils.updateProperty(resolver or map, "KexAlgorithms", "...")` (key as a literal or constant, matched exactly) counts as the list `configureKeyExchanges(manager, PropertyResolver, ...)` reads: 2.20.1's `getKexFactories` parses that property with `parseDHFactoriesList` (javap -c), so it is judged like `configureKeyExchanges` with a string, with advice to drop the property to keep SSHD's defaults. SSH key exchange is an ordered list in which the client's first entry the server also supports wins (RFC 4253, 7.1; SSHD's `AbstractSession.negotiate()` does the same): classical constants written ahead of a post-quantum one in the same `Arrays.asList`/`List.of`/`Stream.of`/`ImmutableList.of` call or array get one message, at the first, to move the post-quantum one to the front. A server's list gets the same message, though a client that prefers post-quantum still gets it there, as for TLS groups. SSHD signature lists are one finding at the first entry, naming every constant. Bouncy Castle OpenPGP 1.87 chooses by `PublicKeyAlgorithmTags` id (matched as the first id argument of `new Jca/BcPGPContentSignerBuilder`, `new Jca/BcPGPKeyPair`, the key converters' `Jca/BcPGPKeyConverter.getPGPPublicKey(...)`, which wrap a key like `JcaPGPKeyPair` (also called bare in a converter subclass), the signer builder `OpenPGPImplementation.pgpContentSignerBuilder(keyAlgorithm, hash)`, the verifier choice `Jca/BcPGPContentVerifierBuilderProvider.get(keyAlgorithm, hash)` (a signature, like a signer builder), and the key packets `new PublicKeyPacket`/`PublicSubkeyPacket(version?, algorithm, date, key)` of `org.bouncycastle.bcpg`), by `PGPKeyPairGenerator` method (`generateX25519KeyPair()`, ...) or by `OpenPGPKeyGenerator` method (`classicKey`, `signOnlyKey`, `singletonRSAKey`, ...), or by a builder method left to its default callback (1.87, javap -c: `withPrimaryKey()` and `addSigningSubkey()` generate Ed25519, `addEncryptionSubkey()` X25519; also `KeyPairGeneratorCallback.Util.primaryKey()`/`signingKey()`/`encryptionKey()` and `PGPKeyPairGenerator.generatePrimaryKey()`/`generateSigningSubkey()`/`generateEncryptionSubkey()`), with owners in Bouncy Castle's packages; each site goes to the rule of its use: encryption here (including the whole-key generators, which all make a classical encryption subkey), signatures to `CK-PQC-SIGNATURE` (a signing or dual-use id passed to a signer builder; an encryption-only id there is skipped), keys that do both (`RSA_GENERAL`, `ELGAMAL_GENERAL`, `generateRsaKeyPair`) to `CK-PQC-KEY-MATERIAL`, which stays silent when a JCA generator of the same family in the method already reported the key. The advice notes that Bouncy Castle generates post-quantum algorithms only for version 6 keys, except that an ML-KEM-768+X25519 subkey may join a version 4 key (read from `PublicKeyUtils.isAlgorithmAllowedForKeyVersion`). An id may be written qualified, statically imported or inherited from `PublicKeyAlgorithmTags`, written as an integer literal or a constant holding one (a project's `static final int`, a `final` local, or an effectively final local initialised with a literal) (`new JcaPGPKeyPair(1, pair, date)` as `RSA_GENERAL`, by the 1.87 tag values; the algorithm is the last of the leading int arguments, since a key version may come first, and a signer builder's first), or held in an effectively final local or a field nothing can change initialised with one (a chain such as `int b = a` is followed up to 4 deep; a field is followed when it is `final`, or `private` and never assigned, incremented or compound-assigned in its compilation unit, #150; a package-private or wider non-final field is not, as another class could assign it; `++`/`--` count as a reassignment). Not covered: ids compared or read at run time (they choose nothing). PGPainless (pgpainless-core 2.0.5 and 1.7.8, read with javap), whose every key type is classical: `KeyType`'s factories (`RSA` here under `CK-PQC-KEY-MATERIAL` as a dual-use key, `ECDH`, `XDH_LEGACY`, `X25519` and `X448` here, `ECDSA`, `EDDSA_LEGACY`, `Ed25519` and `Ed448` under `CK-PQC-SIGNATURE`, also through Kotlin's `KeyType.Companion`) and `KeyRingTemplates`' `rsaKeyRing`, `simpleRsaKeyRing`, `simpleEcKeyRing` and `modernKeyRing` (here, as whole keys with a classical encryption subkey), each resolved to its class in `org.pgpainless.key.generation`; the advice adds that PGPainless has no post-quantum key type, and that `PGPainless._buildKey()` returns Bouncy Castle's `OpenPGPKeyGenerator`, which does. The reserved ids `AEDH` and `AEDSA` are unclassified and silent. JSch 2.28.9: a constant `"kex"` list (key as a literal or constant field) passed to `JSch.setConfig`/`Session.setConfig` (owner in `com.jcraft.jsch`), put into a `Properties`/`Hashtable` (`put`, `setProperty`), or set as the `jsch.kex` system property, is one ordered list of SSH wire names: led by `mlkem*` or `sntrup761*` its classical entries are the fallback; with classical entries ahead of the first post-quantum one, those are reported as an order problem; without one, every classical entry is reported with advice to drop the setting (JSch's default leads with `mlkem768x25519-sha256`) or to lead with it, or, when the JSch on the classpath has no `DH25519MLKEM768`, to upgrade first. The advice says that below Java 24 JSch needs Bouncy Castle 1.84 or later for ML-KEM and drops an entry it cannot run without an error; a list led by such an entry is silent all the same (a false negative the pack accepts). JSch signature lists are reported under `CK-PQC-SIGNATURE`: a constant `server_host_key`, `PubkeyAcceptedAlgorithms`, `PubkeyAcceptedKeyTypes` or `ca_signature_algorithms` list (the same key forms, setters and owners as `kex`, and the `jsch.server_host_key`, `jsch.client_pubkey` and `jsch.ca_signature_algorithms` system properties), one finding naming every entry. Every signature name and OpenSSH certificate type JSch 2.28.9 knows is classical (read with `javap`), so the advice is to inventory the keys. JSch splits these lists on ',' without trimming and compares each entry exactly, so names match case-exactly and an entry with spaces around it, which names nothing JSch negotiates, is skipped; an unknown entry, perhaps a signature the project registered, leaves the list alone. JSch is not yet covered for `OpenSSHConfig` `KexAlgorithms`/`HostKeyAlgorithms`/`PubkeyAcceptedAlgorithms`, and lists built at run time. Tink and SSHD constants count the same when statically imported and used bare (`ECDSA_P256`, `curve25519`), resolved to the field so that only the libraries' own constant types match; Tink's static calls count the same when statically imported and written bare (`ecdsaP256Template()`, `builder()`, `createEcdsaKeyTemplate(...)`, `get("ECDSA_P256")`, `generateEntryFromParametersName(...)`), resolved to the method so that only a static method declared by Tink's own classes matches. So do the JDK's `NamedParameterSpec` fields (`X25519`, resolved to `java.security.spec.NamedParameterSpec`) and JOSE algorithm constants (`ES256`, `RSA_OAEP_256`, resolved to a field whose owner has a JOSE type's simple name, as the qualified form is matched; a use inside that type or a subtype, and a `case` label, are not reported, since a project type of the same name could be the owner). An `import static` declaration is never itself a finding. `BuiltinDHFactories.VALUES`, `BuiltinDHFactories.values()` or `EnumSet.allOf(BuiltinDHFactories.class)` handed on as a list (the last two build the same list at run time in the same order, declaration order by JLS 8.9.3 and ordinal order by the EnumSet contract, #150; they may pass through `Arrays.asList`, `List.of`, `List.copyOf`, `EnumSet.copyOf` or `Collections.unmodifiable*` first, but not a stream or `Set.of`, whose order is unspecified; an argument of a call or creation, such as `NamedFactory.setUpTransformedFactories(false, VALUES, DH2KEX)` or `new ArrayList<>(VALUES)`) is judged as the enum's constants in declaration order, since 2.20.1 builds it with `EnumSet.allOf` (javap -c): `dhg1` and 14 other classical entries come before `mlkem768x25519`, an order problem whose advice is `DEFAULT_KEX_PREFERENCE` or a list led by a post-quantum entry; iterated, streamed or tested (`contains`, `containsAll`, `removeAll`, `retainAll`) it chooses nothing. Not yet covered: lists built with `add()` in the wrong order. One finding per call, listing the vulnerable names. A TLS named-group list is ordered: with a classical group ahead of its post-quantum group (`{"x25519", "X25519MLKEM768"}`) the finding names the groups ahead of it, because the client's order decides (handshakes on Temurin 25.0.5 and Oracle 27.0.1: that client list negotiated `x25519` with a server preferring the hybrid group; the same list on the server side negotiated the hybrid group with a client preferring it). The message names the fix for the site: the hybrid group `X25519MLKEM768` first for TLS groups (JDK 25.0.5+ and 27+ offer it and enable it by default, verified on Temurin and Oracle 25.0.5 and Oracle 27.0.1; Oracle 21.0.13 and OpenJDK 24.0.1 lack it and skip the name, handshake verified), TLS 1.3 for TLS 1.2 suites, adding `TLSv1.3` for a protocol list, ML-KEM plus AES/GCM for RSA, ECIES and HPKE encryption, ML-KEM behind the same API for a classical KEM (`DHKEM`, Bouncy Castle RSA-KEM and ECIES-KEM classes), an ML-KEM hybrid for key agreement, an ML-KEM JWE algorithm once the JOSE library has one, Tink's X-Wing KEM (ML-KEM-768 with X25519, run through Conscrypt) for Tink hybrid encryption, and `BuiltinDHFactories.mlkem768x25519` first (or SSHD's `DEFAULT_KEX_PREFERENCE`, which leads with `sntrup761x25519` and `mlkem768x25519`) for SSHD, with Bouncy Castle on the classpath: SSHD runs both through it and leaves them out of its defaults without it. Apache SSHD's `SecurityUtils.getKeyAgreement("ECDH")` and `getCipher("RSA/...")` count as the JCA factories they wrap (see `CK-PQC-SIGNATURE`). Google Tink's subtle `EllipticCurves.computeSharedSecret` and `X25519.computeSharedSecret` count as `KeyAgreement` ECDH and X25519 (see `CK-PQC-SIGNATURE`). Google Tink's `EngineFactory.KEY_AGREEMENT` and `EngineFactory.CIPHER` count as `KeyAgreement` and `Cipher` (see `CK-PQC-SIGNATURE`). *(Exempt: ML-KEM names; symmetric and password-based ciphers; TLS 1.3 suites; a TLS named-group list led by a post-quantum group (`X25519MLKEM768`, or one of the IANA groups `SecP256r1MLKEM768`, `SecP384r1MLKEM1024`, `MLKEM512`, `MLKEM768`, `MLKEM1024` that BCJSSE 1.87 accepts), which keeps classical groups only as fallback; Tink's `KemId.X_WING`, the proto `HpkeKem.X_WING`/`ML_KEM768`/`ML_KEM1024` and `HPKE_XWING_HKDF_SHA256_CHACHA20_POLY1305`, SSHD's `mlkem*` and `sntrup761*` key exchanges; a classical SSHD key exchange written after a post-quantum one in the same list (the fallback), or outside such a list in a method that names a post-quantum one or starts from SSHD's defaults (`getKeyExchangeFactories()`, `setUpDefaultKeyExchanges`, `DEFAULT_KEX_PREFERENCE`), prefer false negatives; an SSHD constant that is compared (`==`, `!=`, a `case` label), tested or dropped (`remove`, `contains`, `equals`, `indexOf`) or read (`getName()`, `isSupported()`, ...), which chooses nothing; a Tink name whose owner type is outside `com.google.crypto.tink`; a JSch `kex` list or SSHD parsed list led by a post-quantum entry, or holding an entry the catalog does not know (perhaps a key exchange the project registered; the extension markers `ext-info-*` and `kex-strict-*` excepted); a TLS protocol list that includes `TLSv1.3` in any position (the highest version both sides enable wins), that has an element which is not a constant or not a protocol name the JDK accepts, which it matches exactly (it could be the missing `TLSv1.3`), that is empty, or that names a DTLS version (the JDK has no DTLS 1.3); `SSLContext.getInstance("TLSv1.2")`, which limits only the client side (its server engines still enable TLS 1.3 on every JDK probed, Oracle 17.0.21 to 27.0.1), so reporting it would be a false positive on every server; non-constant names, except an effectively final local initialised with a constant; a `KeyAgreement`, `KEM`, library agreement or library KEM in a method that also requests ML-KEM (JCA or Bouncy Castle `MLKEMGenerator`; a TLS group list naming a post-quantum group, or Tink's `KemId.X_WING`, configures a protocol of its own and does not count), which is the hybrid transition; a Bouncy Castle engine created as a constructor argument of a library signer, directly or through an encoding (`new PSSSigner(new RSAEngine(), ...)`, `new GenericSigner(new PKCS1Encoding(new RSAEngine()), ...)`), or held in an effectively final local, possibly through an encoding in another local, whose every use is such an argument (`RSAEngine engine = new RSAEngine(); new PSSSigner(engine, ...)`), followed at most four locals deep, which signs and is reported by `CK-PQC-SIGNATURE` (a field, a reassigned or unused local, or any other use of the local keeps the finding); sources under `src/test`, `src/tests`, `src/testFixtures`, `src/integrationTest`, `src/it`.)* |
| `CK-PQC-SIGNATURE` | W | Constant names at `Signature.getInstance` (every RSA, RSASSA-PSS, DSA, ECDSA and EdDSA variant, aliases such as `DSS`, `RawDSA`, `PSS`, and OIDs); `SSLParameters.setSignatureSchemes`; the `jdk.tls.client.SignatureSchemes` and `jdk.tls.server.SignatureSchemes` properties; `XMLSignatureFactory.newSignatureMethod` with an RSA, RSA-PSS, DSA, ECDSA or EdDSA `SignatureMethod` constant or URI; JWS algorithm constants; the JCA name that is the first argument of any `new JcaContentSignerBuilder("SHA256withRSA", ...)` constructor (Bouncy Castle PKIX; `("RSASSA-PSS", pssSpec)` included); constructor calls of Bouncy Castle signers, signer builders and verifier builders (`RSADigestSigner`, `PSSSigner`, `X931Signer`, `GenericSigner`, `ECDSASigner`, `DSASigner`, `Ed25519Signer`, `SM2Signer`, `BcRSAContentSignerBuilder`, `BcRSAContentVerifierProviderBuilder`, ...), including the schemes without a drop-in post-quantum replacement, whose advice says so: pairing-based `SM9Signer` (and the `SM9` JCA name) and `BLSSigner`, identity-based `ECCSISigner`, `BIP340Signer`, and the RSA blind signature classes `RSABlindSignatureClient`, `RSABlindSignatureServer` and `RSABlindingEngine` (an engine that blinds for a signature; created for a signer's constructor, as in `new PSSSigner(new RSABlindingEngine(), ...)`, it is that signer's and only the signer is reported, with the blind-signature advice), and Nimbus JWS signers and verifiers (`RSASSASigner`, `ECDSAVerifier`, ...); Google Tink 1.24 signature parameters, when the owner type is in `com.google.crypto.tink` (`EcdsaParameters.builder()`, `Ed25519Parameters.create()`, `RsaSsaPkcs1Parameters`/`RsaSsaPssParameters` and their JWT variants with their `Algorithm` constants (`JwtEcdsaParameters.Algorithm.ES256`, `RS*`, `PS*`) and the proto enums `JwtEcdsaAlgorithm`/`JwtRsaSsaPkcs1Algorithm`/`JwtRsaSsaPssAlgorithm`, the key managers' template methods such as `EcdsaSignKeyManager.ecdsaP256Template()`, `SignatureKeyTemplates.createEcdsaKeyTemplate(...)`, and the classical constants of `PredefinedSignatureParameters` and `SignatureKeyTemplates`; statically imported constants and static calls written bare included (`ecdsaP256Template()`, `get("ECDSA_P256")`), and the registered key template names passed as a constant to `KeyTemplates.get("ECDSA_P256")` or `KeysetHandle.generateEntryFromParametersName`, matched exactly as Tink's registry does (the names the 12 asymmetric tink 1.24.0 key managers register, `JWT_` names as JWT signatures; a template name for hybrid encryption is reported under `CK-PQC-KEY-EXCHANGE`; `ML_DSA_*`, `SLH_DSA_*`, `JWT_ML_DSA_*`, symmetric and unregistered names stay silent); Tink's subtle signers and verifiers too, `new EcdsaSignJce(...)`, `Ed25519Sign.create(key)` and the RSA ones, and the create-only `signature.subtle` and `jwt.subtle` ones (`EcdsaSigner.create(key)`, `JwtEcdsaPublicKeySign.create(key)`), matched only when the class resolves to Tink's package; Tink's subtle key generation and raw agreement helpers count as the JCA request each stands for, under its JCA name: `EllipticCurves.generateKeyPair` and `X25519.generatePrivateKey` as `KeyPairGenerator` EC and X25519, and `Ed25519Sign.KeyPair.newKeyPair` as Ed25519, and `newKeyPairFromSeed`, which loads a key from its seed, as `KeyFactory` Ed25519, `EllipticCurves.getEcPublicKey`/`getEcPrivateKey`, which load a key from its encoding, as `KeyFactory` EC, and `getNistP256Params`/`getNistP384Params`/`getNistP521Params`/`getCurveSpec` as the `ECParameterSpec` they return, and the same specs as `internal.EllipticCurvesUtil.NIST_P256_PARAMS`/`NIST_P384_PARAMS`/`NIST_P521_PARAMS`, qualified or statically imported (neither when compared: `==`, `!=`, `equals`, `contains`, `isSameEcParameterSpec` or `isNistEcParameterSpec`, also through the spec's `getCurve()` and the other getters), under `CK-PQC-KEY-MATERIAL` (`X25519.publicFromPrivate`, which derives the public half of a key already reported, is not); `PemKeyType.ECDSA_P256_SHA256.readKey(reader)` with a constant of either Tink `PemKeyType` enum, qualified or statically imported, as `KeyFactory` EC or RSA, the factory it loads the key through (RSA for the PSS constants too), under `CK-PQC-KEY-MATERIAL`, and `SignaturePemKeysetReader.Builder.addPem(pem, PemKeyType.ECDSA_P256_SHA256)` as the signature its verification key checks (ECDSA, RSASSA-PSS, RSA or Ed25519; `ML_DSA_*` stay silent), here (a `PemKeyType` variable is not matched); `SubtleUtil.toEcdsaAlgo(hash)` and `toRsaSsaPkcs1Algo(hash)`, which build the JCA signature name a later `getInstance` is given, as `Signature` ECDSA and RSA here; `EllipticCurves.computeSharedSecret` and `X25519.computeSharedSecret` as `KeyAgreement` ECDH and X25519, under `CK-PQC-KEY-EXCHANGE` with its hybrid exemption; Tink's `EngineFactory<W, T>` counts as the JCA factory `T` names, whether the receiver is a field (`EngineFactory.KEY_AGREEMENT.getInstance("ECDH")`), a local, a parameter or a new factory, so `CIPHER`, `SIGNATURE`, `KEY_AGREEMENT`, `KEY_PAIR_GENERATOR` and `KEY_FACTORY` are reported by the rule that reports their JCA factory, and `MAC` and `MESSAGE_DIGEST` are not; the `EngineWrapper<T>` it builds on and its classes count the same way (`new EngineWrapper.TKeyAgreement().getInstance("ECDH", provider)`, or a wrapper held in a local or parameter; a raw or wildcard receiver and a project class implementing or extending them are not matched); Tink's proto `EllipticCurveType` by the setter it is passed to, the only two in Tink 1.24.0 (javap over every proto builder): `EcdsaParams.Builder.setCurve(NIST_P256/P384/P521)` here, `EciesHkdfKemParams.Builder.setCurveType(...)` under `CK-PQC-KEY-EXCHANGE` (`CURVE25519` too), each resolved to Tink's own `com.google.crypto.tink.proto` classes; a variable, `setCurveValue(int)`, `UNKNOWN_CURVE` and `UNRECOGNIZED` are not reported; not yet `HpkeEncrypt/HpkeDecrypt.create` with a classical key, see #150); Apache SSHD 2.20.1 signatures, every one classical since SSHD has no post-quantum signature: `BuiltinSignatures` constants whose owner type is in `org.apache.sshd`, and signatures chosen by wire name, namely `BuiltinSignatures.fromFactoryName`/`resolveFactory("ssh-rsa")` (judged like the constant), and signatures chosen by the constant's Java name, `BuiltinSignatures.fromString("rsa")` (ignoring case, as SSHD compares `name()`) and `valueOf("rsa")` (exact), where a wire name names nothing (`fromString("ssh-rsa")` returns null), a constant list given to `parseSignatureList("...")`, `SshConfigFileReader.configureSignatures(manager, "...", lenient, ignoreUnsupported)` or a manager's `setSignatureFactoriesNameList("...")` (one string split on ',' without trimming), and `parseSignatureList`/`setSignatureFactoriesNames` with one name per argument. Names resolve ignoring case against the wire names of SSHD's own constants, as SSHD does, so a name only JSch knows (`ssh-ed448`) names nothing; an unknown name leaves the list alone. SSHD host and user keys generated with a constant key type count too: `KeyUtils.generateKeyPair(KeyPairProvider.SSH_RSA, 3072)` with one of the 8 key types it generates (`ssh-rsa`, `rsa-sha2-256`, `rsa-sha2-512`, `ssh-dss`, `ecdsa-sha2-nistp256/384/521`, `ssh-ed25519`, ignoring case as SSHD does; the `KeyPairProvider.ECDSA_SHA2_NISTP*` fields, which SSHD assigns at run time, are read by name), and a host key provider's `setAlgorithm("RSA")` with a JCA algorithm of a signing family (RSA, DSA, EC, EdDSA), which its key pair generator is created with; each method is resolved to SSHD's own `KeyUtils` or `AbstractGeneratorHostKeyProvider`. A provider left at its default algorithm (EC) is not reported (it chooses nothing in code), and neither is `SecurityUtils.createGeneratorHostKeyProvider(path)`, which returns a `BouncyCastleGeneratorHostKeyProvider` at that default (2.20.1, javap -c); so only an explicit `setAlgorithm(KeyUtils.EC_ALGORITHM)` is. SSHD's `SecurityUtils` wrappers of the JCA factories (`getKeyPairGenerator`, `getSignature`, `getKeyAgreement`, `getCipher`, `getKeyFactory`, `getAlgorithmParameters`), qualified or statically imported and resolved to SSHD's own class, are reported as that factory's `getInstance` is, by the rule that reports the factory (`getSignature("SHA256withECDSA")` and `getSignature("NONEwithEdDSA")`, the name SSHD's EdDSA provider signs Ed25519 with, here; `getKeyAgreement` and `getCipher` under `CK-PQC-KEY-EXCHANGE`, the hybrid exemption included; `getKeyPairGenerator`, `getKeyFactory` and `getAlgorithmParameters` under `CK-PQC-KEY-MATERIAL`). `SecurityUtils.resolveSecurityEntityFactory(KeyPairGenerator.class, "RSA", registrar)`, which each wrapper calls before `getInstance(algorithm)` (2.20.1, javap -c), counts as the factory its class literal names (`KeyPairGenerator`, `Signature`, `KeyAgreement`, `Cipher`, `KeyFactory`, `AlgorithmParameters`) with that algorithm (#150); a class that is not a literal, or another engine (`MessageDigest`, `Mac`), is not reported. A bare `setAlgorithm` in a provider subclass and a statically imported `generateKeyPair` count too, resolved to the same SSHD methods. A key decoder's `generateKeyPair(size)` counts as the generator its `getKeyPairGenerator()` requests, found from the receiver's type (`RSAPublicKeyDecoder.INSTANCE.generateKeyPair(2048)` as RSA; the DSS, ECDSA and Ed25519 decoders and their OpenSSH private-key twins as DSA, EC and EdDSA; the security-key decoders throw and are not reported). The `Collection` and `String...` overloads of `parseSignatureList` and `setSignatureFactoriesNames` count when given `List.of(...)`, `Arrays.asList(...)` or `new String[] {...}` of constants, one name per element without a split on ','. These list and lookup calls count statically imported and written bare too. Not yet: a `Collection` or array built otherwise; Bouncy Castle OpenPGP 1.87 signature choices (see the OpenPGP note under `CK-PQC-KEY-EXCHANGE`); JSch 2.28.9 user keys, `KeyPair.genKeyPair(jsch, KeyPair.RSA)` with a `KeyPair` type id (`DSA`, `RSA`, `ECDSA`, `ED25519`, `ED448`) and owners in `com.jcraft.jsch` (every one: JSch has no post-quantum key type), and constant JSch signature algorithm lists (`server_host_key`, `PubkeyAcceptedAlgorithms`, `PubkeyAcceptedKeyTypes`, `ca_signature_algorithms`, see the JSch note under `CK-PQC-KEY-EXCHANGE`). Bouncy Castle's static BLS12_381 scheme API (#162), whose classes have private constructors: calls of `sign`, `verify`, `aggregateVerify`, `fastAggregateVerify`, `popProve`, `popVerify` and `aggregate` on `BLS12_381BasicScheme`, `BLS12_381MessageAugmentation`, `BLS12_381ProofOfPossession` and `BLS12_381Aggregation` in `org.bouncycastle.crypto.bls`, qualified or statically imported, with the BLS advice (`keyGen` goes to `CK-PQC-KEY-MATERIAL`; `skToPk`, which derives the public key from one `keyGen` made, and `keyValidate` are not reported; a project class named like a scheme class is not matched where it is constructed, since Bouncy Castle's are never constructed). A method reference counts as the call (#166): `BLS12_381BasicScheme::sign` here and `::keyGen` under `CK-PQC-KEY-MATERIAL`, and likewise a reference to a Tink parameter factory, key-manager template or template-class method (`EcdsaSignKeyManager::ecdsaP256Template`, `EcdsaParameters::builder`), resolved to a static method of the library's own class; `KeyTemplates::get` is not, since the name it chooses is an argument. BLS assembled from the pairing primitives counts too (#167): `new BLS12_381G2HashToCurve(dst).hashToCurve(m)` in a method that also multiplies a `BLS12_381G2Point` by a scalar (`multiply`, `constantTimeMultiply`: signing) or calls `BLS12_381Pairing.pair`/`multiPair` (verifying), each method resolved to its class in `org.bouncycastle.crypto.bls` (1.87, javap), reported at `hashToCurve` with the BLS advice; a pairing or a G2 multiply without the hash, as in a KZG commitment, and the hash alone are not. The message names the fix for the site: ML-DSA (FIPS 204) through `Signature.getInstance("ML-DSA-65")`, ML-DSA-65 per RFC 9964 for JWS, `PredefinedSignatureParameters.ML_DSA_65` or `CompositeMlDsaParameters` for Tink and `JwtMlDsaParameters` (or the template `"JWT_ML_DSA_65"`, which `JwtSignatureConfig.register()` registers) for Tink JWT (Tink runs them through Conscrypt and registers them in `SignatureConfig2026`), ML-DSA certificates for TLS, and an ML-DSA `SignatureMethod` for XML, which the JDK does not define up to JDK 27. *(Exempt: ML-DSA, SLH-DSA, HSS/LMS, including Bouncy Castle's `MLDSASigner` and `SLHDSASigner` and Tink's `MlDsaParameters`, `SlhDsaParameters`, `JwtMlDsaParameters` and the hybrid `CompositeMlDsaParameters` (its `ClassicalAlgorithm` constants included); a Tink name whose owner type is outside `com.google.crypto.tink`; HMAC signature methods and Nimbus `MACSigner`; non-constant names, except an effectively final local initialised with a constant; test sources.)* |
| `CK-PQC-KEY-MATERIAL` | I | Constant names at `KeyPairGenerator`/`KeyFactory`/`AlgorithmParameters`/`AlgorithmParameterGenerator.getInstance` for the RSA, RSASSA-PSS, EC, DSA, DiffieHellman, XDH and EdDSA families; `new ECGenParameterSpec`, `ECParameterSpec`, `RSAKeyGenParameterSpec`, `DSAParameterSpec`, `DHParameterSpec`, `DHGenParameterSpec`; the algorithm-specific key specifications `RSAPublicKeySpec`, `RSAPrivateKeySpec`, `RSAPrivateCrtKeySpec`, `RSAMultiPrimePrivateCrtKeySpec`, `ECPublicKeySpec`, `ECPrivateKeySpec`, `XECPublicKeySpec`, `XECPrivateKeySpec`, `EdECPublicKeySpec`, `EdECPrivateKeySpec`, `DSAPublicKeySpec`, `DSAPrivateKeySpec`, `DHPublicKeySpec`, `DHPrivateKeySpec`; a cast or `instanceof` test (plain or pattern), a type pattern in a `switch` label (`case RSAPublicKey rsa ->`) and one nested in a record pattern (`o instanceof Holder(RSAPublicKey rsa)`), also through a type annotation or an intersection cast (`(@NonNull RSAPublicKey) key`, `(Serializable & ECPublicKey) key`), to an RSA, EC, XEC, EdEC, DSA or DH key interface in `java.security.interfaces` or `javax.crypto.interfaces`, and the first declaration of such a key type in a class that reports its family nowhere else (`private RSAPublicKey key;`, `Map<String, ECPublicKey>`, `class Jwk implements RSAKey`, #151); `new NamedParameterSpec("X25519")` and the `NamedParameterSpec.X25519`/`X448`/`ED25519`/`ED448` constants; constructor calls of Bouncy Castle and Nimbus key generators (`RSAKeyPairGenerator`, `ECKeyPairGenerator`, `Ed25519KeyPairGenerator`, `BLSKeyPairGenerator` (and the static `BLS12_381BasicScheme.keyGen`, #162), `SM9SigMasterKeyPairGenerator`, `SM9EncMasterKeyPairGenerator`, `CramerShoupKeyPairGenerator`, `NaccacheSternKeyPairGenerator`, Nimbus `RSAKeyGenerator`, `ECKeyGenerator`, `OctetKeyPairGenerator`, ...). The message names the role the family implies. Bouncy Castle OpenPGP 1.87 keys that both sign and encrypt: `PublicKeyAlgorithmTags.RSA_GENERAL`/`ELGAMAL_GENERAL` passed to `new Jca/BcPGPKeyPair` or a key converter's `getPGPPublicKey(...)`, and `PGPKeyPairGenerator.generateRsaKeyPair(...)`, unless a JCA generator of the same family in the method was reported (see the OpenPGP note under `CK-PQC-KEY-EXCHANGE`). Apache SSHD's `SecurityUtils.getKeyPairGenerator("RSA")`, `getKeyFactory` and `getAlgorithmParameters` count as the JCA factories they wrap (see `CK-PQC-SIGNATURE`). Google Tink's subtle `EllipticCurves.generateKeyPair`, `X25519.generatePrivateKey` and `Ed25519Sign.KeyPair.newKeyPair` count as `KeyPairGenerator` EC, X25519 and Ed25519, and `newKeyPairFromSeed` as `KeyFactory` Ed25519, `EllipticCurves.getEcPublicKey`/`getEcPrivateKey` as `KeyFactory` EC, and `getNistP256Params`/`getNistP384Params`/`getNistP521Params`/`getCurveSpec` and the constants `EllipticCurvesUtil.NIST_P256_PARAMS`/`NIST_P384_PARAMS`/`NIST_P521_PARAMS` as an EC parameter specification, and `PemKeyType.<constant>.readKey(reader)` as `KeyFactory` of the constant's key type (see `CK-PQC-SIGNATURE`). Google Tink's `EngineFactory.KEY_PAIR_GENERATOR` and `EngineFactory.KEY_FACTORY` count as `KeyPairGenerator` and `KeyFactory` (see `CK-PQC-SIGNATURE`). *(Exempt: post-quantum names; OAEP, GCM and other symmetric parameters; algorithm-neutral key specifications such as `X509EncodedKeySpec`; casts to `PublicKey`/`PrivateKey`/`Key`; a `var` record component, whose type is inferred, not written; a declaration of a key type (a field, parameter, local or record component, a return type, a type argument or bound, an `extends`/`implements` clause) after the first of its family in its top-level class, or in a top-level class that reports the family any other way (#151: on the #73 corpora every declaration would have added 145 findings to jjwt's 36 and 19 to santuario's 50; once per family per class added 18 and 1, all genuine); an import or a class literal; a parameter or key specification, cast, type test or type pattern in a method that already reports a key-material request of the same family (an `RSASSA-PSS` request counts as RSA; an `ECPublicKey` cast next to `KeyFactory.getInstance("RSA")` is reported); a cast, type test or type pattern that follows another of the same family in its method, so `if (k instanceof RSAKey) { RSAKey r = (RSAKey) k; }` reports once (#199); test sources.)* |

Scope: names the JDK defines, plus classical families only a third-party provider registers,
matched by token because those providers spell each family many ways (ECIES, ECMQV, ECCDH, ECDHC,
PLAIN-ECDSA, SM2, GOST3410, ECGOST3410, ElGamal; verified against Bouncy Castle 1.83; DSTU 4145, the
hyphenated GOST-3410 spellings, DHIES, XIES, ETSIKEM and RSA-KTS-KEM, against Bouncy Castle 1.87). Bouncy Castle 1.87's signature names with
no digest part (`ECDSA`, `DETECDSA`, `ECDDSA`, `DDSA`, `DETDSA`, `RSA`, `RAWRSA`, `RSAPSS`,
`RAWRSAPSS`, `RAWRSASSA-PSS`) are catalog rows, as are its EC key pair generator and key factory
names `ECDSA` and `ECDH`. Those providers'
post-quantum spellings, including composites that pair one with a classical algorithm, classify as
safe. The completeness test covers the JDK's providers only, since codekoll has no third-party
provider on its test classpath. JOSE/JWT algorithm constants (`RS256`, `ES256`, `EdDSA`, `RSA-OAEP-256`,
`ECDH-ES+A128KW`, and the symmetric ones as exemptions) are matched by simple name on the
library types that hold them, the way the frameworks pack matches annotations. Library classes that
name their algorithm (Bouncy Castle's lightweight API and PKIX/CMS builders, Nimbus JOSE's signers,
encrypters and key generators) are matched by simple name at a constructor call, and the class named
must resolve into `org.bouncycastle.` or `com.nimbusds.` (the identifier is resolved, so an anonymous
subclass counts); a project class of the same name, one that extends the library class under its own
name, and a relocated copy (`shaded.org.bouncycastle`, `org.spongycastle`) are not reported, which is a
false negative the pack accepts (#73); the
names are listed one per row in `pqc-catalog.tsv`, each class in one section and matched with exact
case, and were checked against bcprov/bcpkix-jdk18on 1.87 and nimbus-jose-jwt 10.11. `ECDSASigner`
and `Ed25519Signer` exist in both libraries and report with the JWS advice when the type resolves to
`com.nimbusds`. A key or name the code receives from
elsewhere (a certificate, a keystore, a method parameter typed `PublicKey`) is not a request site and
is not reported. `HPKEParameterSpec` (JDK 26 only) is not covered yet.

A signature name the JDK does not define, passed to `Signature.getInstance`, `JcaContentSignerBuilder`
or SSHD's `SecurityUtils.getSignature`, is also read as a provider spelling (#150): digest `WITH`
algorithm, algorithm `WITH` digest, or digest `/` algorithm, as Conscrypt 2.5.2 (`SHA256withRSA/PSS`,
`SHA256withRSAandMGF1`, `ECDSAwithSHA1`, digest-OID `with` key-OID aliases) and Bouncy Castle 1.87
(`SHA256WITHDETECDSA`, `RIPEMD160WithRSA/ISO9796-2`, `SHA256/ECDSA`, built at run time) register
them. Its signature part decides: RSA (RSASSA-PSS with PSS or an `AND` mask function such as
`ANDMGF1` or `ANDSHAKE128`), ECDSA and its deterministic and CVC variants, ECNR, DSA, or a
post-quantum prefix. A name whose parts are neither, or that names a post-quantum algorithm no part
starts with (`SHA256WITHRSAANDMLDSA`), stays unclassified. The JDK completeness test checks without
this grammar, so a new JDK signature name still needs a catalog row. The same grammar reads Bouncy Castle 1.87's
`AlgorithmParameters` PSS names (`SHA256WITHRSAANDMGF1`, `NONEWITHRSAPSS`), with rows for `RSAPSS` and
`RAWRSAPSS`. Its key agreement + `WITH` + KDF names (`ECDHWITHSHA256KDF`, `DHUWITHSHA1CKDF`,
`MQVWITHSHA256KDF`, `X25519withSHA256HKDF`) are classified by their agreement part, matched exactly,
the rest ending in `KDF` and no post-quantum name in it; its IES ciphers by row (`IES`) or token
(`DHIES`, `XIES`), and its EC-based ETSI KEM and RSA-KEM ciphers by token (`ETSIKEM`,
`RSA-KTS-KEM`); its post-quantum KEM ciphers (`BIKE`, `HQC`, `XWING`) stay unclassified. Rows cover
its EdDSA parameters (`AlgorithmParameters` `ED25519`, `ED448` and their OIDs) and the EC generator it
also registers as `ECDHWITHSHA1KDF`. Deliberately unclassified: `AlgorithmParameters` `IES` (shared by
the DH, EC and XDH IES ciphers, so no one family fits) and `CONTEXT` (the context string of ML-DSA,
SLH-DSA and composite signatures). The OID aliases Bouncy Castle registers at run time for its classical
algorithms (`KeyPairGenerator` `1.3.133.16.840.63.0.2`, `KeyFactory` `1.2.840.10046.2.1`, `Signature`
`1.2.156.10197.1.501`) are classified by exact OID, or by a whole arc where the arc holds classical
algorithms only (PKCS #1, the SEC and X9.63 KDF schemes, BSI ECKA-EG, ECDSA-plain and EAC TA-ECDSA,
TeleTrusT signatures, GOST R 34.10-2012, SM2, SM9), with or without the `OID.` prefix; only a name of
digits and dots is looked up. Key factories, generators and parameters take the role the JDK's rows
give their family (DH and XDH keys agree, DSA and RSASSA-PSS keys sign, RSA and EC keys serve both). Arcs that also hold
post-quantum algorithms (S/MIME's `1.2.840.113549.1.9.16.3`, PKIX's `1.3.6.1.5.5.7.6`) match exactly.
The OAEP parameter OID stays padding like `OAEP`.

### 6.12 Pack `dead-code`

Code that can never run or whose result is never used. Detection is literal and single-class: a
named constant, a call or a field is never evaluated, and a non-private member is never reported,
because another class may use it. No rule defaults to ERROR.

| ID | Sev | Detection |
|---|---|---|
| `CK-DEAD-BRANCH` | W | An `if` whose condition is built only from literals and is false (the then-statement is dead), or is true with an else (the else-statement is dead); a `?:` with such a condition (the dead arm). *(Exempt: named constants such as `static final boolean DEBUG`, method calls, strings, `do { } while (false)`, switches, empty methods.)* |
| `CK-UNREACHABLE` | W | In a block or switch case, an `if` without else whose literal condition is true and whose then-statement cannot complete normally (`return`, `throw`, `break`, `continue`, `yield`): the next statement is unreachable. *(Exempt: named-constant conditions.)* |
| `CK-UNUSED-LOCAL` | I | A local variable never read, or assigned but never read; compound assignments and `++`/`--` count as reads. *(Exempt: enhanced-for variables, the unnamed variable `_`, annotated locals, the names `ignore` and `expected`, names starting with `ignored` or `unused` (one list shared with `CK-EMPTY-CATCH`); parameters, catch and lambda parameters, try-with-resources variables and pattern bindings are never considered.)* |
| `CK-UNUSED-PRIVATE` | I | A private method or field that nothing in the compilation unit reads; a field only assigned is "written but never read". *(Exempt: constructors and nested types; any annotation on the member; fields of annotated types such as Lombok or JPA classes; the serialization members; a name equal to a string literal in the unit; a method named like an annotated method of the same type; record-component fields; uses from lambdas and method references count.)* |

---

## 7. Reporting

### Console (default)
```
src/main/java/com/acme/JobService.java:42:16  ERROR  CK-REF-EQUALITY
    if (status == "ACTIVE") {
               ^^
  `==` compares references, not contents. Use .equals().

✖ 3 errors, 5 warnings in 214 files (1.8s)
```
Color when TTY; `--no-color` / `NO_COLOR` respected. `--explain CK-…` prints a rule's full `explanation()` + `fix()` with a before/after snippet drawn from its example class.

### SARIF 2.1.0
Full rule metadata (`rules` array with `description`/`explanation`/`fix` mapped to `shortDescription`/`fullDescription`/`help`, pack as a rule tag), one `result` per finding with `physicalLocation` + region. Consumed by GitHub code scanning, VS Code SARIF viewer, CI annotators.

### JSON
Flat array of `Finding` records, stable schema, for custom tooling.

---

## 8. Precision Policy

Every rule ships with an explicit false-positive budget: **a rule that cries wolf gets disabled by users and is worth less than no rule.** Concretely:
- Prefer *missing* a real bug (false negative) over flagging correct code.
- Every exemption listed in §5–§6 is part of the rule's contract and has a dedicated test.
- INFO severity exists precisely for the heuristic rules (`CK-OPTIONAL-GET-BARE`, `CK-FLOAT-EQUALITY`, `CK-CONTAINS-IN-LOOP`, …) whose precision is inherently lower — they never affect exit codes at the default `--fail-on error`.
- Rules report **why** the code is wrong and **what to do**, in one sentence each — sourced from `explanation()`/`fix()` metadata.

## 9. Testing Strategy

- **Fixture tests (primary):** each rule has a directory of `.java` fixtures:
  - `positive/` — findings marked with `// :: finding-here` comments; the harness compiles the fixture in-memory (`JavaFileObject` from string, `JavacTask` with `--release 25`), runs the single rule, and asserts findings appear exactly at marked lines — no more, no fewer.
  - `negative/` — exemption cases that must produce **zero** findings (this is where the precision policy is enforced).
- **Integration tests:** run the full CLI against a small sample project; snapshot-assert the SARIF output.
- **Example verification:** the `codekoll-examples` module (see PLAN.md) proves every registered rule fires on realistic, documented example code and stays silent on the corrected variant — a registry-completeness test makes shipping a rule without an example impossible, and a metadata test rejects any rule with an empty `explanation()` or `fix()`.
- **Self-hosting smoke test:** codekoll runs on its own source in CI with `--fail-on error`.
- **Load tests:** the `codekoll-load-test` module measures CPU time and retained heap (used heap after a forced GC, lowest reading of the iterations) in a forked JVM over checked-in and deterministically generated corpora; a quick profile runs on every CI build and fails on regression against a committed baseline (see §10 and PLAN Milestone 9).
- **Corpus regression (post-v1):** run against 2–3 large OSS codebases, review every finding manually once, then pin the count.

## 10. Performance Targets

- 100 kLOC project analyzed in < 30 s on a laptop (javac attribution dominates; rules are single-pass visitors).
- With ~105 rules, per-rule traversal passes are not viable: the engine dispatches **one combined traversal** that feeds every enabled rule's node-kind subscriptions (each rule declares the `Tree.Kind`s it cares about), rather than 105 full passes.
- Memory: bounded by javac's own footprint for the compilation; findings stream to the reporter.
- **These targets are enforced, not aspirational:** the `codekoll-load-test` module (PLAN Milestone 9) runs a quick CPU/memory profile on every CI build against a committed `baseline.json` (baseline v0 = the project state when the harness landed) and fails the build on > 15 % CPU-time or > 20 % peak-heap regression. Per-version PNG/SVG charts (CPU, heap, kLOC/s throughput + cross-version trend) are generated into `docs/perf/` on each release.

## 11. Future Work (explicitly out of v1)

- Cross-class detection of unused non-private members (needs whole-program reference data; `dead-code` reports private members only).

- Intra-method dataflow (would upgrade CK-RESOURCE-LEAK, CK-IMPOSSIBLE-COND, CK-OPTIONAL-GET-BARE, CK-NULLABLE-CHAIN, CK-IMMUTABLE-MUTATE from heuristic to path-sensitive).
- Full JSpecify propagation (`@Nullable` flow through locals) — natural extension of the nullness pack's fact machinery.
- Gradle/Maven plugins wrapping the CLI.
- Incremental analysis (hash-based per-file caching).
- Auto-fix suggestions as SARIF `fixes` (the `fix()` metadata is the seed).
- `jlink` runtime image distribution (module graph already supports it).
