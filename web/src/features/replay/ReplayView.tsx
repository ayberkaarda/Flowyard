import { useCallback, useEffect, useMemo, useState, type KeyboardEvent } from 'react';
import type { RunDetail } from '../../api/types';
import { ErrorCard } from '../../components/ErrorCard';
import { StateChip } from '../../components/ui';
import { runStateMeta } from '../../domain/taskState';
import { DagView } from '../dag/DagView';
import { DEFAULT_SPEED, clampPosition, describeTx, keyAction, playDelayMs, positionText, type Speed } from './describe';
import { changedKeys, foldContextOf, graphAt, type Fold } from './fold';
import { HistoryList, NoHistory } from './HistoryList';
import type { LoaderState, ReplayLoader } from './loader';
import { Readout } from './Readout';
import { ReplayTaskPanel, type TaskChange } from './ReplayTaskPanel';
import { Scrubber } from './Scrubber';
import { isLocal, lastTx, nextChangeIn, prevChangeOf, txAt, type Timeline } from './timeline';
import { useReplayLoader } from './useReplay';
import './replay.css';

export interface ReplayViewProps {
  run: RunDetail;
  /** `?replay=<tx>`; null opens the last position (at live while the history is not complete). */
  requested: number | null;
  selectedKey: string | null;
  onSelect: (key: string | null) => void;
  /** The position shown, for the deep link; null while at live. */
  onPosition: (position: number | null) => void;
  expanded: ReadonlySet<string>;
  onToggleGroup: (fanOutKey: string) => void;
}

/** Replay mode of the run page: the loader's state decides between replay, a stored list and a notice. */
export function ReplayView(props: ReplayViewProps) {
  const { run, requested } = props;
  // The fold only needs which task feeds which fan-out; keep the context stable across live updates.
  const signature = JSON.stringify(run.fanOuts.map((f) => [f.key, f.from]));
  const ctx = useMemo(() => foldContextOf((JSON.parse(signature) as [string, string][]).map(([key, from]) => ({ key, from }))), [signature]);
  const { loader, state } = useReplayLoader(run.id, ctx, requested);

  // An error comes before the loading screen: a failed page of the first load must not hide it.
  if (loader && state?.error && state.view !== 'replay') {
    return <ErrorCard title="The run's history didn't load." error={state.error} onRetry={() => { loader.retry(); }} />;
  }
  if (!loader || !state || state.view === 'loading') {
    return (
      <section className="stage" aria-busy="true" data-testid="replay-loading">
        <p className="muted" style={{ margin: 0 }}>
          Reading the run's history…
        </p>
      </section>
    );
  }
  if (state.view === 'unrecorded') return <NoHistory />;
  if (state.view === 'list') return <HistoryList meta={state.meta} entries={state.list} gap={state.gap} />;
  return <ReplayPlayer {...props} loader={loader} state={state} />;
}

function taskChanges(timeline: Timeline, fold: Fold, key: string): TaskChange[] {
  const task = fold.tasks.get(key);
  const id = task?.taskId;
  const out: TaskChange[] = [];
  for (const tx of timeline.txs) {
    let created = false;
    let entry: TaskChange['entry'] = null;
    for (const e of tx.entries) {
      if (e.kind === 'RUN_CREATED' && e.data.tasks.some((t) => t.key === key)) created = true;
      if (e.kind === 'FAN_OUT_EXPANDED' && e.data.tasks.some((t) => t.key === key)) created = true;
      if (e.kind === 'TASK_STATE' && ((id && e.taskId === id) || e.taskKey === key)) entry = e;
    }
    if (created || entry) out.push({ tx: tx.tx, entry, created, ts: tx.ts });
  }
  return out;
}

