const W = 420;
const H = 270;
const R = 28;

/**
 * The rejected loop drawn as a small diagram: arrows in execution order, the edge that closes
 * the loop dashed in red. Nodes sit on an ellipse so any cycle length stays legible.
 */
export function CycleFigure({ keys }: { keys: string[] }) {
  const n = keys.length;
  const points = keys.map((_, i) => {
    const angle = (-150 + (360 / n) * i) * (Math.PI / 180);
    return { x: W / 2 + 130 * Math.cos(angle), y: 140 + 88 * Math.sin(angle) };
  });
  const segments = points.map((from, i) => {
    const to = points[(i + 1) % n] ?? from;
    const dx = to.x - from.x;
    const dy = to.y - from.y;
    const len = Math.hypot(dx, dy) || 1;
    const ux = dx / len;
    const uy = dy / len;
    return {
      x1: from.x + ux * (R + 6),
      y1: from.y + uy * (R + 6),
      x2: to.x - ux * (R + 10),
      y2: to.y - uy * (R + 10),
      closing: i === n - 1,
      mx: (from.x + to.x) / 2,
      my: (from.y + to.y) / 2,
    };
  });
  const closing = segments[n - 1];
  const description = `${keys.map((k, i) => `${k} runs before ${keys[(i + 1) % n] ?? k}`).join(', ')}, which closes a loop`;

  return (
    <div className="cycle-fig" role="img" aria-label={description} style={{ width: W, height: H, maxWidth: '100%' }}>
      <svg width={W} height={H} viewBox={`0 0 ${W} ${H}`} fill="none" aria-hidden="true">
        <defs>
          <marker id="cy-h" orient="auto" markerWidth="8" markerHeight="8" refX="5" refY="4">
            <path d="M0 0 L8 4 L0 8 Z" className="cy-head" />
          </marker>
          <marker id="cy-r" orient="auto" markerWidth="8" markerHeight="8" refX="5" refY="4">
            <path d="M0 0 L8 4 L0 8 Z" className="cy-close-head" />
          </marker>
        </defs>
        {segments.map((s, i) => (
          <path
            key={i}
            d={`M ${s.x1} ${s.y1} L ${s.x2} ${s.y2}`}
            className={s.closing ? 'cy-close' : 'cy-line'}
            strokeWidth={3}
            strokeDasharray={s.closing ? '7 6' : undefined}
            markerEnd={s.closing ? 'url(#cy-r)' : 'url(#cy-h)'}
          />
        ))}
      </svg>
      {keys.map((key, i) => {
        const p = points[i] ?? { x: 0, y: 0 };
        const wide = key.length > 2;
        return (
          <span
            key={key}
            className="cycle-node"
            title={key}
            style={{
              left: p.x,
              top: p.y,
              transform: 'translate(-50%, -50%)',
              width: wide ? 'auto' : 56,
              minWidth: 56,
              maxWidth: 150,
              padding: wide ? '0 14px' : 0,
              borderRadius: 999,
              fontSize: wide ? 14 : 22,
              whiteSpace: 'nowrap',
            }}
          >
            {key}
          </span>
        );
      })}
      {closing && (
        <span className="cycle-note" style={{ left: Math.max(12, closing.mx - 120), top: closing.my - 8 }}>
          closes the loop
        </span>
      )}
    </div>
  );
}
