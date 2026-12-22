import { useEffect, useState } from 'react';
import { getConfiguration } from './configurations';

/** Configuration-only fallback for views that do not have a device location-policy response. */
export function useDoNotTrack(configurationId?: number | null): boolean | null {
  const [value, setValue] = useState<boolean | null>(null);
  useEffect(() => {
    setValue(null);
    if (configurationId == null) return;
    let active = true;
    getConfiguration(configurationId)
      .then((cfg) => { if (active) setValue((cfg.requestUpdates ?? 'DONOTTRACK') === 'DONOTTRACK'); })
      .catch(() => undefined);
    return () => { active = false; };
  }, [configurationId]);
  return value;
}
