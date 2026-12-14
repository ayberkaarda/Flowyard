import { lazy, Suspense } from 'react';
import { Navigate, Route, Routes } from 'react-router';
import { RequireAuth } from './auth/RequireAuth';
import { AppShell } from './components/AppShell';
import { DeadLettersPage } from './pages/DeadLettersPage';
import { InternalsPage } from './pages/InternalsPage';
import { NotFoundPage } from './pages/NotFoundPage';
import { RegisterWorkflowPage } from './pages/RegisterWorkflowPage';
import { RunsPage } from './pages/RunsPage';
import { SchedulingPage } from './pages/SchedulingPage';
import { SignInPage } from './pages/SignInPage';
import { TriggerDetailPage } from './pages/TriggerDetailPage';
import { TriggerFormPage } from './pages/TriggerFormPage';
import { TriggersPage } from './pages/TriggersPage';
import { WorkersPage } from './pages/WorkersPage';
import { WorkflowsPage } from './pages/WorkflowsPage';

// The graph (React Flow and dagre) is the heaviest part; load it with the run page only.
const RunDetailPage = lazy(() => import('./pages/RunDetailPage').then((m) => ({ default: m.RunDetailPage })));

export function App() {
  return (
    <Routes>
      <Route path="sign-in" element={<SignInPage />} />
      <Route
        element={
          <RequireAuth>
            <AppShell />
          </RequireAuth>
        }
      >
        <Route index element={<Navigate to="/runs" replace />} />
        <Route path="runs" element={<RunsPage />} />
        <Route
          path="runs/:runId"
          element={
            <Suspense fallback={null}>
              <RunDetailPage />
            </Suspense>
          }
        />
        <Route path="workflows" element={<WorkflowsPage />} />
        <Route path="workflows/new" element={<RegisterWorkflowPage />} />
        <Route path="workflows/:name" element={<WorkflowsPage />} />
        <Route path="triggers" element={<TriggersPage />} />
        <Route path="triggers/new" element={<TriggerFormPage />} />
        <Route path="triggers/:triggerId" element={<TriggerDetailPage />} />
        <Route path="triggers/:triggerId/edit" element={<TriggerFormPage />} />
        <Route path="scheduling" element={<SchedulingPage />} />
        <Route path="workers" element={<WorkersPage />} />
        <Route path="dead-letters" element={<DeadLettersPage />} />
        <Route path="internals" element={<InternalsPage />} />
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
