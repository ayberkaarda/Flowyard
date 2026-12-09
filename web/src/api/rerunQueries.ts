import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { fetchRerunPreview, postRerun, type RerunRequest } from './history';
import { keys } from './queries';

export const rerunKeys = {
  preview: (runId: string, fromTask: string, opened: string) => ['rerun-preview', runId, fromTask, opened] as const,
};

/** The plan for a re-run, read once per opening of the dialog (`opened` tells openings apart). */
export function useRerunPreview(runId: string, fromTask: string, opened: string) {
  return useQuery({
    queryKey: rerunKeys.preview(runId, fromTask, opened),
    queryFn: ({ signal }) => fetchRerunPreview(runId, fromTask, signal),
    staleTime: Infinity,
    gcTime: 0,
    retry: false,
  });
}

/** POST /runs/{id}/rerun with the dialog's one Idempotency-Key. */
export function useRerun(runId: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (input: { request: RerunRequest; idempotencyKey: string }) => postRerun(runId, input.request, input.idempotencyKey),
    onSuccess: (result) => {
      if (result.run.id) client.setQueryData(keys.run(result.run.id), result.run);
      void client.invalidateQueries({ queryKey: keys.run(runId) });
      void client.invalidateQueries({ queryKey: keys.runsAll });
    },
  });
}
