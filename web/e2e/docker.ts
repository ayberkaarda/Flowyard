import { execFileSync } from 'node:child_process';

/**
 * A few docker commands for the failover spec. They run on the machine that runs the specs, against
 * the stack started with compose.ha.yml, and never touch anything but the API replicas.
 */
function docker(...args: string[]): string {
  return execFileSync('docker', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 60_000 }).trim();
}

/** The container of an API replica. The instance id is the container's host name (compose default). */
export function apiContainerOf(instanceId: string): string {
  const ids = docker('ps', '-q', '--filter', 'label=com.docker.compose.service=api').split(/\s+/).filter(Boolean);
  for (const id of ids) {
    if (docker('inspect', '-f', '{{.Config.Hostname}}', id) === instanceId) return id;
  }
  throw new Error(`No running API container has the host name ${instanceId} (found ${ids.length} API containers).`);
}

/** Kills a replica the way a crash would: SIGKILL, no shutdown hooks, sockets closed by the kernel. */
export function killContainer(id: string): void {
  docker('kill', id);
}

/** Brings a replica back (the restart policy may already have done so). */
export function startContainer(id: string): void {
  try {
    docker('start', id);
  } catch {
    // Already running, or being restarted by the policy: either way it comes back.
  }
}
