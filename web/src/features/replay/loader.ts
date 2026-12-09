import type { HistoryEntry, HistoryPage, HistorySnapshot } from '../../api/history';
import { ApiError, NetworkError } from '../../api/client';
import { emptyFold, foldFromSnapshot, type FoldContext } from './fold';
import { createFolder, emptyTimeline, ingest, isLocal, lastTx, timelineFrom, trim, type Folder, type Timeline } from './timeline';

/** Up to this many entries are loaded and folded in the browser; longer histories load around the position. */
export const MAX_LOADED = 20_000;
/** Wake-ups (events of the run, a resync, a reconnect) are coalesced over this long. */
export const WAKE_DEBOUNCE_MS = 250;
/** While the history is not complete it is read again at least this often. */
export const POLL_MS = 2000;
/** Jumps in a long history ask for a snapshot once the scrubber has rested this long. */
export const JUMP_DEBOUNCE_MS = 150;
/** In a long history, the next page is read when the position comes this close to the end of what is held. */
const NEAR_END = 50;
/** Transactions kept in front of the position when the window makes room. */
const KEEP_BEFORE = 50;
/** Room left for one page when the window is trimmed. */
const PAGE_ROOM = 500;
/** Wait before reading again after a failure that may pass (no Retry-After given). */
export const RETRY_MS = 2000;

export type ReplayView = 'loading' | 'replay' | 'list' | 'unrecorded' | 'error';

export type HistoryMeta = Omit<HistoryPage, 'entries'>;

export interface LoaderState {
  view: ReplayView;
  meta: HistoryMeta | null;
  timeline: Timeline;
  folder: Folder;
  /** Entries listed (not folded) when the prefix was pruned or a gap ended the replay. */
  list: HistoryEntry[];
  /** A gap ended a replay that was under way. */
  gap: boolean;
  /** The history is too long to hold: positions outside the window are reached by snapshot. */
  windowed: boolean;
  /** Positions run from 1 to this (0: nothing sequenced yet). */
  lastPosition: number;
  /** A jump is waiting for its snapshot. */
  jumping: boolean;
  error: unknown;
}

export interface LoaderDeps {
  /** `limit` is only given for a probe that reads the history's figures, not its entries. */
  fetchPage: (afterSeq: number, signal: AbortSignal, limit?: number) => Promise<HistoryPage>;
  fetchSnapshot: (tx: number, signal: AbortSignal) => Promise<HistorySnapshot>;
  ctx: FoldContext;
  maxLoaded?: number;
  /** The position asked for by a deep link (null: the last one). Used to pick the first window. */
  initial?: number | null;
}

const metaOf = (page: HistoryPage): HistoryMeta => ({
  runId: page.runId,
  recorded: page.recorded,
  replayable: page.replayable,
  runState: page.runState,
  live: page.live,
  caughtUp: page.caughtUp,
  complete: page.complete,
  firstSeq: page.firstSeq,
  lastSeq: page.lastSeq,
  lastTx: page.lastTx,
  truncatedAfterSeq: page.truncatedAfterSeq,
  droppedCount: page.droppedCount,
  prunedAt: page.prunedAt,
  nextAfterSeq: page.nextAfterSeq,
  hasMore: page.hasMore,
  gap: page.gap,
});

/**
 * Reads a run's history the way ADR 0009 prescribes: pages after a cursor that only ever moves to
 * `nextAfterSeq`, transactions shown only when complete, a gap ends the replay, and while the
 * history is not complete it is read again on every wake-up and at least every 2 s. The window
 * held never grows past `maxLoaded` entries: when it is full and the position cannot spare
 * anything in front of it, reading stops (the history's figures are still probed) until the
 * position moves on.
 */