function ReplayPlayer({
  run,
  requested,
  selectedKey,
  onSelect,
  onPosition,
  expanded,
  onToggleGroup,
  loader,
  state,
}: ReplayViewProps & { loader: ReplayLoader; state: LoaderState }) {
  const { timeline, folder, meta } = state;
  const last = state.lastPosition;
  const complete = meta?.complete ?? false;
  // null: at the end, following new changes while the history is not complete.
  const [pos, setPos] = useState<number | null>(() => (requested === null ? null : Math.max(1, requested)));
  const [playing, setPlaying] = useState(false);
  const [speed, setSpeed] = useState<Speed>(DEFAULT_SPEED);
  const position = pos === null ? last : clampPosition(pos, last);
  const atLive = pos === null && !complete;

  useEffect(() => {
    loader.ensure(position);
  }, [loader, position]);

  // The deep link follows the position (not while playing: the address bar would churn).
  useEffect(() => {
    if (!playing) onPosition(pos === null ? null : position);
  }, [onPosition, playing, pos, position]);

  // Play: one transaction at a time, waiting the ts gap scaled by the speed (at most 2 s).
  useEffect(() => {
    if (!playing || pos === null || position >= last) return undefined;
    const here = txAt(timeline, position);
    const next = txAt(timeline, position + 1);
    if (!next) {
      loader.ensure(position + 1);
      return undefined;
    }
    const timer = setTimeout(() => {
      const reached = position + 1 >= last;
      // The end: stop, or (history still growing) stay at live and follow new changes.
      setPos(reached && !complete ? null : position + 1);
      if (reached) setPlaying(false);
    }, playDelayMs(here?.ts, next.ts, speed));
    return () => {
      clearTimeout(timer);
    };
  }, [playing, pos, position, last, complete, timeline, speed, loader]);

  const local = isLocal(timeline, position);
  const fold = useMemo(() => (local ? folder.at(timeline, position) : null), [local, folder, timeline, position]);
  // While a jump waits for its snapshot, the last fold stays on screen.
  const [kept, setKept] = useState<Fold | null>(null);
  if (fold && fold !== kept) setKept(fold);
  const foldShown = fold ?? kept;
  const tx = txAt(timeline, position);
  const graph = useMemo(() => (foldShown ? graphAt(foldShown, run) : null), [foldShown, run]);
  const highlighted = useMemo(() => (tx && foldShown ? changedKeys(tx.entries, foldShown) : new Set<string>()), [tx, foldShown]);
  const story = tx ? describeTx(tx) : null;
  const selectedTask = selectedKey && foldShown ? foldShown.tasks.get(selectedKey) : undefined;
  const changes = useMemo(() => (selectedKey && foldShown ? taskChanges(timeline, foldShown, selectedKey) : []), [timeline, foldShown, selectedKey]);
  // The previous change of the selected task is its last change as of the position before:
  // exact even when that change lies before the window (the base fold carries it).
  const prevTx = useMemo(() => (selectedKey && local ? prevChangeOf(folder, timeline, selectedKey, position) : null), [selectedKey, local, position, folder, timeline]);
  const selectedId = selectedTask?.taskId ?? null;
  const nextLocal = useMemo(() => (selectedKey ? nextChangeIn(timeline, selectedKey, selectedId, position) : null), [timeline, selectedKey, selectedId, position]);
  const nextBeyond = nextLocal === null && !!selectedKey && lastTx(timeline) < last;

  const seek = useCallback(
    (p: number) => {
      setPlaying(false);
      setPos(clampPosition(p, last));
    },
    [last],
  );
  const toggle = () => {
    if (playing) {
      setPlaying(false);
      return;
    }
    if (atLive) {
      setPos(last);
      return;
    }
    if (position >= last && !complete) {
      setPos(null);
      return;
    }
    setPos(position >= last ? 1 : position);
    setPlaying(true);
  };
  const stepTask = (dir: -1 | 1) => {
    if (dir < 0) {
      if (prevTx !== null) seek(prevTx);
      return;
    }
    if (nextLocal !== null) {
      seek(nextLocal);
      return;
    }
    if (!nextBeyond || !selectedKey) return;
    // The next change lies beyond the window: read on until it shows up.
    const from = position;
    void loader.findForward((t) => nextChangeIn(t, selectedKey, selectedId, from)).then((tx) => {
      if (tx !== null) seek(tx);
    });
  };

  const onKeyDown = (e: KeyboardEvent<HTMLDivElement>) => {
    if (e.altKey || e.ctrlKey || e.metaKey) return;
    const target = e.target as HTMLElement;
    if (target.closest('input, textarea, select, [contenteditable="true"], .modal')) return;
    const action = keyAction(e.key);
    if (!action) return;
    // Space on a button presses that button; on the slider (or elsewhere) it plays.
    if (action === 'toggle' && target.tagName === 'BUTTON') return;
    e.preventDefault();
    switch (action) {
      case 'prev':
        seek(position - 1);
        break;
      case 'next':
        seek(position + 1);
        break;
      case 'first':
        seek(1);
        break;
      case 'last':
        seek(last);
        break;
      case 'toggle':
        toggle();
        break;
      case 'prevTask':
        stepTask(-1);
        break;
      case 'nextTask':
        stepTask(1);
        break;
    }
  };

  const runState = foldShown?.runState ?? null;
  const settling = !complete && meta?.caughtUp === false;

  return (
    <div className="rp-grid" onKeyDown={onKeyDown} data-testid="replay">
      <section className="stage rp-stage" aria-label="Task graph at this change">
        <div className="stage__head rp-stage__head">
          <div>
            <h2 className="disp" data-testid="replay-headline">
              {last < 1 ? 'Waiting for the first change' : (story?.headline ?? `Change ${String(position)}`)}
            </h2>
            <p>{last < 1 ? 'Changes appear here once their transactions have settled.' : story?.body || ' '}</p>
          </div>
          {runState && (
            <span data-testid="replay-run-state" data-state={runState}>
              <StateChip state={runStateMeta(runState).display} label={`${runStateMeta(runState).label} at this change`} />
            </span>
          )}
        </div>
        {graph && (
          <div className={state.jumping ? 'rp-graph is-jumping' : 'rp-graph'}>
            <DagView
              tasks={graph.tasks}
              edges={graph.edges}
              fanOuts={graph.fanOuts}
              expanded={expanded}
              onToggleGroup={onToggleGroup}
              selectedKey={selectedKey}
              onSelect={(key) => { onSelect(key === selectedKey ? null : key); }}
              now={Date.parse(foldShown?.ts ?? run.createdAt)}
              highlighted={highlighted}
            />
          </div>
        )}
        {last >= 1 && (
          <Scrubber
            position={position}
            last={last}
            timeline={timeline}
            playing={playing || atLive}
            speed={speed}
            atLive={atLive}
            complete={complete}
            truncated={meta?.truncatedAfterSeq !== null && meta?.truncatedAfterSeq !== undefined}
            settling={settling}
            valueText={positionText(position, last, tx)}
            onSeek={seek}
            onStep={(d) => { seek(position + d); }}
            onToggle={toggle}
            onSpeed={setSpeed}
            onGoLive={() => {
              setPlaying(false);
              setPos(null);
            }}
          />
        )}
        {state.error !== null && (
          <div className="banner banner--error" role="alert">
            The history stopped updating. <button type="button" className="linkbtn" onClick={() => { loader.retry(); }}>Try again</button>
          </div>
        )}
      </section>
      <aside className="rp-side">
        {last >= 1 && <Readout tx={tx} last={last} start={foldShown?.createdTs ?? run.createdAt} selectedKey={selectedKey} onSelect={(k) => { onSelect(k); }} />}
        {selectedTask ? (
          <ReplayTaskPanel
            run={run}
            task={selectedTask}
            position={position}
            ts={tx?.ts ?? foldShown?.ts ?? null}
            changes={changes}
            prevTx={prevTx}
            hasNext={nextLocal !== null || nextBeyond}
            onStep={stepTask}
            onJump={seek}
            onClose={() => { onSelect(null); }}
          />
        ) : (
          last >= 1 && (
            <p className="muted rp-small rp-hint">Pick a task on the graph to see it as of this change, its own changes and its log up to here.</p>
          )
        )}
      </aside>
    </div>
  );
}
