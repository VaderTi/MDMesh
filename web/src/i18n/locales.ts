// Which language the console speaks. English is the source: its text is the `defaultMessage` beside each use in
// code, so it needs no catalog and renders synchronously. In dev, `npm run i18n:pseudo`
// compiles the en-XA pseudo-locale (accented and padded English) into ./pseudo/, and setting `mdmesh-locale` to
// `en-XA` in localStorage shows it: any text that stays plain English was never extracted.
import type { IntlConfig } from 'react-intl';

export const SOURCE_LOCALE = 'en';
export const LOCALE_KEY = 'mdmesh-locale';

export type Catalog = NonNullable<IntlConfig['messages']>;

/** Load both FormatJS sources only for Russian. API error formatting shares this fallback. */
async function russianCatalog(): Promise<Catalog> {
  const [en, ru] = await Promise.all([import('./locales/en.json'), import('./locales/ru.json')]);
  return Object.fromEntries(
    Object.entries({ ...en.default, ...ru.default }).map(([id, message]) => [id, message.defaultMessage]),
  );
}

const pseudo: Readonly<Record<string, () => Promise<Catalog>>> = import.meta.env.DEV
  ? Object.fromEntries(
      Object.entries(import.meta.glob<Catalog>('./pseudo/*.json', { import: 'default' })).map(([path, load]) => [
        path.slice('./pseudo/'.length, -'.json'.length),
        load,
      ]),
    )
  : {};

export const CATALOGS: Readonly<Record<string, () => Promise<Catalog>>> = { ru: russianCatalog, ...pseudo };

/**
 * The locale to show: the stored preference if it is available, else the first browser language available (exactly,
 * or by its language: en-GB → en), else English.
 */
export function resolveLocale(
  available: readonly string[],
  preference: string | null,
  browser: readonly string[],
): string {
  const find = (code: string) => available.find((a) => a.toLowerCase() === code.toLowerCase());
  if (preference && find(preference)) return find(preference) as string;
  for (const lang of browser) {
    const match = find(lang) ?? find(lang.split('-')[0]);
    if (match) return match;
  }
  return SOURCE_LOCALE;
}

export function storedLocale(): string | null {
  try {
    return localStorage.getItem(LOCALE_KEY);
  } catch {
    return null;
  }
}
