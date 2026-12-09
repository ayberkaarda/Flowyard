import type { HistoryEntry, HistoryPage, HistorySnapshot } from '../../api/history';
import { ApiError } from '../../api/client';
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
  fetchPage: (afterSeq: number, signal: AbortSignal) => Promise<HistoryPage>;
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
 * history is not complete it is read again on every wake-up and at least every 2 s.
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
    if (windowed && meta?.hasMore && lastTx(timeline) - p < NEAR_END && isLocal(timeline, p)) void this.pump();
  }

  /** Makes position `p` foldable: at once when held, else by a (debounced) snapshot jump. */
  ensure(p: number): void {
    this.setFocus(p);
    if (this.jumpTimer) {
      clearTimeout(this.jumpTimer);
      this.jumpTimer = null;
    }
    if (p < 1 || isLocal(this.state.timeline, p) || this.state.view !== 'replay') return;
    this.set({ jumping: true });
    this.jumpTimer = setTimeout(() => {
      this.jumpTimer = null;
      void this.jump(p);
    }, JUMP_DEBOUNCE_MS);
  }

  dispose(): void {
    this.disposed = true;
    this.abort.abort();
    for (const t of [this.wakeTimer, this.pollTimer, this.jumpTimer]) if (t) clearTimeout(t);
    this.listeners.clear();
  }

  /** A result of an older generation (a jump started since) or of a disposed loader is dropped. */
  private stale(gen: number): boolean {
    return gen !== this.generation || this.disposed;
  }

  /** A wake-up arrived while a page was being read. */
  private wokenMeanwhile(): boolean {
    return this.again;
  }

  private schedulePoll(): void {
    if (this.pollTimer) clearTimeout(this.pollTimer);
    this.pollTimer = setTimeout(() => {
      this.pollTimer = null;
      void this.pump();
    }, POLL_MS);
  }

  private async jump(p: number): Promise<void> {
    const gen = ++this.generation;
    this.busy = true;
    try {
      const base = p - 1 >= 1 ? foldFromSnapshot(await this.deps.fetchSnapshot(p - 1, this.abort.signal)) : emptyFold();
      if (this.stale(gen)) return;
      const timeline = timelineFrom(base);
      this.set({ timeline, folder: createFolder(base, this.deps.ctx), windowed: true });
      this.busy = false;
      await this.pump(true);
      if (!this.stale(gen)) this.set({ jumping: false });
    } catch (error) {
      if (this.stale(gen)) return;
      this.busy = false;
      // A history that became unreplayable (pruned meanwhile) is listed instead.
      if (error instanceof ApiError && error.status === 409) {
        this.set({ jumping: false, view: 'list', gap: true, list: [] });
        void this.pump();
        return;
      }
      this.set({ jumping: false, error });
    }
  }

  /**
   * Reads pages from the cursor. `once` reads a single page (a jump's first look); otherwise
   * it keeps reading while there is more to hold, then schedules the next poll.
   */
  private async pump(once = false): Promise<void> {
    if (this.disposed) return;
    if (this.busy) {
      this.again = true;
      return;
    }
    this.busy = true;
    const gen = this.generation;
    try {
      for (;;) {
        this.again = false;
        const before = this.state;
        const cursor = before.view === 'list' ? (before.meta?.nextAfterSeq ?? 0) : before.timeline.afterSeq;
        const page = await this.deps.fetchPage(cursor, this.abort.signal);
        if (this.stale(gen)) return;
        const more = this.take(page);
        if (once) break;
        if (!more && !this.wokenMeanwhile()) break;
      }
    } catch (error) {
      if (this.stale(gen)) return;
      this.set({ error, view: this.state.meta ? this.state.view : 'error' });
    } finally {
      if (!this.stale(gen)) this.busy = false;
    }
    if (!this.stale(gen) && !this.state.error && this.state.view !== 'unrecorded' && !(this.state.meta?.complete ?? false)) {
      this.schedulePoll();
    }
  }

  /** Takes one page in. Returns whether another page should be read at once. */
  private take(page: HistoryPage): boolean {
    const meta = metaOf(page);
    const s = this.state;
    if (!page.recorded) {
      this.set({ meta, view: 'unrecorded' });
      return false;
    }
    // Listing only: the prefix is gone, or a gap ended the replay earlier.
    if (s.view === 'list' || (s.view === 'loading' && !page.replayable && page.lastSeq >= 1)) {
      const list = s.view === 'list' ? [...s.list, ...page.entries.filter((e) => e.seq > (s.meta?.nextAfterSeq ?? 0))] : page.entries;
      const kept = list.length > this.max ? list.slice(list.length - this.max) : list;
      // A list's cursor is the page's own nextAfterSeq; meta carries it.
      this.set({ meta, view: 'list', list: kept });
      return page.hasMore;
    }
    if (page.gap) {
      // Retention deleted entries the cursor had not passed: never fold across it.
      this.set({ meta, view: 'list', gap: s.view === 'replay' || s.timeline.entryCount > 0, list: page.entries });
      return page.hasMore;
    }
    let windowed = s.windowed;
    if (s.view === 'loading' && page.lastSeq > this.max) {
      // Too long to hold: open at the position asked for (or the last) by snapshot.
      const target = this.deps.initial ?? page.lastTx;
      this.set({ meta, view: 'replay', windowed: true });
      void Promise.resolve().then(() => this.jump(Math.min(Math.max(1, target), page.lastTx)));
      return false;
    }
    let timeline = ingest(s.timeline, page.entries, page.nextAfterSeq);
    if (timeline.entryCount > this.max * 1.25) timeline = trim(timeline, s.folder, this.max, Math.max(1, this.focus));
    const folder = timeline.base === s.folder.base ? s.folder : createFolder(timeline.base, this.deps.ctx);
    if (!windowed && timeline.entryCount >= this.max && page.hasMore) windowed = true;
    // Initial load of a short history: stay "loading" until everything is in.
    const loading = s.view === 'loading' && page.hasMore && !windowed;
    this.set({ meta, timeline, folder, windowed, view: loading ? 'loading' : 'replay' });
    if (!page.hasMore) return false;
    if (!windowed) return true;
    return lastTx(timeline) - this.focus < NEAR_END;
  }
}
