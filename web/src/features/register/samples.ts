import type { DefinitionFormat } from '../definition/format';

/** The hello-flow sample in both formats; a test keeps the twins equal. */
export const SAMPLES: Record<DefinitionFormat, string> = {
  json: `{
  "name": "hello-flow",
  "tasks": [
    { "key": "fetch", "handler": "echo", "input": { "message": "fetched" } },
    { "key": "transform", "handler": "echo", "dependsOn": ["fetch"], "input": { "message": "shaped" } },
    { "key": "publish", "handler": "echo", "dependsOn": ["transform"], "input": { "message": "done" } }
  ]
}
`,
  yaml: `name: hello-flow
tasks:
  - key: fetch
    handler: echo
    input:
      message: fetched
  - key: transform
    handler: echo
    dependsOn: [fetch]
    input:
      message: shaped
  - key: publish
    handler: echo
    dependsOn: [transform]
    input:
      message: done
`,
};