export class ReplayLoader {
  private state: LoaderState;
  private readonly listeners = new Set<() => void>();
  private readonly deps: LoaderDeps;
  private readonly max: number;
  private generation = 0;
  private busy = false;
  private again = false;
  private focus = 0;
  /** The position last asked for; a seek to another one abandons a snapshot still on its way. */
  private target = 0;
  private seekId = 0;
  /** The list's own cursor (the stored-entries view), always a page's nextAfterSeq or 0. */
  private listCursor = 0;
  private want: { find: (t: Timeline) => number | null; resolve: (tx: number | null) => void } | null = null;
  private wakeTimer: ReturnType<typeof setTimeout> | null = null;
  private pollTimer: ReturnType<typeof setTimeout> | null = null;
  private jumpTimer: ReturnType<typeof setTimeout> | null = null;
  private abort = new AbortController();
  private disposed = false;

  constructor(deps: LoaderDeps) {
    this.deps = deps;
    this.max = deps.maxLoaded ?? MAX_LOADED;
    const timeline = emptyTimeline();
    this.state = {
      view: 'loading',
      meta: null,
      timeline,
      folder: createFolder(timeline.base, deps.ctx),
      list: [],
      gap: false,
      windowed: false,
      lastPosition: 0,
      jumping: false,
      error: null,
    };
  }

  getState = (): LoaderState => this.state;

