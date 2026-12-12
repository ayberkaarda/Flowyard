# ADR 0011: Workflow-as-code (a YAML profile, a JSON Schema and a TypeScript SDK)

Status: Accepted (revised after one review; see [Review findings](#review-findings)). Implemented, the dashboard
after its design artboard; see [Deviations](#deviations).

## Context

Optional module M1: "YAML DSL + a small TypeScript SDK that compiles to the JSON definition; schema-validated;
examples folder. Impact: developer-experience polish."

Today a workflow is a JSON document posted to `POST /workflows` ([workflow-definition.md](../workflow-definition.md)).
What exists, and what this module builds on:

- **The model** lives in `common` as records: `WorkflowDefinition(name, tasks, scheduling)`,
  `TaskDefinition(key, handler, dependsOn, input, maxAttempts, idempotencyKey, backoffMillis, maxBackoffMillis,
  timeoutMillis, fanOut)`, `FanOut(from, path, maxItems)` and `Scheduling(tenant, priority)`. Ranges and patterns
  are constants on those records and on `WorkflowValidator` (`NAME_PATTERN`, `MAX_ATTEMPTS_LIMIT`,
  `BACKOFF_LIMIT_MILLIS`, `TIMEOUT_LIMIT_MILLIS`, `FanOut.PATH_PATTERN`, `Scheduling.MIN_PRIORITY`/`MAX_PRIORITY`,
  `IdempotencyKeys.PLACEHOLDERS`/`FAN_OUT_PLACEHOLDERS`, the `FanOutTemplate` grammar).
- **Parsing** is Spring's Jackson binding of the request body to `WorkflowDefinition`, with
  `fail-on-unknown-properties: true` and `accept-float-as-int: false` (`application.yml`). A malformed body is a
  `400` whose `detail` names the field (`tasks[0].depends_on: unknown field`, `ProblemHandler.describe`).
  `scheduling` has a hand-written deserializer (`SchedulingJson`) that reads `priority` strictly (`StrictInteger`,
  ADR 0010 deviation 15).
- **Validation** (`WorkflowValidator`, plus input sizes and U+0000 in `WorkflowService.register`) collects every
  violation and returns them together as `problem+json` with `{code, path, message}` entries. Some rules are local
  to one field (patterns, ranges, the fan-out template grammar); others need the whole document (duplicate task
  keys, missing dependencies, cycles, nested fan-out) or the server's configuration (the known handler set,
  `flowyard.limits.*`).
- **Versioning** compares a posted definition with the latest version "as JSON, ignoring key order and whitespace",
  after defaults are filled in. An identical re-post is `200` with the existing version.
- **The dashboard** has a Register page (a JSON text editor that marks the lines of the violations the API
  returned, `features/register/violations.ts`) and a Workflows page that shows a stored version as formatted JSON
  with a copy button.
- **Examples**: `examples/etl-15.json`, `fanout-thumbnails.json`, `fanout-flaky.json`, `fanout-wide-200.json`,
  referenced from the README, the docs and `scripts/failover-demo.sh`.

Writing definitions as JSON by hand is the pain this module addresses: no comments, quoting noise, the fan-out
template strings (`"${item.millis}"`) are easy to get wrong, the 200 items of `fanout-wide-200.json` are typed out,
and nothing tells an editor what a definition looks like, so mistakes surface only as a `400`.

Reading the parsing path for this ADR found four places where the JSON contract is looser than the docs say. Any
schema has to pick a side, so they are part of this decision:

1. **Duplicate member names are not refused.** Only the re-run body (`RunController.EXACT`, ADR 0009) enables
   `STRICT_DUPLICATE_DETECTION`. Inside `input` (bound as an untyped map) and `scheduling` (read as a tree) the last
   member wins silently. For the records the outcome depends on where the duplicate falls: records bind through a
   property-based creator that builds the object once every component has been seen, so a duplicate before that
   point probably wins silently and one after it probably fails as a later property. Both are inferred from
   Jackson's binding rules, not observed; the first implementation step pins them (test 0). (The README's
   "duplicate keys" means duplicate *task* keys, which are refused.)
2. **Scalar coercion.** No coercion setting exists in the code, so Jackson 2.19's defaults (Spring Boot 3.5) apply:
   `"key": 5` binds as `"5"`, `"handler": true` as `"true"`, `"key": 1.5` as `"1.5"`, `"maxAttempts": "3"` as `3`,
   and `"maxAttempts": ""` as `null`, so the default of 3 applies. `3.0` is refused (`accept-float-as-int: false`).
   Only `priority` is strict.
3. **Unknown members inside `scheduling` are ignored.** `SchedulingJson` reads `tenant` and `priority` from a tree
   and drops the rest (its comment says "like elsewhere in definitions", but elsewhere they are refused), so
   `"scheduling": {"tenent": "x"}` is accepted and means nothing.
4. **`scheduling` is missing from the Fields table** of workflow-definition.md (it is documented in ADR 0010 and
   scheduling.md only).

What must be kept:

- **One wire format and one authority.** The API stores and serves JSON; the API's validator decides what a valid
  definition is. Nothing in M1 may make a definition mean something different depending on how it was written.
- **Versioning by equality.** Writing the same workflow in YAML, TypeScript or JSON must give the same stored
  version, so moving a workflow to code creates no spurious version.
- **The security posture**: every operator route needs the operator token (only health, webhook ingress and the
  ticketed event stream are open, each for its own reason), request bodies are bounded before parsing
  (`RequestSizeFilter`), and nothing that parses untrusted text may be made to allocate or recurse without bound.
- **No new runtime infrastructure and no change to the hot path** (ADR 0001 to 0010): M1 touches no table, no
  claim, no completion and no worker.

## Decision

1. **YAML is compiled on the client, never accepted by the API.** `POST /workflows` stays JSON-only. YAML is
   turned into the JSON definition by the TypeScript SDK's compiler, which the CLI and the dashboard both use (one
   implementation). The API answers `415` for YAML media types with a detail that names the two ways in.
2. **YAML maps 1:1 onto JSON through a strict profile.** The *Flowyard YAML profile* accepts only documents that
   mean the same JSON value under YAML 1.1, YAML 1.2 and the profile itself: no anchors, aliases, merge keys,
   tags, directives, multiple documents, duplicate keys or non-string keys, and no plain scalar whose type differs
   between YAML versions (`yes`, `on`, `0755`, `1e5`, `2026-12-12`, `1:30`, `~`). Such scalars are refused with a
   message that says how to write them, never reinterpreted. **The compiler may refuse; it never alters**: it adds
   no defaults, reorders no array and changes no value; numbers keep their exact literals.
3. **A JSON Schema of the definition is generated from the Java model** and committed as
   `schema/workflow-definition.schema.json`. A golden test fails the backend build when the committed file differs
   from what the generator derives from the records and their constants, and a differential test checks the schema
   against the API's actual acceptance. The schema is the single description of the *shape* of a definition; rules
   it cannot express are listed and stay with the API.
4. **The API is made exactly as strict as the schema, for definitions only**: a reader dedicated to
   `POST /workflows` refuses duplicate member names, scalar coercion in definition fields and unknown members in
   `scheduling` with `400` (closing gaps 1 to 3 above). The application's shared Jackson mapper, stored-row reads,
   other operator routes and webhook ingress are untouched. A root-level `$schema` string is accepted and dropped,
   so JSON files can name their schema for editors.
5. **A dry run**: `POST /workflows?dryRun=true` validates exactly like a registration and reports whether it would
   create a workflow, a new version or nothing, without writing. It is how the SDK checks the rules the schema
   cannot (handlers, limits, the graph) before registering.
6. **The TypeScript SDK** lives in `sdk/ts` as the package `@flowyard/sdk`: a typed builder that produces the JSON
   definition (zero runtime dependencies), the YAML profile and a YAML emitter (one dependency, `yaml`), and a CLI
   `flowyard` with `compile`, `validate`, `register` and `export`. It does not validate against the schema itself:
   types catch shape errors while writing, editors use the schema, and `validate` asks the API's dry run, the
   authority. It is versioned in lockstep with the API, marked `"private": true` and not published in M1.
7. **Examples in three notations.** Every `examples/*.json` gets a YAML and a TypeScript twin; CI proves that each
   twin compiles to a JSON value equal to the committed JSON, and a contract test proves the API stores them as the
   same version.
8. **The dashboard gains YAML, not code**: the Register page accepts YAML (compiled in the browser) and can check a
   definition with the dry run; the Workflows page shows, copies and downloads a stored version as JSON or YAML.
   No TypeScript view and no execution of user code in the browser.
9. **The schema is not served by the API.** It is a committed file, shipped inside the SDK package, and associated
   with files in editors by a root `$schema` member (JSON, accepted and dropped by the API), a YAML modeline comment
   or a file-name pattern in editor settings.

Terms: a **source** is a definition written as YAML, TypeScript or JSON. **Compiling** turns a source into a JSON
value (the **compiled definition**). The **stored form** is what the API keeps after filling in defaults. Two JSON
values are **equal** when they have the same type, arrays have equal elements in order, objects have the same
member names with equal values (member order ignored), strings are equal code point by code point, and numbers
denote the same exact decimal value (`1.50` equals `1.5`, `1e2` equals `100`). A rule is **local** when it can be
checked from one field's value (and the fields of the same object), and **server-only** otherwise.

## The YAML profile

### From YAML to JSON

