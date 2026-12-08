import type { ReactNode } from 'react';

interface EmptyStateProps {
  icon: ReactNode;
  title: string;
  children: ReactNode;
  /** The API call that would populate this view. */
  endpoint?: { method: 'GET' | 'POST'; path: string };
}

export function EmptyState({ icon, title, children, endpoint }: EmptyStateProps) {
  return (
    <div className="empty-state">
      <div className="empty-state__icon" aria-hidden="true">
        {icon}
      </div>
      <h2 className="empty-state__title">{title}</h2>
      <p className="empty-state__body">{children}</p>
      {endpoint && (
        <code className="empty-state__endpoint">
          <span className="empty-state__method">{endpoint.method}</span>
          {endpoint.path}
        </code>
      )}
    </div>
  );
}
