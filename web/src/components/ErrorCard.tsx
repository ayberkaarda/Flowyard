import { describeError } from '../api/errors';
import { StateDot } from './ui';

export function ErrorCard({ title, error, onRetry }: { title: string; error: unknown; onRetry?: () => void }) {
  return (
    <section className="card empty" role="alert">
      <StateDot state="dead" size={56} ring={0} glyph={22} />
      <h2 className="disp empty__title">{title}</h2>
      <p>{describeError(error)}</p>
      {onRetry && (
        <div>
          <button type="button" className="btn" onClick={onRetry}>
            Try again
          </button>
        </div>
      )}
    </section>
  );
}
