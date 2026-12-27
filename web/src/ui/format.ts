// Small display helpers. Render an em dash for absent values.

export const DASH = '—';

/** Repeated occurrences of the same device are fine. Expand two different IDs with the same abbreviation. */
export function compactDeviceNumbers(devices: ReadonlyArray<{ number: string }>): string[] {
  const short = devices.map(({ number }) => number.length > 16 ? `${number.slice(0, 4)}…${number.slice(-6)}` : number);
  const full = new Map<string, string>();
  const clashes = new Set<string>();
  devices.forEach(({ number }, i) => {
    if (full.has(short[i]) && full.get(short[i]) !== number) clashes.add(short[i]);
    full.set(short[i], number);
  });
  return short.map((label, i) => clashes.has(label) ? devices[i].number : label);
}

/** A position as "lat, lon", to about a metre. */
export const fmtCoords = (p: { lat: number; lon: number }) => `${p.lat.toFixed(5)}, ${p.lon.toFixed(5)}`;

export function fmtDateTime(ms?: number): string {
  if (!ms) return DASH;
  const d = new Date(ms);
  if (Number.isNaN(d.getTime())) return DASH;
  return d.toLocaleString(undefined, {
    year: 'numeric',
    month: 'short',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  });
}

export function orDash(v?: string | number | null): string {
  if (v === undefined || v === null || v === '') return DASH;
  return String(v);
}
