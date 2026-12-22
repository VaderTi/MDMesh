import { useState } from 'react';
import { useIntl } from 'react-intl';
import { androidUserError } from '../api/androidUsers';
import { mayHaveBeenQueued, type CommandHistoryItem } from '../api/commands';
import { useToast } from '../ui';

/** A lost POST response can mean a command was queued. Refresh history and never offer an automatic retry. */
export function useUserChange(number: string, close: () => void, saved: (command?: CommandHistoryItem) => void) {
  const intl = useIntl();
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const submit = async (send: () => Promise<CommandHistoryItem | void>, alias = false) => {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      const command = await send();
      toast.push('ok', alias
        ? intl.formatMessage({ id: 'device.users.renamed', defaultMessage: 'User alias saved' })
        : intl.formatMessage({ id: 'device.users.queued', defaultMessage: 'User command queued' }), number);
      saved(command || undefined);
      close();
    } catch (e) {
      if (!alias && mayHaveBeenQueued(e)) {
        toast.push('warn', intl.formatMessage({ id: 'device.users.uncertain', defaultMessage: 'Check Activity before retrying. The command may have been queued.' }), number);
        saved();
        close();
      } else {
        setError(androidUserError(intl, e));
      }
    } finally {
      setBusy(false);
    }
  };
  return { busy, error, submit, clearError: () => setError('') };
}
