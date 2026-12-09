import { Link } from 'react-router';
import type { RunTrigger } from '../../api/types';
import { Icon } from '../../components/icons';
import { SOURCE_LABEL } from './labels';
import { browserZone, zoneDayTime } from './time';

/** The run header's "Started by nightly-etl · Schedule · for 9 Dec, 02:00". */
export function StartedBy({ trigger }: { trigger: RunTrigger }) {
  return (
    <div className="meta-row tg-started" data-testid="started-by">
      <Icon name={trigger.kind === 'WEBHOOK' ? 'hook' : 'clock'} size={14} strokeWidth={1.8} />
      <span>
        Started by <Link to={`/triggers/${trigger.id}`}>{trigger.name}</Link> · {SOURCE_LABEL[trigger.source]}
        {trigger.scheduledFor && <> · for {zoneDayTime(trigger.scheduledFor, browserZone())}</>}
      </span>
    </div>
  );
}
