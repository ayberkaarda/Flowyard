/** A 1-based position in a source text. */
export interface Position {
  readonly line: number;
  readonly column: number;
}

/**
 * Where each value of a compiled source came from: a tree shaped like the value, with the position of every value
 * and, for object members, of the key.
 */
export interface SourceNode {
  readonly position: Position;
  /** Position of the member's key, for values that are object members. */
  keyPosition?: Position;
  readonly members?: Map<string, SourceNode>;
  readonly items?: SourceNode[];
}

/**
 * The position of the value at an API path (`tasks[0].input.a.b`), or of the nearest unambiguous ancestor.
 *
 * The API's paths are not escaped: member names are joined with `.` and indexes with `[n]`, so a key containing `.`
 * or `[` makes a path ambiguous. The path is matched against the tree member by member; the longest prefix that
 * resolves to exactly one node wins, and the root when nothing below it does. When the whole path matches in several
 * ways, the deepest node all of them pass through is used.
 */
export function locate(root: SourceNode | undefined, path: string): Position | undefined {
  if (root === undefined) {
    return undefined;
  }
  // Every node reachable by consuming a prefix of the path, with the number of characters consumed, and the chains
  // of nodes that consume all of it.
  const reached = new Map<number, Set<SourceNode>>();
  const complete: SourceNode[][] = [];
  const visit = (node: SourceNode, consumed: number, chain: SourceNode[] = [node]): void => {
    let set = reached.get(consumed);
    if (set === undefined) {
      set = new Set();
      reached.set(consumed, set);
    }
    set.add(node);
    if (consumed === path.length) {
      complete.push(chain);
      return;
    }
    const rest = path.slice(consumed);
    if (node.items !== undefined) {
      const m = /^\[(\d+)\]/.exec(rest);
      const item = m === null ? undefined : node.items[Number(m[1])];
      if (m !== null && item !== undefined) {
        visit(item, consumed + m[0].length, [...chain, item]);
      }
    }
    if (node.members !== undefined) {
      const lead = consumed === 0 ? '' : '.';
      if (lead !== '' && !rest.startsWith(lead)) {
        return;
      }
      const tail = rest.slice(lead.length);
      for (const [name, child] of node.members) {
        if (tail.startsWith(name)) {
          const after = tail.charAt(name.length);
          if (after === '' || after === '.' || after === '[') {
            visit(child, consumed + lead.length + name.length, [...chain, child]);
          }
        }
      }
    }
  };
  visit(root, 0);
  const at = (node: SourceNode): Position => (node === root ? node.position : (node.keyPosition ?? node.position));
  if (complete.length > 0) {
    // The path names a node: the deepest node every reading of it passes through.
    let common = complete[0] ?? [];
    for (const chain of complete.slice(1)) {
      let n = 0;
      while (n < common.length && n < chain.length && common[n] === chain[n]) {
        n++;
      }
      common = common.slice(0, n);
    }
    const node = common[common.length - 1];
    return node === undefined ? root.position : at(node);
  }
  const lengths = [...reached.keys()].sort((a, b) => b - a);
  for (const length of lengths) {
    const nodes = reached.get(length);
    if (nodes !== undefined && nodes.size === 1) {
      const [node] = nodes;
      if (node !== undefined) {
        return length === 0 ? node.position : (node.keyPosition ?? node.position);
      }
    }
  }
  return root.position;
}

/** Line and column (1-based) of each offset of a text. */
export class LineIndex {
  private readonly starts: number[] = [0];

  constructor(text: string) {
    for (let i = 0; i < text.length; i++) {
      if (text.charCodeAt(i) === 10) {
        this.starts.push(i + 1);
      }
    }
  }

  at(offset: number): Position {
    let lo = 0;
    let hi = this.starts.length - 1;
    while (lo < hi) {
      const mid = (lo + hi + 1) >> 1;
      if ((this.starts[mid] ?? 0) <= offset) {
        lo = mid;
      } else {
        hi = mid - 1;
      }
    }
    return { line: lo + 1, column: offset - (this.starts[lo] ?? 0) + 1 };
  }
}
