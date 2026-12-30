// What the console shows for a failed request. The server answers an error with a key (`error.permission.denied`);
// a caller that knows better words for its own keys looks those up first, and every caller falls back to
// apiErrorText, so a common key never reaches the screen as it is.
import { createIntl, createIntlCache, defineMessages, type IntlShape } from 'react-intl';
import { SOURCE_LOCALE, type Catalog } from '../i18n/locales';
import { REFUSED, UNREACHABLE, UNREADABLE } from './client';

const common = defineMessages({
  'error.agent.support.busy': {
    id: 'api.error.supportBusy', defaultMessage: 'A session is already pending or support is at capacity. Try again shortly.',
  },
  'error.agent.support.invalid': {
    id: 'api.error.supportInvalid', defaultMessage: 'The support request was invalid. Start a new session.',
  },
  'error.agent.support.unavailable': {
    id: 'api.error.supportUnavailable', defaultMessage: 'Remote support is unavailable. Check device enrollment and the server’s relay settings.',
  },
  'error.agent.support.httpsRequired': {
    id: 'api.error.supportHttps', defaultMessage: 'Remote support requires HTTPS. Open the console over a secure connection.',
  },
  'error.agent.support.forbidden': {
    id: 'api.error.supportForbidden', defaultMessage: 'Your account cannot start support for this device.',
  },
  'error.internal.server': {
    id: 'api.error.internalServer',
    defaultMessage: 'The server couldn’t do this. Try again. If it keeps failing, the server log has the cause.',
  },
  'error.permission.denied': {
    id: 'api.error.permissionDenied',
    defaultMessage: 'You don’t have permission to do this.',
  },
  'error.notfound.object': {
    id: 'api.error.notFound',
    defaultMessage: 'The server no longer has this. It may have been deleted. Reload the page.',
  },
  'error.notfound.device': {
    id: 'api.error.deviceNotFound',
    defaultMessage: 'The server has no such device. It may have been deleted. Reload the page.',
  },
  // The agent endpoints' word for the same thing.
  'error.agent.device.unknown': {
    id: 'api.error.deviceNotFound',
    defaultMessage: 'The server has no such device. It may have been deleted. Reload the page.',
  },
  // Deleted meanwhile, or one the user's account may not use.
  'error.configuration.not.found': {
    id: 'api.error.configurationNotFound',
    defaultMessage:
      'The server has no such configuration, or your account can’t use it. It may have been deleted. Reload the page.',
  },
  'error.configuration.appPermissionConflict': {
    id: 'api.error.appPermissionConflict',
    defaultMessage: 'Installed versions of the same package grant and deny the same permission. Choose one rule for all versions in the configuration.',
  },
  'error.enrollment.default.codes': {
    id: 'api.error.defaultCodes',
    defaultMessage: 'Enrollment codes made with the server default still work. Clear it on Settings → Enrollment.',
  },
  'error.agent.command.invalid': {
    id: 'api.error.commandInvalid',
    defaultMessage: 'The command was incomplete, so it wasn’t queued. Reload the page and try again.',
  },
  'error.wifiRadioPolicy.invalid': {
    id: 'api.error.wifiRadioPolicyInvalid',
    defaultMessage: 'Choose a valid Wi-Fi radio mode.',
  },
  'error.telemetryPolicy.intervalInvalid': {
    id: 'api.error.telemetryIntervalInvalid',
    defaultMessage: 'Enter a whole number from 1 to 1440 minutes.',
  },
  'error.locationPolicy.intervalInvalid': {
    id: 'api.error.locationIntervalInvalid',
    defaultMessage: 'Enter a whole number from 0 to 1440 minutes.',
  },
  // The client's own reasons (api/client.ts).
  [UNREACHABLE]: { id: 'api.error.unreachable', defaultMessage: 'The server can’t be reached.' },
  [REFUSED]: { id: 'api.error.refused', defaultMessage: 'The server turned the request down.' },
  [UNREADABLE]: { id: 'api.error.unreadable', defaultMessage: 'The server’s answer couldn’t be read.' },
  // A server key this console has no words for.
  unknownKey: { id: 'api.error.unknownKey', defaultMessage: 'The server couldn’t do this.' },
});

/** A server error key ("error.configuration.not.found"), not a sentence. */
const SERVER_KEY = /^error(\.[\w-]+)+$/;

const cache = createIntlCache();
let intl: IntlShape = createIntl({ locale: SOURCE_LOCALE, defaultLocale: SOURCE_LOCALE }, cache);

/** Called by IntlRoot when the console's locale is set, so this text is in the console's language. */
export function setErrorTextLocale(locale: string, messages?: Catalog): void {
  intl = createIntl({ locale, defaultLocale: SOURCE_LOCALE, messages }, cache);
}

/**
 * `text` as a sentence, for splicing an error, which may or may not be a sentence, into longer text. Text that ends in
 * . ! ? or …, also inside a closing quote or bracket, is left as it is. A trailing ; : or , becomes a full stop, any
 * other end gets one, and no text stays no text.
 */
export function asSentence(text: string): string {
  const t = text.trim().replace(/\s*[;:,]+$/, '');
  if (!t) return '';
  return /[.!?…]["'”’»)\]]*$/.test(t) ? t : `${t}.`;
}

/**
 * A failed request's message in words: a common key's sentence, a key this console doesn't know as a plain sentence,
 * the server's own sentence as it is; '' for anything not an Error. Callers that know their own keys look them up first.
 */
export function apiErrorText(e: unknown): string {
  const message = e instanceof Error ? e.message : '';
  if (Object.prototype.hasOwnProperty.call(common, message)) return intl.formatMessage(common[message as keyof typeof common]);
  return SERVER_KEY.test(message) ? intl.formatMessage(common.unknownKey) : message;
}
