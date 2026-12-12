# Workflow-as-code: YAML and TypeScript

The API takes a workflow definition as JSON ([workflow-definition.md](workflow-definition.md)). The SDK in
[`sdk/ts`](../sdk/ts) lets you write the same definition as commented YAML or as typed TypeScript and compiles it to
that JSON; the `flowyard` CLI compiles, checks and registers it. The design and its guarantees are in
[ADR 0011](adr/0011-workflow-as-code.md).

Writing the same workflow in YAML, TypeScript or JSON gives the same definition, so it registers as the same version.
The compiler never adds defaults, never reorders anything and keeps every number exactly as written; when a source
could be read two ways, it refuses it and says how to write it.

| Notation | Good for | Example |
|---|---|---|
| JSON | What the API stores and serves | [`examples/fanout-thumbnails.json`](../examples/fanout-thumbnails.json) |
| YAML | Hand-written definitions with comments, diffable in review | [`examples/yaml/fanout-thumbnails.flowyard.yaml`](../examples/yaml/fanout-thumbnails.flowyard.yaml) |
| TypeScript | Generated or repetitive definitions, typed handler inputs | [`examples/ts/fanout-thumbnails.ts`](../examples/ts/fanout-thumbnails.ts) |

## Quick start

The SDK is not published to a package registry yet; use it from the repository (Node 22.18 or later for
TypeScript sources, any supported Node for YAML and JSON):

```bash
cd sdk/ts && pnpm install && pnpm build && cd ../..
cd examples && pnpm install && cd ..          # only for the TypeScript examples

export FLOWYARD_TOKEN=...                     # the operator token
node sdk/ts/dist/cli/main.js compile  examples/yaml/fanout-thumbnails.flowyard.yaml
node sdk/ts/dist/cli/main.js validate examples/ts/fanout-thumbnails.ts
node sdk/ts/dist/cli/main.js register examples/yaml/fanout-thumbnails.flowyard.yaml
```

In a project of your own, add the SDK as a dependency (`pnpm add <path to the repository>/sdk/ts`, or a tarball made
with `pnpm pack` in `sdk/ts`); the CLI is then `pnpm exec flowyard`.

## YAML

```yaml
# yaml-language-server: $schema=../../schema/workflow-definition.schema.json
name: fanout-thumbnails
tasks:
  - key: list
    handler: echo
    input:
      items:
        - {name: harbour.png, millis: 900}
        - {name: dunes.png, millis: 700}
  - key: resize
    handler: sleep
    fanOut: {from: list, path: $.items, maxItems: 50}
    input:
      millis: ${item.millis}
      file: thumbs/${index}-${item.name}
    idempotencyKey: "{runId}:{taskKey}"    # starts with {, so it is quoted
  - key: collect
    handler: collect
    dependsOn: [resize]
```

A YAML file is a literal picture of the JSON it compiles to: mappings become objects, sequences arrays, and scalars
strings, numbers, booleans or null. There are no YAML-only features (no includes, variables or defaults); re-use and
generation belong in TypeScript.

### Scalars

YAML 1.1 and YAML 1.2 read some unquoted values differently (`on` is a boolean in 1.1 and a string in 1.2; `0755` is
an octal number in 1.1). The compiler accepts an unquoted value as a non-string only in a form every YAML version and
JSON read alike, and refuses the others with a message naming both readings:

| Unquoted | Result |
|---|---|
| `null`, `true`, `false` | null, booleans |
| `42`, `-17`, `0` | integers |
| `1.5`, `-0.25`, `1.0e+5`, `2.5E-3` | numbers (an exponent needs a fraction and a sign) |
| anything else not listed below | a string |
| `yes`, `no`, `on`, `off`, `y`, `n`, `True`, `FALSE`, `Null`, `~` | refused: quote it (`"on"`) or write `true`, `false`, `null` |
| `0x1F`, `0o17`, `0b101`, `017`, `+5`, `1_000`, `1:30` | refused: quote it or write a plain decimal |
| `1e5`, `1.0e5`, `e5`, `.5`, `5.`, `1.2.3`, `.inf`, `.nan`, `0:11`, `0_9` | refused: quote it or write `100000`, `1.0e+5`, `0.5` |
| `2026-12-12`, `2026-12-12T10:00:00Z`, `<<`, `=` | refused: quote it |
| `key:` with nothing after it | refused: write `null` or `""` |

Quoted values are always strings, so `"yes"`, `'0755'` and `"1e5"` are fine. A value starting with `{` or `[` is a
mapping or sequence in YAML, so idempotency key templates such as `{runId}:{taskKey}` must be quoted, and so must a
placeholder inside a flow mapping (`input: {millis: "${item.millis}"}`), where `}` would end the mapping.

### Refused constructs

