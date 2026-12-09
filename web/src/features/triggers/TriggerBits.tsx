import { Link } from 'react-router';
import type { Firing, FiringOutcome, Trigger } from '../../api/triggers';
import { Icon } from '../../components/icons';
import { StateChip } from '../../components/ui';
import type { DisplayState } from '../../domain/taskState';
import { shortId } from '../../domain/format';
import { cronInWords } from './cronWords';
import { SOURCE_LABEL, missedText } from './labels';
import { localNote, needsSeconds, relative, sameWallTime, zoneCity, zoneDayTime } from './time';

const OUTCOME: Record<FiringOutcome, { state: DisplayState; label: string }> = {
  STARTED: { state: 'succeeded', label: 'Started' },
  SKIPPED: { state: 'pending', label: 'Skipped' },
  FAILED: { state: 'dead', label: 'Failed' },
};

export function OutcomeChip({ outcome, small = false }: { outcome: FiringOutcome; small?: boolean }) {
  const meta = OUTCOME[outcome];
  return <StateChip state={meta.state} label={meta.label} small={small} />;
}

export function KindTag({ kind }: { kind: Trigger['kind'] }) {
  return (
    <span className="tg-kind">
      <Icon name={kind === 'CRON' ? 'clock' : 'hook'} size={13} strokeWidth={1.8} />
      {kind === 'CRON' ? 'Cron' : 'Webhook'}
    </span>
  );
}

/** The schedule in words with its expression and zone, or the webhook's line. */
export function WhenCell({ trigger }: { trigger: Trigger }) {
  if (trigger.cron) {
    const words = cronInWords(trigger.cron.normalized) ?? cronInWords(trigger.cron.expression);
    return (
      <div className="tg-two">
        <span className="tg-when">
          <KindTag kind="CRON" />
          <b>{words ?? 'Custom schedule'}</b>
        </span>
        <span className="sub">
          <span className="mono">{trigger.cron.expression}</span> · {trigger.cron.timezone}
        </span>
      </div>
    );
  }
  const hook = trigger.webhook;
  return (
    <div className="tg-two">
      <span className="tg-when">
        <KindTag kind="WEBHOOK" />
        <b>On a signed request</b>
      </span>
      {hook && !hook.available ? (
        <span className="tg-warn">
          <Icon name="warning" size={13} strokeWidth={1.8} />
          Unavailable: webhooks are off here
        </span>
      ) : hook && !hook.secretReadable ? (
        <span className="tg-warn">
          <Icon name="warning" size={13} strokeWidth={1.8} />
          Secret unreadable: rotate it
        </span>
      ) : (
        <span className="sub">{hook ? `${hook.rateLimitPerMinute} per minute at most` : 'Webhook'}</span>
      )}
    </div>
  );
}

/** Next fire time: relative, then absolute in the trigger's zone and the browser's. */
export function NextFire({ trigger, now, zone }: { trigger: Trigger; now: number; zone: string }) {
  if (!trigger.cron) {
    return (
      <div className="tg-two">
        <span className="tg-rel muted">On request</span>
        <span className="sub">no schedule</span>
      </div>
    );
  }
  if (!trigger.enabled) {
    return (
      <div className="tg-two">
        <span className="tg-rel tg-paused-text">Paused</span>
        <span className="sub">resuming picks the next time from then</span>
      </div>
    );
  }
  const at = trigger.cron.nextFireAt;
  if (!at) {
    return (
      <div className="tg-two">
        <span className="tg-rel muted">Never again</span>
        <span className="sub">the expression has no future time</span>
      </div>
    );
  }
  const tz = trigger.cron.timezone;
  const seconds = needsSeconds([at], trigger.cron.normalized);
  return (
    <div className="tg-two">
      <span className="tg-rel" data-testid="next-fire">
        {relative(at, now)}
      </span>
      <span className="sub">
        {sameWallTime(at, tz, zone) ? (
          <>{zoneDayTime(at, tz, seconds)}, your zone too</>
        ) : (
          <>
            {zoneDayTime(at, tz, seconds)} {zoneCity(tz)} · {localNote(at, tz, zone, seconds)}
          </>
        )}
      </span>
    </div>
  );
}

export function RunLink({ runId }: { runId: string }) {
  return (
    <Link to={`/runs/${runId}`} aria-label={`Open run ${shortId(runId)}`}>
      Run {shortId(runId)}
    </Link>
  );
}

export function LastFiring({ firing, zone }: { firing: Firing | null; zone: string }) {
  if (!firing) return <span className="sub">Not fired yet</span>;
  const when = firing.scheduledFor ?? firing.firedAt;
  const missed = missedText(firing);
  return (
    <div className="tg-two">
      <span className="tg-when">
        <OutcomeChip outcome={firing.outcome} small />
        {firing.runId && <RunLink runId={firing.runId} />}
      </span>
      <span className="sub" title={firing.reason ?? undefined}>
        {[SOURCE_LABEL[firing.source], firing.reason, missed, zoneDayTime(when, zone)].filter(Boolean).join(' · ')}
      </span>
    </div>
  );
}

/** The on/off switch of a trigger; a click pauses or resumes it. */
export function EnabledSwitch({
  trigger,
  pending,
  onChange,
}: {
  trigger: Trigger;
  pending: boolean;
  onChange: (enabled: boolean) => void;
}) {
  return (
    <span className="tg-swrow">
      <button
        type="button"
        role="switch"
        className="tg-switch"
        aria-checked={trigger.enabled}
        aria-label={`${trigger.name} enabled`}
        disabled={pending}
        onClick={(e) => {
          e.stopPropagation();
          onChange(!trigger.enabled);
        }}
      />
      <span className={trigger.enabled ? undefined : 'tg-paused-text'}>{trigger.enabled ? 'On' : 'Paused'}</span>
    </span>
  );
}