| YAML | JSON |
|---|---|
| A stream with exactly one document whose root is a block or flow mapping | The definition object |
| Mapping (block or flow) | Object, members in source order |
| Sequence (block or flow) | Array, elements in order |
| Quoted scalar (single or double), literal or folded block scalar | String, the scalar's value as YAML 1.2 defines it (escapes, folding and chomping) |
| Plain scalar `null`, `true`, `false` | `null`, `true`, `false` |
| Plain scalar in a [number form](#scalars) | Number, written with the same literal |
| Any other plain scalar that is not [refused](#scalars) | String |
| Comments | Nothing |

Keys are strings: a key must be a quoted scalar or a plain scalar that resolves to a string in the profile. The
mapping is one-to-one on purpose: there is no YAML-only feature (no includes, no variables, no defaults, no
shorthand for `dependsOn`). Re-use and generation belong in the TypeScript builder, where they are ordinary code;
a YAML file stays a literal, diffable picture of the JSON it compiles to.

### Scalars

A plain scalar is accepted as a non-string only in a form that YAML 1.1, the YAML 1.2 core schema and JSON all
read as the same value:

| Accepted plain form | Value |
|---|---|
| `null` | null |
| `true`, `false` | boolean |
| `-?(0\|[1-9][0-9]*)` | integer |
| `-?(0\|[1-9][0-9]*)\.[0-9]+` optionally followed by `[eE][-+][0-9]+` | number with a fraction |

The exponent needs a fraction and an explicit sign because YAML 1.1 reads `1e5` and `1.0e5` as strings while
YAML 1.2 reads them as numbers. A plain scalar that matches none of the forms above but that YAML 1.1 or the
YAML 1.2 core schema would read as something other than a string is **refused** (`YAML_AMBIGUOUS_SCALAR`), with a
message naming both readings and the fix ("`on` is a boolean in YAML 1.1 and a string in YAML 1.2; quote it as
`"on"`, or write `true`"):

| Refused plain scalars (any case variant the specs list) | Why |
|---|---|
| `y`, `n`, `yes`, `no`, `on`, `off` | YAML 1.1 booleans |
| `True`, `TRUE`, `False`, `FALSE`, `Null`, `NULL`, `~` | Booleans or null in both versions, but not in JSON's spelling; refused so that one spelling exists |
| empty value (`key:` with nothing after it) | null in YAML, usually a mistake; write `null` or `""` |
| `0x1F`, `0o17`, `0b101`, `017`, `+5`, `1_000`, `1:30` | YAML 1.1 or 1.2 integers (hexadecimal, octal, binary, leading zero, sign, underscores, base 60) that are not JSON numbers |
| `1e5`, `1.0e5`, `.5`, `5.`, `1.2.3`, `.inf`, `-.Inf`, `.nan`, `1:30.5` | YAML 1.1 or 1.2 floats, or YAML 1.1 float-like strings, that are not in the accepted forms |
| `2026-12-12`, `2026-12-12T10:00:00Z` | YAML 1.1 timestamps |
| `<<`, `=` | YAML 1.1 merge and value keys |

The refused set is the union of the YAML 1.1 type regular expressions (bool, null, int, float, timestamp, merge,
value) and the YAML 1.2 core schema's, minus the accepted forms; the implementation keeps them as one table of
regular expressions with the spec section each comes from. Quoted and block scalars are always strings, so
`"yes"`, `'0755'` and `"1e5"` are fine. Refusing rather than choosing one reading is what makes the profile safe to
mix with other tools: a file the compiler accepts means the same to any YAML 1.1 or 1.2 reader, and an editor's
YAML support shows the same values the compiler produces.

### Refused constructs

| Construct | Code | Reason |
|---|---|---|
| Anchor (`&a`) or alias (`*a`) | `YAML_ALIAS` | Aliases are the only way a small YAML text becomes a large value (the "billion laughs" expansion). They are refused while walking the parse tree, before any value is built, so nothing is ever expanded. Re-use belongs in TypeScript. |
| Merge key (`<<: *base`) | `YAML_ALIAS` | Needs an alias, and is not part of YAML 1.2. |
| Explicit tag (`!!str`, `!!int`, `!custom`) | `YAML_TAG` | Tags change types and are resolved differently by different libraries. |
| `%YAML` or `%TAG` directive | `YAML_DIRECTIVE` | A `%YAML 1.1` directive changes how scalars resolve. |
| Second document (`---` after content) | `YAML_MULTIPLE_DOCUMENTS` | One file, one definition. A leading `---` and a final `...` are allowed. |
| Duplicate key in any mapping, `input` included (compared after resolution, so `a` and `"a"` are duplicates) | `YAML_DUPLICATE_KEY` | YAML forbids them; some libraries keep the last one. |
| Complex key (`? [a, b]`), or a plain key that resolves to a non-string (`200:`, `true:`) | `YAML_NON_STRING_KEY` | JSON object members are strings. `"200":` is fine. |
| Empty document, or a root that is not a mapping | `YAML_ROOT` | A definition is an object. |
| U+0085, U+2028 or U+2029 written raw anywhere | `YAML_LINE_BREAK` | Line breaks in YAML 1.1, ordinary characters in 1.2. Write them as the escapes `\u0085`, `\u2028` and `\u2029` inside a double-quoted string. |
| A byte sequence that is not UTF-8, or a byte order mark other than a leading UTF-8 one | `INVALID_ENCODING` | YAML also allows UTF-16 and UTF-32; the profile does not. |
| A lone surrogate from a `\uD800` escape | `INVALID_ENCODING` | Cannot be encoded as UTF-8, so cannot be sent. |
| The escapes `\/` and backslash-tab in a double-quoted scalar | `YAML_ESCAPE` | Added or clarified in YAML 1.2 for JSON compatibility; not in the YAML 1.1 escape list (`\/`) or not portable between readers (backslash-tab). Conservative: test 6 records what SnakeYAML actually does with each. Write `/` and `\t`. |
| Syntax errors of the parser (tabs as indentation, unclosed flow collections, bad indentation) | `YAML_SYNTAX` | Reported with the parser's message and position. |

A plain scalar starting with `{` or `[` is a flow collection in YAML, so the idempotency key template
`{runId}:{taskKey}` must be quoted; the `YAML_SYNTAX` message for a flow collection found where a string-only field
is expected says so.

### Limits

The compiler's limits bound what one call can cost; within them its output is exactly the JSON above.

| Limit | Default | Code |
|---|---|---|
| Source size | 1 MiB (the API's default `max-body-bytes`; `--max-bytes` raises it) | `TOO_LARGE` |
| Nesting depth of collections | 64 (a definition needs about 6 plus the depth of its `input`) | `TOO_DEEP` |
| Length of a number literal | 1,000 characters, the longest the API's JSON parser accepts by default (Jackson's `StreamReadConstraints`; checked at implementation) | `NUMBER_TOO_LONG` |
| Magnitude of a number with a fraction or exponent | Within the finite `double` range; the API binds such numbers in `input` as `Double` and would store an overflow as the string `"Infinity"` (see [Strict definition parsing](#strict-definition-parsing)) | `NUMBER_OUT_OF_RANGE` |
| Compiled JSON size | Reported, not enforced: the API's `413` decides | |

The depth limit is checked while walking the parse tree with an explicit stack. Should the parser library itself
recurse too deeply on pathological input before the walk starts, the resulting `RangeError` is caught and reported
as `TOO_DEEP`; the security tests below feed such input and require a clean error within a time bound.

### Errors and source positions

Compile errors have the shape of the API's violations plus a position: `{code, path, message, line, column}`,
where `path` uses the API's syntax (`tasks[2].input.items[0]`, `scheduling.tenant`, `""` for the root). The
compiler also returns a **source map**: the position of every key and value, by path. When the API (or the dry
run) answers with violations, the CLI and the dashboard look up each violation's `path`, or its nearest ancestor
present in the source (a missing `dependsOn` maps to its task), and show the YAML line. A malformed-body `detail`
(`tasks[0].depends_on: unknown field`) is mapped the same way through its leading path.

The API's paths are not escaped: `FanOutTemplate` and the validator join member names with `.` and indexes with
`[n]`, so an `input` key containing `.` or `[` makes a path ambiguous (`tasks[0].input.a.b` is member `a.b` or
member `b` of `a`). The lookup therefore matches the path segment by segment against the source tree and uses the
longest prefix that resolves to exactly one node; when even `tasks[i]` is ambiguous or absent it falls back to the
line of the task (or of `tasks`). The compiler's own error paths are built the same way, so they are equally
readable, and the line and column of a compile error come from the node itself, never from a path lookup.

### Emitting YAML

`export` and the dashboard turn a JSON value into YAML with the SDK's own emitter (block style, two-space indent,
members in their JSON order). A string is written plain only when the profile would read the plain text back as
the same string; otherwise it is written double-quoted, as are empty strings, strings with leading or trailing
spaces, line breaks, `: `, ` #`, a leading indicator character, and every refused or number-like form. Inside
double quotes the emitter uses only escapes that YAML 1.1 and 1.2 both define: `\"`, `\\`, `\n`, `\t`, `\r`,
`\b`, `\f` and `\uXXXX` for other control characters and for U+0085, U+2028 and U+2029; never `\/` (JSON does not
require it, and YAML 1.1 does not define it). Numbers are written with their literal. A property test requires
`compile(emit(v))` to equal `v`, and a sample of the emitted documents is also read by a YAML 1.1 implementation
(see [Tests](#tests-that-must-exist)), so "means the same to a 1.1 reader" is checked for the emitter's output,
not only for hand-written input.

## JSON Schema

### What the schema covers

The schema (JSON Schema draft 2020-12, `$id` `urn:flowyard:schema:workflow-definition:1`) describes every **local**
rule:

| Part | Rules |
|---|---|
| Root | `name` (required, `NAME_PATTERN`), `tasks` (required, at least one), `scheduling` (optional), `$schema` (optional string, see [Publication](#publication-and-editor-support)); no other member. |
| Task | `key` (required, `NAME_PATTERN`), `handler` (required, non-blank string; the built-in names offered as `examples` for completion, not as an `enum`, since `flowyard.handlers.*` adds others), `dependsOn` (array of non-blank strings, no repeats), `input` (any JSON value), `maxAttempts` 1 to 100, `backoffMillis` and `maxBackoffMillis` 0 to 3,600,000, `timeoutMillis` 1 to 86,400,000, all integers; `idempotencyKey` (non-blank, placeholders from `IdempotencyKeys.PLACEHOLDERS`), `fanOut`; no other member. Defaults are given as `default` annotations. |
| Fan-out entry (`if: {required: ["fanOut"], properties: {fanOut: {type: "object"}}}`) | `dependsOn` empty (`maxItems: 0`) or `null`; `idempotencyKey` placeholders from `FAN_OUT_PLACEHOLDERS` and containing `{taskKey}` or `{index}`; `fanOut.from` required with `NAME_PATTERN`, `fanOut.path` matching `FanOut.PATH_PATTERN`, `fanOut.maxItems` an integer of at least 1; every string in `input`, at any depth, matching the `FanOutTemplate` grammar. |
| Ordinary task (`else`) | `idempotencyKey` without `{index}`. |
| `scheduling` | `tenant` (`Scheduling.TENANT_PATTERN`), `priority` integer 0 to 9; no other member. |

**`null` means absent.** The API treats an explicit `null` as an absent member for every optional member
(`dependsOn`, `input`, `maxAttempts`, `idempotencyKey`, `backoffMillis`, `maxBackoffMillis`, `timeoutMillis`,
`fanOut`, `fanOut.path`, `fanOut.maxItems`, `scheduling`, `scheduling.tenant`, `scheduling.priority`), and M1 keeps
that. So every optional member has the type `[<type>, "null"]` in the schema, and the fan-out condition above
requires `fanOut` to be an object, so that `"fanOut": null` is an ordinary task. The builder never emits `null`;
the conformance corpus has a `null` case for each optional member. (`input: null` is "no input", which is also
what JSON `null` as a value would mean to a handler.)

Patterns are anchored (`^...$`) and written with ASCII and `\uXXXX` escapes only. ECMAScript and Java still differ
on one point: Java's `$` also matches before a final line terminator, so `^[A-Za-z0-9]...$` with `find()` accepts
`"abc\n"`, which the API (`matches()`) and ECMAScript refuse. The Java test validator is therefore run with
whole-string semantics (patterns checked with `matches()`, or the validator's ECMAScript regex option), and the
corpus has a `"\n"`-suffixed case for every pattern. "Non-blank" follows Java's `String.isBlank`: the generator
enumerates the code points for which `Character.isWhitespace` is true and emits that class, because ECMAScript's
`\s` is a different set (it contains U+00A0, which Java does not treat as blank). The descriptions live in the
generator's rule table, copied by hand from workflow-definition.md's Fields table when a field is added; the
generator does not parse Markdown, and the two are reviewed together.

**Server-only rules**, which the schema does not express and the dry run checks:

| Rule | Code |
|---|---|
| Handler known to this server (`flowyard.handlers.known` / `additional`) | `UNKNOWN_HANDLER` |
| `max-tasks`, `max-depends-on`, `max-edges`, `max-run-tasks`, `max-input-bytes`, `max-body-bytes` | `LIMIT_EXCEEDED`, `413` |
| `fanOut.maxItems` at most `max-fan-out-items`; any fan-out while it is 0 | `INVALID_FIELD` |
| Task keys unique, dependencies and `fanOut.from` naming a task, no self-dependency, no nested fan-out, no cycle | `DUPLICATE_KEY`, `MISSING_DEPENDENCY`, `SELF_DEPENDENCY`, `NESTED_FAN_OUT`, `CYCLE` |
| No U+0000 in any string or key | `INVALID_CHARACTER` |
| No duplicate member names | `400` malformed body (the SDK's readers refuse them too) |

One local rule is not expressible either: JSON Schema compares numbers by value, so `type: integer` accepts `3.0`,
which the API refuses (`accept-float-as-int: false`). The differential test lists this as its one known exception;
an editor does not flag `3.0`, the dry run does.

### Two properties, tested

- **S1 (the schema never rejects a valid definition):** every document the API accepts passes the schema.
- **S2 (the schema rejects every locally invalid definition):** every document that passes the schema and that the
  API rejects is rejected only for a server-only rule (or the integer-literal exception).

S2 cannot be decided from violation codes on a real server: `INVALID_FIELD` is used both for local rules and for
the server-only `maxItems` bound and "fan-out disabled", and the validator returns early on limit violations,
hiding local ones. So S2 is checked in-process, against a `WorkflowValidator` configured to make every
configuration-dependent rule pass: a handler set holding every handler name in the corpus and the largest limits
(`max-fan-out-items` included). Under that configuration a definition the schema accepts may only be refused with
`DUPLICATE_KEY`, `MISSING_DEPENDENCY`, `SELF_DEPENDENCY`, `NESTED_FAN_OUT`, `CYCLE` or `INVALID_CHARACTER`, codes
that exist only for server-only rules, so the check is exact. Parsing in that check goes through the same
`DefinitionReader` as the route. A handful of cases also go over HTTP to the dry run with the default
configuration, to show the route and the in-process check agree.

### Generation and drift guard

The generator is test code in `api` (`DefinitionSchemaGenerator`), driven by reflection over the record
components of `WorkflowDefinition`, `TaskDefinition`, `FanOut` and `Scheduling`, with one rule entry per component
that refers to the constants (`TaskDefinition.MAX_ATTEMPTS_LIMIT`, `WorkflowValidator.NAME_PATTERN`, ...). A record
component without a rule entry fails the generator ("no schema rule for TaskDefinition.priority"), so a new field
cannot be added to the model without deciding its schema. The placeholder and template patterns are built from
`IdempotencyKeys` and `FanOutTemplate`'s own constants.

- `DefinitionSchemaTest` generates the schema and compares it byte for byte with the committed file; on mismatch it
  fails with a diff and the command that rewrites the file (`./gradlew :api:updateDefinitionSchema`).
- `DefinitionSchemaConformanceTest` (in-process, as above) checks S1 and S2 against a standard JSON Schema
  validator (a test-only dependency) over the corpus in `schema/conformance/definitions/` and a set of targeted
  mutations of every example: for each rule of the schema at least one mutation that breaks it and one at its
  boundary (type changes, each range's two ends and one beyond, unknown members, removed required members, bad
  patterns with and without a trailing `"\n"`, repeated dependencies, placeholders, `null` for each optional
  member). That is a few hundred documents, generated deterministically, not random.

The chain is two links: Java constants, then the committed schema, checked byte for byte. The SDK's TypeScript
types are written by hand (see [Builder](#builder)); a type test checks that every committed example satisfies them.

**What the guard does not catch**: a new validator rule that is not tied to a constant the generator reads and that
no corpus case exercises. Review is the guard there: a change that adds a `Violation` path to `WorkflowValidator`
adds a corpus case for it, and the review checklist in the docs says so.

The opposite direction, writing the schema by hand and generating Java from it, was rejected: the records carry
normalisation and the constants are used by the worker; making them generated code would move the model out of
`common` for the sake of a description of it.

### Keywords

The generator emits only keywords that the editors' language servers (VS Code's JSON support and the YAML language
server) implement: `$schema`, `$id`, `$defs`, `$ref` (local), `title`, `description`, `default`, `examples`,
`type`, `properties`, `required`, `additionalProperties`, `items`, `minItems`, `maxItems`, `uniqueItems`,
`minLength`, `pattern`, `minimum`, `maximum`, `anyOf`, `if`, `then`, `else`. A test fails when the schema uses
another keyword, so a generator change cannot silently produce a schema editors ignore.

### Publication and editor support

- **Committed** at `schema/workflow-definition.schema.json`, copied into the SDK package
  (`@flowyard/sdk/schema/workflow-definition.schema.json`).
- **Not served by the API.** Every operator route needs the operator token and editors cannot send it; the open
  routes (health, webhook ingress, the ticketed event stream) are open for reasons a static file does not share,
  and adding one more open route is not worth what a committed file already gives. A route under `/workflows/`
  would also collide with workflow names (`GET /workflows/schema` is the workflow named `schema`).
- **Editors.** For JSON, a root `"$schema": "<path or URL of the schema>"` member (below) works without settings;
  the committed JSON examples carry `"$schema": "../schema/workflow-definition.schema.json"`. For YAML, the
  `yaml-language-server` modeline (`# yaml-language-server: $schema=<path to the schema>`); the example YAML files
  carry it with a relative path. The docs also give the settings-based association (`json.schemas`,
  `yaml.schemas` mapping `*.flowyard.json`, `*.flowyard.yaml` and `*.flowyard.yml`) for projects that prefer it.
- **A root-level `$schema` member** (a string) is accepted by `POST /workflows`, ignored and never stored (see
  [Strict definition parsing](#strict-definition-parsing)). It is the one association that works in VS Code and
  JetBrains editors without per-user settings, and it is additive: a definition without it is unchanged, and two
  definitions differing only in it register as the same version. The schema declares `$schema: {type: string}` at
  the root only. The compiler passes it through like any member; equality of compiled definitions ignores a
  root-level `$schema`, as the API does.

## API changes

### Strict definition parsing

Every simple way to make parsing strict breaks something else. Enabling duplicate detection on the shared Spring
mapper changes every endpoint, webhook ingress included (`WebhookService` parses third-party payloads with the
shared mapper's reader). Coercion configured per target type on that mapper (`coercionConfigFor(Integer.class)`)
applies to every `Integer` in the application (`POST /runs`'s `version`, trigger bodies, `readStored`). Copying the
re-run pattern (a `String` body read by a private `new ObjectMapper()`) loses the `SchedulingJson` module and the
`application.yml` settings, and a `String` body is accepted under any `Content-Type`, which would lose the `415`.
So the change is scoped by construction:

- **One reader for definitions.** `DefinitionReader` holds `definitionMapper = springMapper.copy()`, so it inherits
  the `SchedulingJson` module, `fail-on-unknown-properties` and `accept-float-as-int`, and changes only the copy:
  - `STRICT_DUPLICATE_DETECTION` on;
  - `MapperFeature.ALLOW_COERCION_OF_SCALARS` off;
  - coercion from `Integer`, `Float` and `Boolean` to `Textual` set to `Fail`, and from `String` and
    `EmptyString` to `Integer` set to `Fail` (these coercion configs belong to the copy, not to the shared mapper).
- **The route.** `WorkflowController.register` declares `consumes = {application/json, application/*+json}`
  (the media types the Jackson converter accepts today, so a client sending `application/vnd.x+json` keeps working)
  and takes the body as `byte[]`, so any other media type is still refused by Spring with `415` before the body is
  read. The reader
  first reads a tree (duplicates are refused by the parser here), removes a root-level `$schema` member if it is a
  string (a non-string `$schema` is `$schema: value has the wrong JSON type`), then binds the tree with
  `treeToValue` on the same strict mapper. A failure is rethrown as `HttpMessageNotReadableException`, so the
  existing `ProblemHandler` produces the problem.
- **Precise details.** `ProblemHandler.describe` gains one case: a duplicate-field `StreamReadException` is
  rendered as `<path>: duplicate field`, the path taken from the parser's context at the error (the enclosing
  object's path plus the member name), instead of "body is not valid JSON (line, column)". `SchedulingJson`
  reports an unknown member through `ctxt.handleUnknownProperty`, which throws `UnrecognizedPropertyException` when
  `FAIL_ON_UNKNOWN_PROPERTIES` is on (the definition reader) and skips the member when it is off
  (`JsonSupport.readStored`, which reads stored rows leniently), so the detail is `scheduling.tenent: unknown
  field`, not `scheduling: value has the wrong JSON type`.
- **Untouched**: the shared mapper and `application.yml`, `readStored`, `POST /runs` and every other operator
  route, and webhook payloads, which are never made strict (they come from third parties).

What the definition reader refuses, all as `400` malformed body naming the path:

- **duplicate member names** anywhere in the body, `input` included (`tasks[0].maxAttempts: duplicate field`);
- **scalar coercion** in the definition's own fields: string fields accept only JSON strings, integer fields only
  JSON integers; `""` is no longer `null`. Explicit `null` keeps meaning "absent" for every optional member, as
  today. `input` is untouched: any JSON value;
- **unknown members in `scheduling`**, like everywhere else in a definition.

Numbers inside `input` keep today's handling: integers bind exactly (`Integer`, `Long`, `BigInteger`), numbers
with a fraction or exponent bind as `Double`, so `0.1000000000000000055` is stored as `0.1`, and a literal beyond
the `double` range is stored as the *string* `"Infinity"` (Jackson writes non-finite doubles as strings by
default), and an underflow such as `1.0e-400` is stored as `0.0`. M1 does not change this: storing decimals exactly would make re-posting an old over-precise definition
create a new version, and it touches the stored form, which this module promises to leave alone. The compiler
refuses literals beyond the `double` range (`NUMBER_OUT_OF_RANGE`, see [Limits](#limits)), so the SDK never sends
a number the API would turn into text. Exact decimals in `input` are recorded as a follow-up.

These are behaviour changes for clients that relied on the looseness. Nothing in this repository does; the project
is pre-release; and closing the gaps cannot invalidate a stored definition: `WorkflowService.register` stores
`json.write(definition.normalized(...))` from the typed records, so no stored row contains a duplicate member, a
coerced scalar or an unknown `scheduling` member, and re-posting a stored form or an export still gives
`unchanged`. The first implementation step pins today's behaviour per case in a test (test 0), then flips it, so
the change is visible in the diff.

### Dry run: `POST /workflows?dryRun=true`

Same authentication, body limit, parsing and validation as a registration (one code path: `WorkflowService`
splits `register` into `check` and `store`). Nothing is written and no lock is taken; the latest version is read
in a read-only transaction.

- `400` with the same `problem+json` as a registration when the definition is invalid.
- `200` otherwise:

```json
{
  "name": "fanout-thumbnails",
  "outcome": "unchanged",
  "version": 3,
  "definition": { "name": "fanout-thumbnails", "tasks": [ ... ] }
}
```

`outcome` is `new-workflow` (`version` 1), `new-version` (`version` the latest plus one) or `unchanged` (`version`
the latest, whose stored form equals this one); `definition` is the stored form this registration would produce.
The answer is advisory: a concurrent registration can change it.

The parameter is bound as a `String`, not a `boolean`: Spring's boolean binding would turn `?dryRun` and
`?dryRun=` into the default (a real registration) and accept `yes`, `on` and `1`. The rule, so that a malformed
dry run never writes: absent means a registration; exactly `true` means a dry run; exactly `false` means a
registration; anything else, the empty value included (`?dryRun`, `?dryRun=`, `?dryRun=1`, `?dryRun=yes`,
`?dryRun=TRUE`), is a `400`, and nothing is parsed or written. A repeated parameter is a `400` too (Spring joins
repeated values with a comma, so `true,true` fails the exact match).

What the dry run does not touch, stated because each is a question a reader will ask:

- **Triggers and versions**: it writes nothing, so no version is created, no trigger sees a new latest version and
  no run history entry exists.
- **HA**: it reads only the definition table, works on any replica and needs no leader (ADR 0007).
- **Load**: the CLI calls it once per `validate` and the dashboard once per explicit Check, never per keystroke. It
  costs what a registration's validation costs plus one indexed read of the latest version.
- **Rate limiting**: registration has none, so the dry run needs none.

### `415` for YAML

A `POST /workflows` with `Content-Type` `application/yaml`, `application/x-yaml` or `text/yaml` keeps its `415`
(`urn:flowyard:problem:unsupported-media-type`), with the detail "POST /workflows takes application/json. Compile
YAML with the flowyard CLI (flowyard compile or flowyard register), or paste it into the dashboard's Register
page." Other media types keep today's detail.

No migration, no new table, no new configuration.

## TypeScript SDK

### Layout

```
sdk/ts/
  package.json            @flowyard/sdk, "type": "module", bin "flowyard", engines node >= 22.18
  tsconfig.json           strict, NodeNext, erasableSyntaxOnly
  src/
    index.ts              the builder (entry "@flowyard/sdk"): no imports outside src/builder, src/json
    builder/              workflow, task, fanOut, placeholders, handlers
    json/                 value model, exact JSON reader and writer, equality, paths
    yaml/                 profile (parse, scalar table, source map), emitter      entry "@flowyard/sdk/yaml"
    types.ts              hand-written raw definition types (WorkflowDefinitionJson, TaskJson, ...)
    cli/                  main, commands (compile, validate, register, export), http, load (sources)
  scripts/                check-examples, check-version
  test/                   unit, types (tsc-only), conformance (reads schema/conformance/yaml), contract (needs a running API)
schema/
  workflow-definition.schema.json      also copied into the package at build time (files: schema/)
  conformance/definitions/   *.json (read by the Java conformance test)
  conformance/yaml/          *.yaml + *.expected.json or *.error.json (read by the SDK and by the Java 1.1 cross-check)
examples/package.json      private; one dependency "@flowyard/sdk": "link:../sdk/ts" (see Examples)
```

`sdk/ts` has its own `pnpm-lock.yaml`, like `web`. Runtime dependencies: exactly one, `yaml` (the eemeli/yaml
parser: YAML 1.1 and 1.2, a parse tree with node styles and positions, no dependencies of its own), used by the
`yaml` entry and the CLI only; the builder entry imports nothing outside the package. Development dependencies:
`typescript`, `vitest` and `eslint` with the web's configuration.

### Value model and exact numbers

The compiler never passes a definition through JavaScript numbers. Its JSON values keep number literals as text
(`{kind: 'number', literal: '9007199254740993'}`), the JSON reader for `.json` sources keeps them and refuses
duplicate member names, and the writer prints literals verbatim, so `9007199254740993` and `0.1000000000000000055`
reach the API as written (what the API then does with them is unchanged). In the builder, values are JavaScript
values: a non-finite number, an integer outside `Number.isSafeInteger`, or a string with a lone surrogate is a
build error naming the path; `exact('9007199254740993')` writes a literal the builder cannot represent as a
number.

### Builder

```ts
import { workflow, task, fanOut, item, index, text, echo, sleep, collect } from '@flowyard/sdk';

const millis = { harbour: 900, lighthouse: 1400, dunes: 700, ferry: 1800, market: 1100, station: 1300 };

const list = task('list', echo({
  items: Object.entries(millis).map(([name, ms]) => ({ name: `${name}.png`, millis: ms })),
}));

const resize = fanOut('resize', {
  from: list,                 // a task reference: an ordinary task, never a fan-out (a type error otherwise)
  path: '$.items',
  maxItems: 50,
  run: sleep({ millis: item('millis'), file: text`thumbs/${index()}-${item('name')}` }),
  maxAttempts: 3,
});

const join = task('collect', collect(), { dependsOn: [resize] });
const publish = task('publish', echo({ message: 'thumbnails published' }), { dependsOn: [join] });

export default workflow({ name: 'fanout-thumbnails', tasks: [list, resize, join, publish] });
```

- `task(key, run, options?)` and `fanOut(key, options)` return references; `workflow({name, tasks, scheduling?})`
  returns a `Workflow` with `toJSON()` (the compiled definition as a JSON value) and `toJsonText()`.
- **Order and content are exactly what the author wrote**: `tasks` is emitted in array order (definition order
  decides display order and cycle reports); no defaults are filled in; an option that is not given is not emitted.
  Members are emitted in a fixed order (`key`, `handler`, `dependsOn`, `fanOut`, `input`, `maxAttempts`,
  `backoffMillis`, `maxBackoffMillis`, `timeoutMillis`, `idempotencyKey`) for readable output; equality ignores it.
- `dependsOn` takes references or keys. A reference to a task missing from `tasks` is a build error
  (`UNLISTED_TASK`); a key that names no task is left for the API (`MISSING_DEPENDENCY`), since keys are its rule.
  Since a `const` cannot refer to a later one, definitions built from references alone cannot have cycles.
- The types make the structural fan-out rules unrepresentable: `fanOut` has no `dependsOn` option, and `from`
  accepts only ordinary task references.
- `workflow()` checks only what the types cannot (the SDK's own rules: `UNLISTED_TASK`, placeholders, exact numbers,
  lone surrogates) and throws one error listing every problem with its path. Ranges, patterns, graph, handler and
  limit rules are the API's (`flowyard validate`, or `register`, which reports the same violations).
- `Workflow` values carry a brand, `Symbol.for('flowyard.workflow')`, holding the format version (`1`). The CLI
  recognises a workflow by the brand, not by `instanceof`, so a workflow built by a project-local copy of the SDK is
  accepted by a CLI from another copy; a brand with a newer format version than the CLI knows is an error naming
  both versions.
- The raw definition types (`WorkflowDefinitionJson` and its parts) are written by hand next to the builder; a
  type test (`test/types`) checks that every committed example JSON satisfies them, and the builder's output type
  is `WorkflowDefinitionJson`.

### Typed handler inputs

| Builder | Handler | Input type |
|---|---|---|
| `echo(value)` | `echo` | any JSON |
| `sleep({millis, ...})` | `sleep` | `millis`: integer; other members allowed (the handler ignores them) |
| `httpCall({url, method?, body?, headers?, timeoutMillis?})` | `http.call` | as in workflow-definition.md; `headers` a record of strings |
| `failRandomly({p?})` | `fail.randomly` | `p`: number |
| `collect()` | `collect` | no input |
| `handler(name, input?)` | any name | any JSON (custom handlers, `flowyard.handlers.additional`) |

Inside a fan-out's `run`, every input field also accepts a placeholder (below). The types are minimal and written
by hand from the handler table in workflow-definition.md, which they link to in their documentation comments;
ranges (`millis` up to one hour) are documented, not typed. The worker remains the judge of inputs at run time.

### Fan-out helpers

- `item()` and `item('a.b')` stand for `"${item}"` and `"${item.a.b}"`; `index()` for `"${index}"`. A placeholder
  as a whole value keeps the item's JSON type, as in ADR 0006.
- `` text`thumbs/${index()}-${item('name')}` `` builds a string template (`"thumbs/${index}-${item.name}"`);
  literal `${` inside it is written as `$${` automatically.
- A plain string containing `${` inside a fan-out's input is a build error pointing at `item()`, `text` and
  `literal()`: in TypeScript, `` `${item.name}` `` in backticks is interpolation, so a hand-written placeholder is
  almost always a mistake, and silently escaping it would turn an intended placeholder into text.
- Placeholders outside a fan-out are a type error, and a build error when types are bypassed.
- Idempotency key templates are strings, checked by the API (the placeholder sets, and `{taskKey}` or `{index}` in a
  fan-out) and by editors through the schema; `keys.runId`, `keys.workflow`, `keys.taskKey` and `keys.index` are
  the placeholder strings for those who prefer names.

### CLI

```
flowyard compile  <source> [-o out.json] [--compact]          source to JSON on stdout or a file
flowyard validate <source>                                     compile, then the dry run
flowyard register <source> [--dry-run]                         POST /workflows; prints created/unchanged and the version
flowyard export   <name> [--version n] [--format yaml|json]    a stored version (stored form) as YAML or JSON
```

- **Sources** are chosen by extension: `.yaml`/`.yml` (the profile), `.json` (the exact JSON reader), `.ts`,
  `.mts`, `.js`, `.mjs` (imported; the default export, or `--export <name>`, must be a branded `Workflow`).
  TypeScript is loaded through Node's built-in type stripping (unflagged since Node 22.18 and 23.6), so the SDK
  needs no bundler or loader; the price is that workflow files use erasable syntax only (no `enum`, no
  `namespace`), which the `erasableSyntaxOnly` option enforces in an editor. On a Node without type stripping
  (`process.features.typescript` absent or false) a `.ts` source fails with a message naming the Node version
  needed; YAML, JSON and JavaScript sources work on any supported Node. Node's experimental warning for type
  stripping is suppressed in the CLI's output. Importing a module runs it: the CLI runs the user's own code, as
  `node` would, and nothing else ever does (the dashboard accepts YAML and JSON only).
- **Resolving `@flowyard/sdk` from a source file** is ordinary Node resolution from the file's directory: the
  project that holds the workflow files depends on the SDK (as `examples/package.json` does). Node does not strip
  types under `node_modules`, so a linked SDK resolves to its built JavaScript (`exports` points at `dist/`); the
  SDK is built before sources that import it are compiled.
- **Connection**: `FLOWYARD_URL` (default `http://localhost:8080`) and the token from `FLOWYARD_TOKEN` or
  `--token-file <path>` (one trailing line break is trimmed; on POSIX a file readable by group or others gets a
  warning). There is no `--token` flag, so the token never appears in a process list or shell history. Without a
  token the CLI sends no `Authorization` header, which is what a server started with `FLOWYARD_ALLOW_ANONYMOUS`
  expects. The token is sent only to `https` URLs or to a loopback host unless `FLOWYARD_ALLOW_HTTP=1` is set;
  loopback means the literal host `localhost`, an address in `127.0.0.0/8` or `::1`, decided from the URL without
  a DNS lookup. Redirects are not followed (`redirect: 'error'`), so a redirect cannot carry the token elsewhere.
- **Output**: violations as `file:line:column CODE path: message`, with positions from the source map (YAML), from
  the JSON reader (JSON) or none (TypeScript, where the build error already names the call); `--json` prints the
  machine form.
- **Exit codes**: 0 success; 1 invalid definition (compile errors, or the API's `400` violations); 2 usage; 3
  connection failure, `401`, `403`, `404` of the route and any `5xx`; 4 `409` (a registration that lost the version
  race after the API's retries; retrying is safe) and `413` (the compiled definition exceeds `max-body-bytes`).
- `validate` compiles, then calls the dry run; `register --dry-run` is the same call with `register`'s output.

### Versioning

- One version for the whole repository: `sdk/ts/package.json` carries the Gradle `version` (`0.1.0-SNAPSHOT`
  today, a valid semver pre-release); `check-version` fails CI when they differ.
- The schema's `$id` ends in its major version (`:1`). Within a major, changes to the definition format are
  additive (a new optional member); a removal or a narrowing is a new major. The CLI sends
  `User-Agent: flowyard-cli/<version>`; there is no version handshake. An SDK newer than the API that emits a
  member the API does not know gets the API's `unknown field` `400`, which is the right failure: loud and naming
  the member.
- Not published in M1, and `"private": true` prevents an accidental publish. The package is otherwise
  publish-ready (`files`, `exports`, `bin`, a `prepack` build); it is used from the repository
  (`pnpm add <path>/sdk/ts`, or `pnpm pack` for a tarball, which `private` does not block). Before the docs present
  `@flowyard/sdk` as an installable name, whether the `@flowyard` npm scope is free must be checked and the scope
  reserved, or a name the project controls chosen: a dependency on a scope nobody here owns would fetch a
  stranger's package.

## Examples

```
examples/
  etl-15.json  fanout-thumbnails.json  fanout-flaky.json  fanout-wide-200.json    unchanged
  yaml/etl-15.flowyard.yaml  yaml/fanout-thumbnails.flowyard.yaml  ...            hand-written, with comments
  ts/etl-15.ts  ts/fanout-thumbnails.ts  ...                                       hand-written, using the builder
```

The JSON files stay where they are and stay the reference: the README, the docs and `scripts/failover-demo.sh`
link to them. They gain a root `"$schema": "../schema/workflow-definition.schema.json"` member for editors, which
the API ignores. The YAML twins are written by hand (comments, block style, the modeline); the TypeScript twins use
the builder idiomatically (`fanout-wide-200.ts` generates its 200 items, where the JSON lists them).

The TypeScript twins import `@flowyard/sdk` like any user project: `examples/package.json` (private, no scripts)
depends on `"@flowyard/sdk": "link:../sdk/ts"`, and `pnpm install` in `examples/` links the built SDK.

`check-examples` (SDK, no API needed) requires, for every `examples/*.json`:

1. a YAML twin and a TypeScript twin exist;
2. each compiles without error to a value **equal** to the committed JSON (the equality defined above; exact
   numbers, member order ignored, a root `$schema` ignored);
3. `emit` of the committed JSON compiles back to an equal value.

The committed JSON examples are part of the Java conformance corpus (they must pass the schema), and the `sdk` job
also runs the CLI on a clean checkout (`pnpm install` and `build` in `sdk/ts`, `pnpm install` in `examples/`, then
`flowyard compile examples/ts/fanout-thumbnails.ts`), so the resolution above is exercised the way a user meets it.

The contract test (below) adds the API's own judgement: after the JSON is registered, the compiled YAML and
TypeScript register as `unchanged` with the same version.

## Dashboard behaviour

Behaviour only; the screens are designed separately as an artboard before they are built.

- **Register page.** The editor takes JSON or YAML. A JSON / YAML switch sets the format (remembered per browser);
  pasting text that does not start with `{` into an empty JSON editor offers to switch. YAML is compiled in the
  browser with the SDK's `yaml` entry before anything is sent; compile errors appear in the same rejection panel
  as API violations, with the same line marks, and API violations of a YAML source are marked on the YAML lines
  through the source map. A **Check** action calls the dry run and shows the outcome (new workflow, new version N,
  or unchanged version N) without registering. The sample definition exists in both formats.
- **Workflows page.** The definition view gets a JSON / YAML switch. Copy and a new Download act on the format
  shown (`<name>-v<version>.json` or `<name>-v<version>.flowyard.yaml`). A note says the view is the stored form,
  with defaults filled in, so it is longer than the source it was registered from.
- **Exact numbers on that page.** Today the page shows and copies `JSON.stringify` of a value the API client parsed
  with `JSON.parse`, so an integer above 2^53 in an `input` (which the API stores exactly) is shown and copied
  rounded, and a download of it would register as a *new* version. The page takes the definition's raw text from
  the response instead (with `rawMember`, as the re-run panel does for params, ADR 0009) and feeds it to the SDK's
  exact JSON reader; the JSON view, Copy, Download and the YAML emission all work from that value. This also fixes
  the existing Copy.
- No TypeScript view (turning a stored definition into builder code is left for later) and no execution of user
  code in the browser.
- The YAML code is loaded only by these two pages: the `yaml` library must not be in the entry chunk (checked on
  the build manifest).
- The web depends on the SDK through `"@flowyard/sdk": "link:../sdk/ts"`. A `link:` dependency does not install the
  linked package's own dependencies, so every place that builds the web (the `web` and `e2e` jobs and the image)
  runs `pnpm install --frozen-lockfile` and `pnpm build` in `sdk/ts` first.
- **The web image is built from the repository root**: `docker-compose.yml` sets `context: .` and
  `dockerfile: web/Dockerfile`. Following the convention of `api/Dockerfile.dockerignore` and
  `worker/Dockerfile.dockerignore`, `web/Dockerfile.dockerignore` is an allowlist: it ignores `**`, then re-includes
  `web/` and `sdk/ts/` sources and lockfiles, and excludes `node_modules` and `dist` below them again, so local
  folders (build output, benchmark copies, editor and tooling folders, both `node_modules`) never enter the
  context. The Dockerfile copies the two `package.json` and lockfile pairs first and installs both (a cached
  layer), then copies the sources, builds `sdk/ts`, then `web`. `compose.ha.yml` inherits the web service and the
  benchmark compose file does not start it, so neither changes. (Keeping `context: ./web` with
  `additional_contexts: {sdk: ./sdk/ts}` would also work; the root context was chosen for consistency with the api
  and worker images.)

## CI

- **`backend`** (unchanged command): gains `DefinitionSchemaTest` (golden schema), `DefinitionSchemaConformanceTest`
  and its IT (S1, S2, patterns), the pinning, strict-parsing, no-leak and dry-run tests, and the YAML 1.1
  cross-check of the YAML corpus and the emitted sample.
- **`sdk`** (new, no Docker), on a Node matrix of `22.18.0` (the floor) and `24` (current LTS), in this order:
  `pnpm install --frozen-lockfile`, `lint`, `typecheck` (including the type tests), `test` (unit, conformance),
  `build`; then `pnpm install --frozen-lockfile` in `examples/` (which has its own small `pnpm-lock.yaml` and
  `"type": "module"`), `tsc --noEmit` over `examples/ts` (Node strips types without checking them), the CLI
  compile of `examples/ts/fanout-thumbnails.ts` from that clean checkout, `check-examples`, `check-version`, the
  emitted-sample check (the committed sample equals what the emitter produces), a check that every `pattern` in
  the committed schema compiles as an ECMAScript regular expression with the `u` flag (editors run them there), and
  a check that `dependencies` is exactly `yaml`, that `private` is true and that the builder entry's output imports
  nothing outside the package.
- **`web`**: installs and builds `sdk/ts` first (the `link:` dependency), then as today; plus the entry-chunk check.
  `cache-dependency-path` lists `web/pnpm-lock.yaml` and `sdk/ts/pnpm-lock.yaml`; the same in `e2e`.
- **`smoke`**: after `scripts/smoke.sh`, sets up Node and pnpm, installs and builds `sdk/ts`, installs `examples/`
  (the TypeScript twins are registered), and runs the SDK's contract tests against the stack it already started
  (`FLOWYARD_URL`, `FLOWYARD_TOKEN` from the job's environment). No second stack.
- **`e2e`**: a new Playwright spec, `workflow-as-code.spec.ts`.

## Documentation

- **workflow-definition.md**: `scheduling` in the Fields table (gap 4); a short "Writing definitions as YAML or
  TypeScript" section pointing to the new page; "JSON Schema" (where the file is, what it covers, editor setup);
  duplicate members and the absence of coercion under Validation and Errors; the dry run in the Endpoints table.
- **New `docs/workflow-as-code.md`**: the YAML profile (the tables above, with examples of each refusal and its
  fix), the builder (handlers, fan-out helpers, exact numbers), the CLI reference (commands, environment, exit
  codes, the token rules), editor setup, the examples, and how to keep a workflow in a repository and register it
  from CI.
- **api.md**: the dry run and the `415` detail.
- **README.md and README.tr.md**: the M1 row of the modules table becomes Done with its scope, this ADR and the new
  page; a "Workflow-as-code (M1)" section under Modules with a try-it (`flowyard register
  examples/yaml/fanout-thumbnails.flowyard.yaml`); `sdk/ts` and `schema/` in the project structure; the `sdk` job
  in the CI section; the status line lists M1 among the done modules.

## Security

- **YAML is parsed only on the client**: the API gains no parser and no attack surface. The CLI parses files its
  user chose; the dashboard parses text its user pasted, in their own browser.
- **No expansion**: aliases are refused before any value is built, so the classic expansion attacks have nothing to
  expand; size, depth and number-length limits bound the rest, with timing tests.
- **No surprising types**: the refused-scalar table removes the YAML 1.1 versus 1.2 confusions (`on`, `no`,
  `0755`) that make a configuration mean something other than what its author read.
- **The token** is read from the environment or a file, sent only over `https` or to loopback by default, never
  forwarded through a redirect, and never printed (errors name the URL, not the headers).
- **Running TypeScript sources** executes the user's code with the user's rights. That is inherent to
  workflow-as-code; the docs say so, and nothing in the system other than the CLI on the user's machine runs it.
- **The API changes make it stricter**, with one deliberate loosening (a root `$schema` string is accepted and
  dropped, never stored), and add one read-only route variant behind the same token.

## Tests that must exist

Numbers are kept stable across revisions of this ADR; 7 and 14 were removed when the scope was trimmed.

API (`api`, Testcontainers as usual):

0. **Today's behaviour, pinned first** (written and committed before the reader changes, then updated in the
   commit that changes it): a duplicate member at the root, in a task before and after all its components were
   seen, in `fanOut` with all three components present followed by a repeated `maxItems`, in `scheduling` and in
   `input`; `"key": 5`, `"handler": true`, `"key": 1.5`, `"maxAttempts": "3"`, `"maxAttempts": ""`,
   `"maxAttempts": 3.0`; `scheduling.tenent`. Each case records status and detail (or the stored value).
1. **Strict parsing.** Every duplicate case of test 0 is a `400` with `<path>: duplicate field`; every coercion case
   is a `400` naming the field; `"maxAttempts": null` and `null` for every other optional member are still
   accepted as absent; `scheduling.tenent` is `scheduling.tenent: unknown field`; a stored definition with an
   unknown `scheduling` member (inserted with SQL) still reads; a root `"$schema": "x"` is accepted, not stored, and
   a re-post without it is `unchanged`; `"$schema": 1` is a `400`.
1a. **Strictness did not leak.** A webhook payload with a duplicate key is still accepted and fires as before;
   `POST /runs` with `{"version": "2"}` behaves exactly as before this change; a trigger body with a numeric string
   where an integer is expected behaves as before; `application/yaml` on `POST /workflows` is still `415`, now with
   the new detail.
2. **Dry run.** For a new name, a changed and an unchanged definition: the outcome and version, the stored form
   equal to what a registration then stores, no row written (rows of `workflow_def` before and after), the same
   `400` body as a registration for an invalid one, and the token is required. `?dryRun`, `?dryRun=`,
   `?dryRun=1`, `?dryRun=yes`, `?dryRun=TRUE` and a repeated `dryRun` are each a `400` with no row written;
   `?dryRun=false` and no parameter register.
3. **`415` detail** for the three YAML media types; unchanged for `text/plain`.
4. **Schema golden** (`DefinitionSchemaTest`): the generated schema equals the committed file; a record component
   without a rule fails the generator (tested with a fixture record); the schema uses only the listed keywords.
5. **Schema conformance** (`DefinitionSchemaConformanceTest`, in-process, plus a few dry-run cases over HTTP in an
   IT): S1 and S2 over the corpus and the targeted mutations; the non-blank class against `String.isBlank` for every
   BMP code point; the template and placeholder patterns against `FanOutTemplate.parse` and
   `IdempotencyKeys.unknownPlaceholders`, exhaustively over all sequences of up to 7 tokens drawn from `$`, `$$`,
   `${`, `{`, `}`, `item`, `.a`, `index`, `runId`, `taskKey`, `x` and `"\n"` (about 3.6 x 10^7 strings, less after
   pruning prefixes no pattern can still match), then 200,000 fixed-seed random sequences of up to 12 tokens. The
   test reports the count and its runtime and must finish within 60 s on CI; if it does not, the exhaustive length
   drops to 6 and the change is recorded under Deviations.
6. **YAML 1.1 cross-check**: every accepted case of `schema/conformance/yaml/` parsed with SnakeYAML (YAML 1.1,
   already on the classpath) gives a value equal to its expected JSON. Each `YAML_AMBIGUOUS_SCALAR` case records
   in the corpus why it is refused (its YAML 1.1 reading, its YAML 1.2 core reading, or only a spelling JSON does
   not have); the test checks the recorded YAML 1.1 reading against SnakeYAML, so the table's claims about YAML 1.1
   are measured, not assumed. (Implementations differ from the 1.1 spec's regular expressions in places, such as
   `1.2.3`; the profile refuses what either the spec or a common implementation reads as non-string.) The same
   test reads the YAML twins of the examples and about 100 documents emitted by the SDK's emitter (a fixed-seed sample
   of test 10's values, committed under `schema/conformance/yaml/emitted/` by an SDK script and checked current in
   the `sdk` job; the sample includes every hard-case string of test 10) and requires each to equal its JSON under
   SnakeYAML. It also records SnakeYAML's reading of `\/` and backslash-tab in a double-quoted scalar.
SDK (`sdk/ts`, vitest):

8. **Profile conformance**: every case in `schema/conformance/yaml/` gives its expected JSON or its error code,
   path, line and column. The corpus covers each row of the scalar and construct tables, flow and block styles,
   block scalar chomping and folding, all escapes, keys needing quotes, a leading BOM, and every number form.
9. **Version independence**: every accepted case parsed with the `yaml` library in YAML 1.1 mode and in YAML 1.2
   core mode gives the same value as the profile.
10. **Emitter property**: `compile(emit(v))` equals `v` for 10,000 generated JSON values (fixed seed), with strings
    drawn from a list of hard cases (`yes`, `No`, `~`, `null`, `""`, `" a"`, `"a "`, `a: b`, `a #b`, `- x`,
    `? x`, `0755`, `1e5`, `1_000`, `2026-12-12`, `1:30`, `.inf`, `<<`, `=`, `{runId}`, `*x`, `&x`, `!x`, `%x`,
    `@x`, a backtick, `/`, U+2028, U+0085, tabs, line breaks, astral characters) mixed with random text; no
    emitted document contains `\/`.
11. **Exact numbers**: `9007199254740993`, `0.1000000000000000055`, `-0`, `1.0e+300` keep their literals through
    the JSON reader, the profile and the emitter; `1.0e+400` is `NUMBER_OUT_OF_RANGE`; the builder refuses `NaN`,
    `Infinity`, unsafe integers and lone surrogates with paths, and `exact()` writes its literal (and refuses one
    out of range).
12. **Duplicates**: duplicate keys in YAML and duplicate members in JSON sources are refused with the path of the
    second occurrence.
13. **Security inputs** (each must end in the stated error within 2 s, with no uncaught exception): a billion-laughs
    document (`YAML_ALIAS` at the first anchor), 1 MiB of `[` and of `{`, 1 MiB of nested block mappings, 64 and
    65 levels (accept and `TOO_DEEP`), a 100,000-key mapping in `input` (accepted, it is legal), a 1,001-digit
    number (`NUMBER_TOO_LONG`), a 1 MiB + 1 byte source (`TOO_LARGE`), UTF-16 input (`INVALID_ENCODING`).
15. **Builder**: the type-level rules (a fan-out `from` a fan-out, `dependsOn` on a fan-out, placeholders outside a
    fan-out) fail `tsc` in a type test file; every committed example JSON satisfies `WorkflowDefinitionJson`;
    `UNLISTED_TASK`; a plain `${` string in a fan-out input; `text` escapes `${`; task order and absent options are
    preserved; no `null` is ever emitted; `workflow()` lists every problem; a workflow built by a second copy of the
    SDK module is recognised by the brand, and a newer format version is refused.
16. **Source map**: API violation paths (including `tasks`, `tasks[3].dependsOn` when absent, `scheduling.tenant`
    and `detail` paths) map to the expected YAML lines; `input` keys containing `.` and `[` map to the longest
    unambiguous prefix, and to the task line when nothing below it is unambiguous.
17. **CLI** (against a local stub server): argument errors (exit 2); the token rules (no `--token`; the token file's
    trailing line break trimmed; refusal for plain `http` to a non-loopback host without the opt-in, with
    `localhost`, `127.0.0.2` and `[::1]` allowed and a host name resolving to `127.0.0.1` refused; no redirect
    followed; the token absent from every output; no header without a token); every exit code, `409` and `413`
    included; `--json` output; a `.ts` source on a Node without type stripping (simulated) fails with the version
    message; no experimental warning in the output.
18. **Contract** (against the running stack in `smoke`): for every example, register the JSON, then
    `register` the YAML and TypeScript twins: `unchanged`, same version; `validate` of a definition with a cycle and
    one with an unknown handler (server-only rules) fails with the API's codes mapped to YAML lines; `export`
    of a stored version as YAML registers as `unchanged`; a wrong token exits 3.

Dashboard:

19. **Unit**: format switch and detection, compile errors and API violations marked on YAML lines, the download
    file names and content; a stored definition whose `input` holds `9007199254740993` is shown, copied and
    downloaded (JSON and YAML) with that exact literal.
20. **Playwright** (`workflow-as-code.spec.ts`): register `fanout-thumbnails` as YAML through the Register page and
    see it created; Check the JSON version and see "unchanged"; on the Workflows page switch to YAML, download, and
    register the download: unchanged; a YAML with `on: yes` in an input shows `YAML_AMBIGUOUS_SCALAR` on its line.

## Acceptance gates

A1 to A10 are checked automatically in CI; A11 is a manual gate in review. M1 is done when all pass on the merge
commit.

| # | Gate | Where |
|---|---|---|
| A1 | Every example's YAML and TypeScript twin compiles to a value equal to the committed JSON, and the JSON's YAML emission compiles back to it | `sdk`: `check-examples` |
| A2 | The API registers every compiled twin as `unchanged` with the JSON's version | `smoke`: test 18 |
| A3 | Committed schema equals the generated one and uses only the listed keywords | `backend`: test 4 |
| A4 | S1 and S2 hold over the corpus and the targeted mutations; the patterns agree with the Java parsers on the enumerated strings | `backend`: test 5 |
| A5 | Every accepted YAML case means the same under YAML 1.1 (two implementations) and YAML 1.2; the recorded readings of the refused scalars match the implementations | `backend`: test 6; `sdk`: tests 8, 9 |
| A6 | The emitter round trip holds for 10,000 values | `sdk`: test 10 |
| A7 | Every hostile input ends in its error within 2 s | `sdk`: test 13 |
| A8 | Strict parsing and the dry run behave as specified | `backend`: tests 1 to 3 |
| A9 | The SDK has exactly one runtime dependency and the builder entry imports none; the SDK and Gradle versions match; `private` is true; a clean checkout compiles `examples/ts` | `sdk` |
| A10 | `yaml` is not in the web's entry chunk; the Playwright spec passes | `web`, `e2e` |
| A11 | Manual: no existing test changes its expectations except test 0's pinned cases and those listed under strict parsing; the benchmark is not run (no hot path changes) | review of the diff |

## Invariants kept

- ADR 0001 to 0010: no schema migration, no change to run creation, claiming, completion, events, triggers,
  history or scheduling. The worker changes only by a test.
- The stored form and the versioning rule are unchanged: compiled sources reach the same `register` code as hand
  JSON.
- The API's validator remains the authority; the schema and the SDK can refuse more, never accept more (S1 says
  the schema accepts everything the API does, S2 that it rejects only what the API rejects; the SDK's extra
  refusals are compile-time and listed).
- Authentication is unchanged: no route was added and none opened; one operator route gained a query parameter.

## Decisions on open questions

| # | Question | Decision |
|---|---|---|
| D1 | Where is YAML accepted? | On the client only: the SDK compiler, used by the CLI and the dashboard. The API stays JSON-only and says so in its `415`. |
| D2 | Anchors and aliases? | Refused. Re-use is the builder's job; refusing them removes the expansion attack entirely instead of bounding it. |
| D3 | YAML 1.1 or 1.2? | Neither alone: the profile accepts only what both read the same, and refuses the rest with a fix. |
| D4 | Ambiguous scalars: coerce, warn or refuse? | Refuse, with both readings and the fix in the message. |
| D5 | Schema source of truth | The Java model and its constants; the schema is generated and committed, guarded by a golden test and an in-process differential test against the API's own reader and validator. |
| D6 | Serve the schema from the API? | No: authentication and the `/workflows/{name}` namespace. Committed file, in the SDK package; editor association by a root `$schema` member, a YAML modeline or a file-name pattern. |
| D7 | Loose JSON parsing (duplicates, coercion, `scheduling` members) | Made strict to match the schema through a reader used only by `POST /workflows`, as a pinned and visible behaviour change. |
| D8 | How does the SDK check server-only rules? | A dry run on `POST /workflows`, not a re-implementation of graph, handler or limit rules in TypeScript. |
| D9 | SDK runtime dependencies | The builder none; the YAML entry and the CLI exactly one (`yaml`). No schema validator in the SDK: the dry run is the authority, editors use the schema. |
| D10 | Loading TypeScript sources | Node's built-in type stripping, `engines` `>=22.18`; the `sdk` job runs on Node 22.18.0 (the floor) and 24 (current LTS); a clear error on a Node without it. No bundler or loader. |
| D11 | Exact numbers | Literals kept as text end to end in the compiler; the builder refuses numbers it cannot represent and offers `exact()`. |
| D12 | Versioning | Lockstep with the repository version; additive changes within a schema major; no handshake. |
| D13 | Publishing | Not in M1; `"private": true`; the `@flowyard` npm scope is checked and reserved (or another name chosen) before docs present the package name as installable. |
| D14 | Dashboard scope | YAML on Register (with Check) and on the Workflows view; no TypeScript view, no code execution. |
| D15 | Examples | JSON stays the reference; YAML and TypeScript twins proven equal in CI and by the API. |
| D16 | Strict duplicate detection beyond definitions | Not in M1. A follow-up applies one rule to every *operator* request body (runs, triggers, re-run already has it); webhook payloads are never made strict, since third parties send them. |
| D17 | `$schema` in definitions | Accepted at the root as a string, ignored and never stored; the schema declares it. |
| D18 | Web image build context | The repository root with `web/Dockerfile.dockerignore` as an allowlist, both lockfiles installed in cached layers. |
| D19 | `export --format ts` | Deferred: builder code generated from the stored form is not idiomatic; YAML export covers migration. |
| D20 | Exact decimals in `input` | Not in M1: the API keeps binding them as `Double`; the compiler refuses literals beyond the `double` range. Follow-up. |

## Consequences

- Definitions can live in a repository as commented YAML or typed TypeScript, get completion and inline errors in
  an editor, be checked against a server without registering, and be registered from CI with one command.
- The API becomes stricter in three ways that could break a client that sent duplicate members, numbers as strings
  or misspelled `scheduling` members. Each such client already had a definition that meant something else than it
  said.
- A third package (after `web` and the Gradle modules) with its own lockfile and CI job; the web build and image now
  depend on it, and the web image is built from the repository root.
- Two languages read definitions: Java decides acceptance; TypeScript only compiles notations into JSON and checks
  nothing the API decides. The drift that remains possible is between the YAML profile and YAML readers, held by
  the shared YAML corpus and two YAML 1.1 implementations, and between the schema and the API, held by the
  generated schema and the in-process differential test.
- The profile refuses some YAML that other tools accept. Users who paste YAML from elsewhere meet quoting errors;
  the messages say exactly what to write.
- `.ts` workflow sources need Node 22.18 or later and erasable syntax.

## Alternatives considered

- **YAML on the API by content negotiation** (`Content-Type: application/yaml` on `POST /workflows`): attractive for
  `curl` and non-Node users, and the server could report YAML line numbers itself. Rejected: a second
  implementation of the profile in Java that must agree with the TypeScript one forever (the dashboard needs it in
  the browser anyway, or the dashboard would depend on the server for every keystroke check), a new parser on the
  control plane's attack surface, and two input languages for one resource. Users without Node have the dashboard,
  which accepts YAML, or any YAML tool at their own risk followed by the JSON route. If a server-side YAML route is
  ever wanted, the event-level conversion (an iterative walk over parser events, refusing anchors and tags, scalar
  resolution by the same table, then the existing JSON path) is the shape to use, and the shared corpus already
  exists to hold both implementations to it.
- **Full YAML with anchors, aliases and merge keys, bounded by an alias limit**: keeps YAML familiar for
  configuration authors, but merge keys are YAML 1.1 only, alias limits differ between libraries, and an expanded
  definition is no longer a picture of its JSON. The builder is the better tool for re-use.
- **Pick YAML 1.2 and document it** (resolve `on` as a string): a user's other tools, editors and linters often read
  YAML 1.1; the same file would mean different things in different places. Refusing costs a pair of quotes.
- **A bespoke DSL** (an HCL-like syntax or an indentation language of our own): a grammar, a parser, an editor
  extension and docs to maintain, for a format that maps onto a small JSON object.
- **TypeScript only, no YAML**: excludes people who do not want a Node toolchain for a definition, and the plan asks
  for YAML.
- **JSON5, TOML or JSON with comments**: JSON5 and JSONC fix comments but not the template and repetition pain;
  TOML handles arrays of tables with nested inline values poorly (a task's `input` is arbitrary JSON).
- **A hand-written schema**, kept in step by review: the drift this ADR exists to prevent. **The schema as the
  source, Java generated from it**: discussed above; the model, its normalisation and the worker's constants would
  become generated code.
- **Schema validation inside the SDK** (an in-house interpreter for a keyword subset, or a general validator as a
  dependency) for an offline `validate`: the first draft had it. It duplicates, less completely, what the dry run
  answers with authority, and needed its own drift guards (golden verdicts shared with Java, a test oracle).
  Editors already give offline feedback from the schema. Cut; see [Deferred](#deferred-from-m1).
- **Schema-derived runtime types with a validation library** (a schema-builder library in TypeScript): another
  source of truth beside the generated schema.
- **Decompiling a stored definition to TypeScript** (`export --format ts`): useful for migration, but builder code
  generated from the stored form (defaults filled in, fan-out items spelled out) is not the code anyone would
  write. Left for later.
- **Handlers written in TypeScript in the same SDK**: that is M8 (polyglot workers), a different module with its own
  execution and lease concerns.

## Deferred from M1

Cut after review to keep M1 a module of size M. Each can be added later without changing what M1 builds.

| Item | Why it can wait |
|---|---|
| Schema validation in the SDK and `validate --offline` | The dry run is the authority; editors use the schema offline. |
| TypeScript raw types generated from the schema, with a golden check | Hand-written types plus a type test that every example satisfies them cover the same drift for the examples. |
| Handler-input fixtures shared between the SDK and the worker | The typed inputs are minimal and documented; the worker judges inputs at run time. |
| Thousands of random schema mutations | Targeted mutations, at least one per rule and its boundaries, give the same coverage deterministically. |
| `export --format ts` | Generated builder code from the stored form would not be idiomatic. |
| Publishing to npm | Release automation, provenance and the scope question are their own work. |
| Strict duplicate detection on other operator bodies | Its own change, outside the definition format. |
| Exact decimals in `input` on the API | Changes the stored form; would create new versions for old over-precise definitions. |
| YAML accepted by the API | See Alternatives; the event-level design is recorded there. |

## Review findings

One independent review of the first version (approve with changes):

| # | Finding | Answer |
|---|---|---|
| H1 | The strict-parsing mechanism was open, and each obvious form breaks webhooks, other routes, the `415` or the error details | Resolved: `DefinitionReader` on a copy of the Spring mapper, used only by `POST /workflows` with `consumes = application/json` and a `byte[]` body; `SchedulingJson` reports unknown members through `handleUnknownProperty`; `describe` renders duplicates with their path. Tests 0, 1, 1a. |
| M1 | `?dryRun` with an empty value, or `yes`/`1`, would register for real | Resolved: bound as a string, exactly `true`/`false`, anything else `400`. Test 2. |
| M2 | `null` means absent today, so the schema must allow it | Resolved: `[<type>, "null"]` for optional members, the fan-out condition requires an object, corpus cases, the builder never emits `null`. |
| M3 | S2 cannot be classified by codes on a real server | Resolved: S2 checked in-process with a validator whose configuration-dependent rules all pass. Test 5. |
| M4 | `examples/ts` cannot resolve the SDK; `instanceof` is fragile | Resolved: `examples/package.json` with a `link:` dependency, a `Symbol.for` brand with a format version, a clean-checkout compile in CI. Tests 15, A9. |
| M5 | The dashboard's view, copy and download round numbers above 2^53 | Resolved: raw text and the SDK's exact reader on the Workflows page. Test 19. |
| M6 | The emitter wrote `\/`, which YAML 1.1 does not define, and nothing read emitted text with a 1.1 reader | Resolved: only shared escapes are emitted, `\/` and backslash-tab are refused in input, emitted samples are read by SnakeYAML. Tests 6, 10. |
| M7 | The web image and the `link:` dependency were under-specified | Resolved: allowlist `web/Dockerfile.dockerignore`, both installs in the Dockerfile and the jobs, both lockfiles in the cache key. |
| M8 | Scope beyond an M module | Resolved: SDK schema validator, generated types, worker fixtures and random mutations cut; see [Deferred](#deferred-from-m1). |
| M9 | Java's `$` matches before a final line break; enumeration only in Java | Resolved: whole-string matching in the Java check and `"\n"` corpus cases. The SDK no longer validates patterns, so no SDK-side enumeration is needed. |
| L1 | The pinning test missed record duplicates and `""` | Resolved: test 0, and gap 2 stated as fact. |
| L2 | Floats in `input` are bound as `Double`; overflow stored as `"Infinity"` | Stated under Strict definition parsing; the compiler refuses out-of-range literals (`NUMBER_OUT_OF_RANGE`); exact decimals deferred (D20). |
| L3 | "Every route needs the token" was inaccurate | Resolved: "every operator route"; the open routes named. |
| L4 | A raw U+2028 in the text | Resolved: written as escapes. |
| L5 | A11 was not automatic | Labelled manual. |
| L6 | Unbounded enumeration in test 5 | Resolved: exhaustive to 7 tokens, then 200,000 random sequences, 60 s budget. |
| L7 | No `maxItems` keyword for "dependsOn empty" | Resolved: `maxItems` added. |
| L8 | Source-map paths are ambiguous for keys with `.` or `[` | Resolved: longest unambiguous prefix, else the task line. Test 16. |
| L9 | CLI gaps | Resolved: anonymous servers, exit code 4 for `409` and `413`, token-file trimming and permission warning, literal loopback, Node feature check, warning suppressed. Test 17. |
| L10 | Editor association missed the JSON examples; descriptions had no mechanism | Resolved: root `$schema` accepted and added to the examples; descriptions copied by hand into the generator's table. |
| L11 | Dry-run interactions unstated | Resolved: triggers, HA, load and rate limiting stated. |
| Gates | Missing cases | Added to tests 1a, 2, 5, 6, 10, 15, 16, 17, 19. The guard's limit (a rule not tied to a constant and not in the corpus) is named under Generation. |

## Open points to check at implementation

- The cases of test 0 whose outcome is inferred rather than observed (record duplicates before and after the
  creator has all its components); test 0 records whatever today's behaviour is.
- How to read the path of a duplicate-field error from the parser context in Jackson 2.19 (the enclosing object's
  path plus the member name), for `describe`.
- Jackson's default `maxNumberLength` in the version in use, for `NUMBER_TOO_LONG`.
- Whether the `yaml` library's composer recurses on deep flow collections, and the depth at which a `RangeError`
  appears in Node 22's default stack; test 13 decides whether the walk-time check is enough or a pre-scan of
  bracket depth is needed.
- The `yaml` library's node and error positions for multi-line and block scalars, for the source map.
- How editors' YAML support resolves `on` (the YAML language server reads YAML 1.2 by default and can be set to
  1.1): the docs' editor section should state the setting that matches the profile best.
- `fanout-wide-200.json`'s items appear to follow `200 + (37 * i) % 600`; the TypeScript twin uses the formula
  only if it reproduces all 200 values (A1 decides), otherwise the literal list.
- The size of the lazily loaded YAML chunk in the web build, to record in the PR.

## Deviations

Where the implementation differs from the text above, and why.

| # | Where | Deviation | Reason |
|---|---|---|---|
| 1 | Test 0 | Observed, not inferred: a duplicate member before a record has all its components keeps the last value; one after it (all ten task components, or all three of `fanOut`) is a `500` ("the request could not be processed"); `"handler": true` binds as `"true"` and fails as `UNKNOWN_HANDLER`; `"maxAttempts": ""` binds as `null`. | Pinned in `DefinitionParsingIT` before the change. The `500` is a reason more to refuse duplicates. |
| 2 | Strict parsing | Refused coercions read `<path>: invalid value for this field` (Jackson's `InvalidFormatException`) for strings given numbers or booleans, and `invalid value for this field` or `value has the wrong JSON type` for numeric or empty strings given to integers, rather than one wording. | `ProblemHandler.describe` renders the exception Jackson raises; both name the field, which is what the text asked. |
| 3 | Schema | Patterns end with `(?![\s\S])` instead of `$`, in the committed schema itself, rather than running the Java test validator with whole-string semantics. | One pattern text then behaves the same under Java's `find`, ECMAScript and the editors (M9); the reference validator needs no configuration. |
| 4 | Test 5 | The in-process S1/S2 check lives in `DefinitionSchemaConformanceIT` (it needs the application's mapper for the `DefinitionReader`), with the dry-run cases in the same class; corpus files carry their expected verdict in an `expect` member. | One class, one context; there is no SDK-side consumer of verdicts any more (cut M8a). |
| 5 | Test 5 | The pattern enumeration is exhaustive to 6 tokens (3,457,437 strings with the random part, 9.6 s on the development machine), not 7. | Seven tokens extrapolate to about two minutes, beyond the 60 s budget; the ADR's fallback. |
| 6 | YAML profile | A bracket-depth scan runs before parsing and refuses flow nesting beyond the limit (`TOO_DEEP`); brackets in plain scalars are counted, so it can only refuse more. | Open point: the parser library took 3.7 s on 1 MiB of `[`. With the scan every hostile input of test 13 ends well within 2 s. |
| 7 | YAML profile | Only the first `YAML_SYNTAX` error of a document is reported, and an anchor's or tag's position is that of the value it is attached to. | Later syntax errors are usually consequences of the first; the parser gives the value's range, not the anchor's. |
| 8 | Test 6 | Measured SnakeYAML readings: `y`, `n`, `0o17` and `1.2.3` are strings to it; `-.Inf` reads as -Infinity (it failed under a Turkish default locale, since SnakeYAML lowercases floats with it; the test loads with the root locale); `<<` as a value, `\/` and backslash-tab fail to load. All stay refused. | Recorded in the corpus (`yaml11`); `\/` and backslash-tab failing in a common 1.1 reader confirms R5's reason. |
| 9 | Emitter | A number literal with an exponent but no fraction or no sign is written in the profile's form with the same value (`1e5` as `1.0e+5`, `1E-7` as `1.0E-7`). | The profile refuses `1e5` (YAML 1.1 reads it as a string), so emitting the literal as it is would not read back. |
| 10 | CLI | A TypeScript or JavaScript source is read through the workflow's `toJsonText()` and the CLI's own JSON reader, not `toValue()`. | The workflow may come from another copy of the SDK, whose value classes are not the CLI's (found by `check-examples`, where the examples import the built SDK). |
| 11 | CLI | A missing source file exits with 2 (usage) like an unsupported extension. | It is the caller's mistake, not a connection or server failure. |
| 12 | Builder | Extra codes: `INVALID_NUMBER` (an `exact()` literal that is not a JSON number within the double range), `UNSUPPORTED_VALUE` (`undefined` in an array, class instances). | Cases the text did not name. |
| 13 | SDK | A third entry, `@flowyard/sdk/json` (the exact JSON model, reader, writer, equality and source map), besides the builder and `@flowyard/sdk/yaml`. | The dashboard needs the exact reader and `locate` without the builder (M5). |
| 14 | SDK | `@typescript-eslint/no-unsafe-class-instance-assignment` is off in the SDK's lint configuration. | The rule overflows the stack on the recursive `Json` and `TemplateJson` types. |
| 15 | Examples | `examples/ts/tsconfig.json` (not `examples/tsconfig.json`) type-checks the TypeScript twins. | Every `examples/*.json` is an example definition to the checks; a tsconfig there would be read as one. |
| 16 | Repository | `.gitattributes` marks `schema/conformance/**` as `-text`. | The corpora are compared byte for byte (positions, byte order marks, UTF-16 input); line-ending conversion on checkout would change them. |
| 17 | Source map | When the whole path matches in several ways, the deepest node every match passes through is used; the longest unambiguous prefix applies only when nothing matches the whole path. | The longest unique prefix could be a node of one reading only (`a` for a path that may mean the member `a.b`). |
| 18 | Web | The web image is built from the repository root and `web/package.json` links the SDK already, before the dashboard uses it. | Owned by this step so that the dashboard step only adds pages; the smoke stack built and served it. |
| 19 | YAML profile | Deviation 6 revised after the implementation review: nesting is counted from the `yaml` package's lexer tokens (flow collections across the document, block sequence and explicit key indicators per line), not by a hand scan of quotes and brackets. | A quote in a plain scalar (`a: don't`) put the hand scan into quote mode and let 1 MiB of `[` reach the parser (4.8 s); the lexer knows scalars, is linear and is not recursive. Test 13 covers both quote variants and `- - -` on one line. |
| 20 | YAML profile | Also refused: plain scalars the `yaml` library's YAML 1.1 schema reads as numbers although the 1.1 spec reads strings (`e5`, `.e5`, `E-19`, `0:11`, `0_9`). | Found by fuzzing against that reader (the tests' oracle); a fuzz of numeric-looking values, keys and emitted documents against both readers is now part of test 9. |
| 21 | CLI | A token that is not visible ASCII (`[\x21-\x7E]+` after trimming one line break and a byte order mark) is refused with exit 2 before any request; connection errors show only the origin and a system error code; `--token=<value>` is refused without echoing it. | fetch quotes the header value in its error for an invalid token, which printed the token. |
| 22 | CLI | A 2xx answer that is not JSON exits 3; `FLOWYARD_URL` may carry a base path, which is kept. | A proxy's page is not an invalid definition; an API behind a path prefix is a valid deployment. |
| 23 | Strict parsing | `MapperFeature.ALLOW_COERCION_OF_SCALARS` is not turned off on the copy; the explicit coercion configs (numbers and booleans to strings, strings and empty strings to integers) do the work. | The model has no boolean or floating-point fields, so the feature would change nothing today; the configs name exactly what is refused. A boolean field added later needs its own coercion config. |
| 24 | Strict parsing | Read failures are thrown as `MalformedBodyException`, handled by `ProblemHandler` with the same `400` "Malformed request body" problem, not rethrown as `HttpMessageNotReadableException`. | Same output, no fake HTTP input message. |
| 25 | Strict parsing | Content after the definition (`{...} garbage`, `{...}{...}`) is refused (`FAIL_ON_TRAILING_TOKENS`), and a declared charset other than UTF-8 is decoded before reading. | The first was accepted before as well; the SDK's reader refuses it. The second keeps what the JSON converter did before the body became `byte[]`. |
| 26 | Dry run | `definition` goes through `CAST(... AS jsonb)::text` in the read-only transaction. | Exactly the stored form: jsonb normalises numbers (`1.0E20`), which the Jackson-written text did not. |
| 27 | Test 5 | The in-process S2 check accepts only the six whole-document codes; `UNKNOWN_HANDLER` and `LIMIT_EXCEEDED` count as server-only only in the dry-run cases over HTTP. | With the wider set a new local rule reported under one of them would pass unnoticed. |
| 28 | Web | Switching between JSON and YAML with text in the editor converts it exactly (the SDK's reader or compiler, then its emitter or the exact JSON writer) when the text compiles, and otherwise keeps the text and the format and shows the compile errors; the Check result shows the stored form in the editor's format. | Decided with the design, beyond "a switch sets the format": a switch that only relabelled the text would compile it as the wrong language. |
| 29 | Web | The Register page starts empty, with Load sample filling the hello-flow sample in the selected format; Tidy JSON is gone (the format switch rewrites valid text). | The design's empty state and the paste offer need an empty editor. |
| 30 | Web | Refusals show the compiler's own codes, messages and positions, not the artboard's sample wording: an anchor and its alias are two problems with a line each, a duplicate key names only its second occurrence, and an unquoted `{runId}:{taskKey}` is the parser's `YAML_SYNTAX` at the point it fails. The "reads two ways" table shows a value for the boolean and null spellings and the reading's words ("an octal integer") for the others. Line buttons of API violations name the line only; compile errors add the column. | One wording for the CLI and the dashboard; a looked-up path has no column of its own. |
| 31 | Web | On narrow screens Load sample stays, as a full-width row under Check and Register; the shell's header is the existing one, not the artboard's. | The artboard's narrow Register card has no way to fill the sample; the header belongs to every page, not to M1. |
| 32 | Gate A10 | `pnpm check-entry` builds once more with `--manifest` into `node_modules/.tmp`, follows the entry's static imports and fails when one of those chunks holds the yaml library or when no lazy chunk does. The shipped build has no manifest. | The manifest would otherwise be served by nginx; the check proves both sides. The lazy chunk was 105.5 KiB (33.9 KiB gzip) at the time of writing. |
| 33 | Test 20 | The spec registers the fanout-thumbnails twins under a fresh name (`wac-thumbs-<time>`), so the first registration creates the workflow on any stack; it then checks the JSON twin (`unchanged`), downloads the YAML and registers it (`unchanged`, same version). | Other specs and earlier runs on the same stack may already hold `fanout-thumbnails`. |
| 34 | Test 13 | The 100,000-key mapping (legal input) has its own bound of 6 s; the 2 s budget applies to the hostile inputs, which must be refused. `%` directive lines are found in the lexer pass, so a document is lexed once and parsed once (no second parser pass). | Accepting a large valid document took 1.2 to 1.5 s idle and over 3 s on a loaded machine, a flake risk against 2 s; dropping the second pass brought it to about 0.8 s on the development machine, for every document, the dashboard's included. |