  isDisposed(): boolean {
    return this.disposed;
  }

  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };

  private set(patch: Partial<LoaderState>): void {
    if (this.disposed) return;
    const next = { ...this.state, ...patch };
    next.lastPosition = next.windowed ? Math.max(next.meta?.lastTx ?? 0, lastTx(next.timeline)) : lastTx(next.timeline);
    this.state = next;
    for (const l of this.listeners) l();
  }

  start(): void {
    void this.pump();
  }

  /** Something may have changed (an event of the run, a resync, a reconnect). */
  wake(): void {
    if (this.disposed || this.wakeTimer) return;
    this.wakeTimer = setTimeout(() => {
      this.wakeTimer = null;
      void this.pump();
    }, WAKE_DEBOUNCE_MS);
  }

  retry(): void {
    this.set({ error: null, view: this.state.meta ? this.state.view : 'loading' });
    void this.pump();
  }

  /** The position on screen: keeps a long history's window around it. */
  setFocus(p: number): void {
    this.focus = p;
    const { timeline, windowed, meta } = this.state;
    if (windowed && meta?.hasMore !== false && lastTx(timeline) - p < NEAR_END && isLocal(timeline, p)) void this.pump();
  }

  /** Makes position `p` foldable: at once when held, else by a (debounced) snapshot jump. */
  ensure(p: number): void {
    this.setFocus(p);
    if (p !== this.target) {
      this.target = p;
      this.seekId += 1;
    }
    if (this.jumpTimer) {
      clearTimeout(this.jumpTimer);
      this.jumpTimer = null;
    }
    if (p < 1 || isLocal(this.state.timeline, p) || this.state.view !== 'replay') {
      if (this.state.jumping) this.set({ jumping: false });
      return;
    }
    this.set({ jumping: true });
    this.jumpTimer = setTimeout(() => {
      this.jumpTimer = null;
      void this.jump(p);
    }, JUMP_DEBOUNCE_MS);
  }

  /**
   * Reads forward from the window's end until `find` names a transaction (or there is nothing
   * more, or no room): the next change of a task that lies beyond what is held.
   */
  findForward(find: (t: Timeline) => number | null): Promise<number | null> {
    const hit = find(this.state.timeline);
    if (hit !== null || this.disposed) return Promise.resolve(hit);
    this.settleWant(null);
    return new Promise((resolve) => {
      this.want = { find, resolve };
      void this.pump();
    });
  }

  dispose(): void {
    this.disposed = true;
    this.abort.abort();
    for (const t of [this.wakeTimer, this.pollTimer, this.jumpTimer]) if (t) clearTimeout(t);
    this.settleWant(null);
    this.listeners.clear();
  }

  private settleWant(tx: number | null): void {
    const want = this.want;
    this.want = null;
    want?.resolve(tx);
  }

  /** A result of an older generation (a jump started since) or of a disposed loader is dropped. */
  private stale(gen: number): boolean {
    return gen !== this.generation || this.disposed;
  }

  /** A wake-up arrived while a page was being read. */
  private wokenMeanwhile(): boolean {
    return this.again;
  }

  private schedule(ms: number): void {
    if (this.pollTimer) clearTimeout(this.pollTimer);
    this.pollTimer = setTimeout(() => {
      this.pollTimer = null;
      void this.pump();
    }, ms);
  }

  /**
   * Whether the window is full. Makes room in front of the position first (keeping
   * KEEP_BEFORE transactions before it); full means nothing more can be held now.
   */
  private full(): boolean {
    const { timeline, folder } = this.state;
    if (timeline.entryCount < this.max) return false;
    const trimmed = trim(timeline, folder, Math.max(0, this.max - PAGE_ROOM), Math.max(1, this.focus - KEEP_BEFORE));
    if (trimmed !== timeline) this.set({ timeline: trimmed, folder: createFolder(trimmed.base, this.deps.ctx), windowed: true });
    return this.state.timeline.entryCount >= this.max;
  }

  private async jump(p: number): Promise<void> {
    const gen = ++this.generation;
    const seek = this.seekId;
    this.busy = true;
    try {
      const base = p - 1 >= 1 ? foldFromSnapshot(await this.deps.fetchSnapshot(p - 1, this.abort.signal)) : emptyFold();
      if (this.stale(gen)) return;
      if (seek !== this.seekId) {
        // The position moved on while the snapshot was on its way: keep the window as it is.
        this.busy = false;
        this.set({ jumping: false });
        void this.pump();
        return;
      }
      const timeline = timelineFrom(base);
      this.set({ timeline, folder: createFolder(base, this.deps.ctx), windowed: true, error: null });
      this.busy = false;
      await this.pump(true);
      if (!this.stale(gen)) this.set({ jumping: false });
    } catch (error) {
      if (this.stale(gen)) return;
      this.busy = false;
      // A history that became unreplayable (pruned meanwhile) is listed instead, from the start
      // of what is stored; nothing folded is kept.
      if (error instanceof ApiError && error.status === 409) {
        this.listCursor = 0;
        const empty = emptyTimeline();
        this.set({ jumping: false, view: 'list', gap: true, list: [], timeline: empty, folder: createFolder(empty.base, this.deps.ctx) });
        void this.pump();
        return;
      }
      this.set({ jumping: false, error });
    }
  }

  /**
   * Reads pages from the cursor. `once` reads a single page (a jump's first look) unless a
   * wake-up arrived meanwhile; otherwise it keeps reading while there is more to hold, then
   * schedules the next poll. Failures that may pass are retried from the same cursor.
   */
  private async pump(once = false): Promise<void> {
    if (this.disposed) return;
    if (this.busy) {
      this.again = true;
      return;
    }
    this.busy = true;
    const gen = this.generation;
    let failed: unknown = null;
    try {
      for (;;) {
        this.again = false;
        const probe = this.state.view !== 'list' && this.state.view !== 'loading' && this.full();
        const cursor = this.state.view === 'list' ? this.listCursor : this.state.timeline.afterSeq;
        const page = await this.deps.fetchPage(cursor, this.abort.signal, probe ? 1 : undefined);
        if (this.stale(gen)) return;
        const more = probe && !page.gap ? this.takeFigures(page) : this.take(page);
        if (this.want) {
          const hit = this.want.find(this.state.timeline);
          if (hit !== null || !page.hasMore || probe) this.settleWant(hit);
        }
        const woken = this.wokenMeanwhile();
        if (once && !woken) break;
        if (!more && !woken && !this.want) break;
      }
    } catch (error) {
      if (this.stale(gen)) return;
      failed = error;
      this.set({ error, view: this.state.meta || this.state.view !== 'loading' ? this.state.view : 'error' });
    } finally {
      if (!this.stale(gen)) this.busy = false;
    }
    if (this.stale(gen)) return;
    this.settleWant(null);
    if (failed !== null) {
      const transient = failed instanceof NetworkError || (failed instanceof ApiError && [429, 502, 503, 504].includes(failed.status));
      if (transient) {
        const after = failed instanceof ApiError && failed.retryAfter !== null ? failed.retryAfter * 1000 : RETRY_MS;
        this.schedule(Math.max(250, after));
      }
      return;
    }
    if (this.state.view !== 'unrecorded' && !(this.state.meta?.complete ?? false)) this.schedule(POLL_MS);
  }

  /** A probe while the window is full: the figures move on, the cursor and the window stay. */
  private takeFigures(page: HistoryPage): boolean {
    const held = this.state.meta;
    const meta = { ...metaOf(page), nextAfterSeq: held?.nextAfterSeq ?? this.state.timeline.afterSeq, hasMore: true };
    this.set({ meta, windowed: true, error: null });
    return false;
  }

  /** Takes one page in. Returns whether another page should be read at once. */
  private take(page: HistoryPage): boolean {
    const meta = metaOf(page);
    const s = this.state;
    if (!page.recorded) {
      this.set({ meta, view: 'unrecorded', error: null });
      return false;
    }
    // Listing only: the prefix is gone, or a gap ended the replay earlier. Rows retention has
    // removed since (below firstSeq) leave the list.
    if (s.view === 'list' || (s.view === 'loading' && !page.replayable && page.lastSeq >= 1)) {
      const kept = s.view === 'list' ? s.list.filter((e) => e.seq >= page.firstSeq) : [];
      const list = [...kept, ...page.entries.filter((e) => e.seq > this.listCursor || s.view !== 'list')];
      this.listCursor = page.nextAfterSeq;
      this.set({ meta, view: 'list', list: list.length > this.max ? list.slice(list.length - this.max) : list, error: null });
      return page.hasMore;
    }
    if (page.gap) {
      // Retention deleted entries the cursor had not passed: never fold across it.
      this.listCursor = page.nextAfterSeq;
      this.set({ meta, view: 'list', gap: s.view === 'replay' || s.timeline.entryCount > 0 || s.timeline.base.tx > 0, list: page.entries, error: null });
      return page.hasMore;
    }
    if (s.view === 'loading' && page.lastSeq > this.max) {
      // Too long to hold: open at the position asked for (or the last) by snapshot.
      const target = Math.min(Math.max(1, this.deps.initial ?? page.lastTx), page.lastTx);
      this.target = target;
      this.set({ meta, view: 'replay', windowed: true, error: null });
      void Promise.resolve().then(() => this.jump(target));
      return false;
    }
    // Pages are contiguous after the cursor: anything else is not certified and is not folded.
    const first = page.entries.find((e) => e.seq > s.timeline.afterSeq);
    const expectTx = lastTx(s.timeline) + (s.timeline.pending.length > 0 ? 0 : 1);
    if (first && (first.seq !== s.timeline.afterSeq + 1 || (s.timeline.pending.length === 0 && first.tx !== expectTx))) {
      throw new Error(`The history did not continue where it was read up to (entry ${String(s.timeline.afterSeq)}).`);
    }
    let windowed = s.windowed;
    let timeline = ingest(s.timeline, page.entries, page.nextAfterSeq);
    if (timeline.entryCount > this.max) timeline = trim(timeline, s.folder, this.max, Math.max(1, this.focus - KEEP_BEFORE));
    const folder = timeline.base === s.folder.base ? s.folder : createFolder(timeline.base, this.deps.ctx);
    if (!windowed && timeline.entryCount >= this.max && page.hasMore) windowed = true;
    // Initial load of a short history: stay "loading" until everything is in.
    const loading = s.view === 'loading' && page.hasMore && !windowed;
    this.set({ meta, timeline, folder, windowed, view: loading ? 'loading' : 'replay', error: null });
    if (!page.hasMore) return false;
    if (!windowed) return true;
    return lastTx(timeline) - this.focus < NEAR_END;
  }
}
