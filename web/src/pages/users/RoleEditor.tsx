import { useState } from 'react';
import { defineMessages, FormattedMessage } from 'react-intl';
import { managementError, saveRole, type Permission, type UserRole } from '../../api/users';
import { Button, Callout, Checkbox, Field, Input, Modal, SearchInput, Textarea } from '../../ui';

const resources = defineMessages({
  devices: { id: 'roles.group.devices', defaultMessage: 'Devices' },
  applications: { id: 'roles.group.apps', defaultMessage: 'Applications' },
  configurations: { id: 'roles.group.configs', defaultMessage: 'Configurations' },
  files: { id: 'roles.group.files', defaultMessage: 'Files' },
  settings: { id: 'roles.group.settings', defaultMessage: 'Administration' },
  other: { id: 'roles.group.other', defaultMessage: 'Other permissions' },
});

function resource(name: string): keyof typeof resources {
  if (/device|^agent_|^push_api$/.test(name)) return 'devices';
  if (/application/.test(name)) return 'applications';
  if (/config/.test(name)) return 'configurations';
  if (/files/.test(name)) return 'files';
  if (/^(settings|superadmin|get_updates)$/.test(name)) return 'settings';
  return 'other';
}

const normalize = (value: string) => value.toLowerCase().replace(/[_\s]+/g, ' ').trim();

export function RoleEditor({
  open = true,
  target,
  permissions,
  onClose,
  onSaved,
}: {
  /** False while it animates closed (the caller keeps it mounted). */
  open?: boolean;
  target: UserRole | 'new';
  permissions: Permission[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [draft, setDraft] = useState<UserRole>(
    target === 'new'
      ? { name: '', description: '', permissions: [] }
      : { ...target, permissions: target.permissions ?? [] },
  );
  const [q, setQ] = useState('');
  const [selectedOnly, setSelectedOnly] = useState(false);
  const selected = new Set(draft.permissions.map((p) => p.id));
  const query = normalize(q);
  const visible = permissions.filter((p) => (!selectedOnly || selected.has(p.id)) && normalize(p.name).includes(query));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const original = target === 'new' ? [] : target.permissions ?? [];
  const added = draft.permissions.filter((p) => !original.some((v) => v.id === p.id));
  const removed = original.filter((p) => !draft.permissions.some((v) => v.id === p.id));
  const submit = async () => {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await saveRole(draft);
      onSaved();
    } catch (e) {
      setError(managementError(e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      open={open}
      title={target === 'new' ? 'New role' : `Edit ${target.name}`}
      dismissOnBackdrop={false}
      description="Permission changes apply to every user with this role on their next server request."
      onClose={() => {
        if (!busy) onClose();
      }}
      footer={
        <>
          <Button size="lg" disabled={busy} onClick={onClose}>
            Cancel
          </Button>
          <Button
            size="lg" variant="primary" type="button" form="role-form" pending={busy} pendingLabel="Saving"
            onClick={(e) => {
              if (e.currentTarget.form?.reportValidity()) void submit();
            }}
          >
            Save role
          </Button>
        </>
      }
    >
      {error && (
        <Callout tone="alert" role="alert">
          {error}
        </Callout>
      )}
      <form
        id="role-form"
        className="v2-users-form"
        onSubmit={(e) => e.preventDefault()}
      >
        <fieldset disabled={busy} className="v2-users-fields">
          <Field label="Role name">
            <Input
              value={draft.name}
              required
              maxLength={50}
              onChange={(e) => setDraft({ ...draft, name: e.target.value })}
            />
          </Field>
          <Field label="Description">
            <Textarea
              value={draft.description ?? ''}
              maxLength={1000}
              onChange={(e) => setDraft({ ...draft, description: e.target.value })}
            />
          </Field>
          <fieldset className="v2-users-scope">
            <legend>Permissions ({draft.permissions.length} selected)</legend>
            <SearchInput value={q} onChange={setQ} placeholder="Filter permissions" aria-label="Filter permissions" />
            <Button type="button" size="sm" aria-pressed={selectedOnly}
              variant={selectedOnly ? 'primary' : 'secondary'} onClick={() => setSelectedOnly(!selectedOnly)}>
              <FormattedMessage id="roles.permissions.selected" defaultMessage="Selected only" />
            </Button>
            <div role="status">
              {added.length > 0 && (
                <p><FormattedMessage id="roles.permissions.added" defaultMessage="Will add {permissions}"
                  values={{ permissions: added.map((p) => p.name).join(', ') }} /></p>
              )}
              {removed.length > 0 && (
                <p><FormattedMessage id="roles.permissions.removed" defaultMessage="Will remove {permissions}"
                  values={{ permissions: removed.map((p) => p.name).join(', ') }} /></p>
              )}
            </div>
            <div className="v2-users-choices">
              {!visible.length && (
                <div role="status">
                  <FormattedMessage id="roles.permissions.empty" defaultMessage="No permissions match these filters." />{' '}
                  <Button type="button" size="sm" onClick={() => { setQ(''); setSelectedOnly(false); }}>
                    <FormattedMessage id="roles.permissions.reset" defaultMessage="Reset filters" />
                  </Button>
                </div>
              )}
              {Object.entries(resources).map(([key, message]) => {
                const group = visible.filter((p) => resource(p.name) === key);
                return group.length ? (
                  <fieldset key={key} className="v2-users-scope">
                    <legend><FormattedMessage {...message} /></legend>
                    {group.map((p) => (
                      <Checkbox
                        key={p.id}
                        className="v2-users-choice"
                        checked={selected.has(p.id)}
                        onChange={(e) =>
                          setDraft({
                            ...draft,
                            permissions: e.target.checked
                              ? [...draft.permissions, p]
                              : draft.permissions.filter((v) => v.id !== p.id),
                          })
                        }
                        label={
                          <span>
                            {p.name.replace(/_/g, ' ')} <span className="v2-users-choice__code">({p.name})</span>
                          </span>
                        }
                      />
                    ))}
                  </fieldset>
                ) : null;
              })}
            </div>
          </fieldset>
        </fieldset>
      </form>
    </Modal>
  );
}