| Construct | Why |
|---|---|
| Anchors and aliases (`&a`, `*a`), merge keys (`<<: *a`) | Aliases are how a small YAML file becomes a huge value; nothing is ever expanded. |
| Tags (`!!str`, `!custom`) and `%YAML` / `%TAG` directives | They change how values are read, and readers disagree on them. |
| A second document (`---` after content) | One file holds one definition. |
| A key given twice in one mapping (`a` and `"a"` are the same key) | Some readers keep the last one silently. |
| Keys that are not strings (`200:`, `true:`, `? [a, b]`) | JSON members are strings; write `"200":`. |
| The escapes `\/` and backslash-tab in double quotes | Not in YAML 1.1, refused by common YAML 1.1 readers; write `/` and `\t`. |
| The characters U+0085, U+2028, U+2029 written as they are | Line breaks in YAML 1.1 only; write them as escapes in double quotes. |
| UTF-16 or UTF-32 files | Write UTF-8 (a byte order mark at the start is fine). |

Limits: 1 MiB of source (`--max-bytes` raises it), 64 levels of nesting, number literals of at most 1,000
characters and within the range of a double.

Errors name the file, line and column, the code and the path of the value:

```
thumbnails.yaml:17:13 YAML_AMBIGUOUS_SCALAR tasks[2].input.on: 'on' is a boolean in YAML 1.1 and a string elsewhere; quote it as "on" if it is text, or write true
```

## TypeScript

```ts
import { collect, echo, fanOut, index, item, sleep, task, text, workflow } from '@flowyard/sdk';

const millis = { harbour: 900, lighthouse: 1400, dunes: 700 };

const list = task('list', echo({
  items: Object.entries(millis).map(([name, ms]) => ({ name: `${name}.png`, millis: ms })),
}));

const resize = fanOut('resize', {
  from: list,
  path: '$.items',
  maxItems: 50,
  run: sleep({ millis: item('millis'), file: text`thumbs/${index()}-${item('name')}` }),
  maxAttempts: 3,
});

const join = task('collect', collect(), { dependsOn: [resize] });

export default workflow({ name: 'fanout-thumbnails', tasks: [list, resize, join] });
```

- `task(key, run, options?)` and `fanOut(key, options)` return references; `dependsOn` takes references or keys.
  `workflow({name, tasks, scheduling?})` builds the definition; `tasks` is written in the order given.
- Options not given are not written, so the API's defaults apply. `toJsonText()` gives the JSON text,
  `JSON.stringify(workflow)` works too.
- Handlers: `echo(value)`, `sleep({millis})`, `httpCall({url, method?, body?, headers?, timeoutMillis?})`,
  `failRandomly({p?})`, `collect()`, and `handler(name, input?)` for custom handlers.
- Fan-out placeholders: `item()` and `item('a.b')` stand for `${item}` and `${item.a.b}`, `index()` for `${index}`,
  and `` text`...` `` builds a string template. A plain string containing `${` inside a fan-out's input is an error
  (in TypeScript, `` `${x}` `` in backticks is interpolation, so it is almost always a mistake); `literal('...')`
  writes such text as it is.
- The types catch the structural rules: a fan-out cannot take its items from another fan-out, has no `dependsOn`, and
  placeholders are only accepted in a fan-out's input.
- Numbers are checked: `NaN`, `Infinity` and integers beyond `Number.isSafeInteger` are errors; `exact('9007199254740993')`
  writes a literal a JavaScript number cannot hold.
- Workflow files use erasable TypeScript only (no `enum`, no `namespace`): Node runs them by stripping the types, without
  checking them, so run `tsc --noEmit` (with `erasableSyntaxOnly`) over them in your build.

The SDK checks what the types cannot; ranges, patterns, the graph, the known handlers and the limits are the API's,
checked by `flowyard validate`.

## CLI

```
flowyard compile  <source> [-o out.json] [--compact] [--export name]
flowyard validate <source> [--export name]
flowyard register <source> [--dry-run] [--export name]
flowyard export   <name> [--version n] [--format yaml|json]
```

| Command | What it does |
|---|---|
| `compile` | Prints the JSON definition (or writes it with `-o`). Needs no server. |
| `validate` | Compiles, then asks the API with `POST /workflows?dryRun=true`: every rule is checked and nothing is written. |
| `register` | Compiles and registers; prints `created version N` or `unchanged version N`. `--dry-run` is `validate` with `register`'s output. |
| `export` | Prints a stored version as YAML (default) or JSON. It is the stored form, with defaults filled in. |

Sources are chosen by extension: `.yaml`/`.yml`, `.json`, and `.ts`, `.mts`, `.js`, `.mjs` (the default export, or
`--export name`, must be a workflow built with the SDK). Importing a TypeScript or JavaScript source runs it, as
`node` would: only run sources you trust.

