import { useEffect, useState } from 'react';
import { loadYamlSdk } from './text';

type YamlSdk = Awaited<ReturnType<typeof loadYamlSdk>>;

/** The SDK's YAML half once it is needed and loaded; null before. `failed` when the chunk could not be fetched. */
export function useYamlSdk(needed: boolean): { yaml: YamlSdk | null; failed: boolean } {
  const [yaml, setYaml] = useState<YamlSdk | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    if (!needed || yaml) return undefined;
    let live = true;
    loadYamlSdk().then(
      (sdk) => {
        if (live) setYaml(sdk);
      },
      () => {
        if (live) setFailed(true);
      },
    );
    return () => {
      live = false;
    };
  }, [needed, yaml]);
  return { yaml, failed };
}
