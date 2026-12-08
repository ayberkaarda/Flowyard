import { createContext, useContext } from 'react';
import type { StreamStatus } from './connection';

export const StreamStatusContext = createContext<StreamStatus>({ kind: 'connecting' });

export function useStreamStatus(): StreamStatus {
  return useContext(StreamStatusContext);
}
