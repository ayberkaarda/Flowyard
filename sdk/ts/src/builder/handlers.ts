import type { Json, Template, TemplateJson } from './values.ts';

/**
 * What a task runs: a handler name and its input. `I` is the input's type; a run whose input holds placeholders is
 * accepted only by {@link fanOut}.
 */
export interface Run<I> {
  readonly handler: string;
  readonly input?: I;
  readonly hasInput: boolean;
}

/** Integer-valued fields in a fan-out may be a placeholder (`item('millis')`). */
type Int = number | Template;

/** `echo`: returns its input. */
export function echo<const I extends TemplateJson>(input: I): Run<I> {
  return { handler: 'echo', input, hasInput: true };
}

/** `sleep`: waits `millis` (0 to 3,600,000); other members are ignored by the handler. */
export function sleep<const I extends { readonly millis: Int } & { readonly [key: string]: TemplateJson }>(
  input: I): Run<I> {
  return { handler: 'sleep', input, hasInput: true };
}

/** Input of `http.call` (docs/workflow-definition.md, Built-in handlers). */
export interface HttpCallInput {
  readonly url: string | Template;
  readonly method?: string | Template;
  readonly body?: TemplateJson;
  readonly headers?: { readonly [name: string]: string | Template };
  readonly timeoutMillis?: Int;
}

/** `http.call`: calls `url`, public addresses only unless the worker allows others. */
export function httpCall<const I extends HttpCallInput>(input: I): Run<I> {
  return { handler: 'http.call', input, hasInput: true };
}

/** `fail.randomly`: fails with probability `p` (default 0.5). */
export function failRandomly<const I extends { readonly p?: number | Template }>(input?: I): Run<I> {
  return input === undefined ? { handler: 'fail.randomly', hasInput: false }
    : { handler: 'fail.randomly', input, hasInput: true };
}

/** `collect`: the join of a fan-out; returns the children's outputs. Takes no input. */
export function collect(): Run<never> {
  return { handler: 'collect', hasInput: false };
}

/** Any handler by name, for custom handlers (`flowyard.handlers.additional`). */
export function handler<const I extends TemplateJson = Json>(name: string, input?: I): Run<I> {
  return input === undefined ? { handler: name, hasInput: false } : { handler: name, input, hasInput: true };
}
