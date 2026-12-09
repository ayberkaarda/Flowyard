import { useContext, useEffect } from 'react';
import { UNSAFE_DataRouterContext, useBlocker } from 'react-router';

/**
 * Keeps the user on the page while a one-time secret is on its way or on screen: in-app links,
 * Back and Forward are refused (the router reverts them) and a full-page exit asks first.
 */
export function NavigationGuard({ active, onBlocked }: { active: boolean; onBlocked?: () => void }) {
  const dataRouter = useContext(UNSAFE_DataRouterContext);
  return (
    <>
      <UnloadGuard active={active} />
      {dataRouter && <RouterGuard active={active} onBlocked={onBlocked} />}
    </>
  );
}

function UnloadGuard({ active }: { active: boolean }) {
  useEffect(() => {
    if (!active) return undefined;
    const warn = (e: BeforeUnloadEvent) => {
      e.preventDefault();
    };
    window.addEventListener('beforeunload', warn);
    return () => {
      window.removeEventListener('beforeunload', warn);
    };
  }, [active]);
  return null;
}

function RouterGuard({ active, onBlocked }: { active: boolean; onBlocked?: () => void }) {
  const blocker = useBlocker(active);
  useEffect(() => {
    if (blocker.state !== 'blocked') return;
    blocker.reset();
    onBlocked?.();
  }, [blocker, onBlocked]);
  return null;
}