**Connection.** `FLOWYARD_URL` (default `http://localhost:8080`) and the token from `FLOWYARD_TOKEN` or
`--token-file <path>` (one trailing line break is ignored; on Linux and macOS a file other users can read gets a
warning). There is deliberately no `--token` option, so the token never shows up in a process list or shell history.
The token is only sent over `https` or to `localhost`, `127.0.0.0/8` and `::1` (decided from the URL, without a DNS
lookup); set `FLOWYARD_ALLOW_HTTP=1` to send it over plain http on a network you trust. Redirects are not followed.
A token with whitespace, control or non-ASCII characters is refused before anything is sent, and errors never quote
request headers. `FLOWYARD_URL` may include a base path (`https://host/flowyard`).
Without a token, no `Authorization` header is sent (for an API started with `FLOWYARD_ALLOW_ANONYMOUS`).

**Output.** Problems are printed as `file:line:column CODE path: message`; for YAML and JSON sources the API's
violations are mapped back to the line of the value they name. `--json` prints machine-readable output.

| Exit code | Meaning |
|---|---|
| 0 | Success |
| 1 | The definition is invalid (compile errors or the API's `400`) |
| 2 | Usage error (unknown option or command, missing file, unsupported source, Node too old for TypeScript) |
| 3 | Connection failure, `401`, `403`, `404`, a server error, or an answer that is not JSON |
| 4 | `409` (a registration lost a version race; retrying is safe) or `413` (larger than `max-body-bytes`) |

## In the dashboard

The Register page takes a definition as JSON or YAML; the switch beside the editor sets the format and is remembered
per browser (the Workflows page shares it). YAML is compiled in the browser by the same SDK the CLI uses, and only the
compiled JSON is sent. With text in the editor the switch converts it exactly, or, when the text does not compile,
keeps it as it is and shows why. Pasting text that does not start with `{` into an empty JSON editor offers to read it
as YAML.

- **Check** asks the dry run and shows what registering would do: create the workflow (v1), make a new version, or
  change nothing. The stored form it would produce, with defaults filled in, is shown in the editor's format. Nothing
  is written; the answer is advisory.
- **Refusals** list every problem with its line: the compiler's own (with the column, for example
  `YAML_AMBIGUOUS_SCALAR` for `on: yes`) and the API's violations, which are looked up in the source map so a YAML
  source is marked on its YAML lines. The line is marked in the gutter, the token is underlined, and the line button
  puts the caret there. The marks go away on the first edit.

The Workflows page shows a stored version as JSON or YAML, with **Copy** and **Download**
(`<name>-v<version>.json` or `<name>-v<version>.flowyard.yaml`, the YAML with a comment naming its source, as
`flowyard export` writes it). The view is the stored form, read from the API's exact text, so a number such as
`9007199254740993` in an `input` is shown, copied and downloaded as itself, and a download registers as `unchanged`.

## Editor support

The JSON Schema of a definition is [`schema/workflow-definition.schema.json`](../schema/workflow-definition.schema.json)
(also shipped in the SDK package). It gives completion, documentation on hover and inline errors for every rule that
can be checked from one field.

- **JSON**: add `"$schema": "<path to the schema>"` at the root, as the examples do. The API accepts it there and
  never stores it.
- **YAML**: start the file with `# yaml-language-server: $schema=<path to the schema>` (understood by the YAML
  language server, which VS Code's YAML extension uses). Set the extension's YAML version to 1.1 if you want it to
  flag the values the compiler refuses; the compiler refuses them either way.
- **By file name**, in VS Code settings:

```json
{
  "json.schemas": [{ "fileMatch": ["*.flowyard.json"], "url": "./schema/workflow-definition.schema.json" }],
  "yaml.schemas": { "./schema/workflow-definition.schema.json": ["*.flowyard.yaml", "*.flowyard.yml"] }
}
```

## Keeping workflows in a repository

Keep the YAML or TypeScript sources next to your code and register them from CI:

```bash
pnpm exec flowyard validate workflows/nightly.flowyard.yaml   # in pull requests: every rule, nothing written
pnpm exec flowyard register workflows/nightly.flowyard.yaml   # on the main branch: a new version only if it changed
```

`register` is idempotent: an unchanged definition creates no version, so running it on every push is safe. Give CI
the token through a secret in `FLOWYARD_TOKEN`.

## For contributors

- The schema is generated from the Java model; after changing a field, its range or its pattern, run
  `./gradlew :api:updateDefinitionSchema` and commit the result. A change that adds a new validation rule adds a case
  to `schema/conformance/definitions/` for it.
- `schema/conformance/yaml/cases/` is the YAML profile's corpus, read by the SDK's tests and by the Java YAML 1.1
  cross-check; `schema/conformance/yaml/emitted/` is a sample of the emitter's output (`pnpm emitted-sample` in
  `sdk/ts` rewrites it).
- The examples are checked by `pnpm check-examples` in `sdk/ts` (each twin compiles to the committed JSON) and by the
  contract tests against a running stack (each twin registers as the JSON's version).
