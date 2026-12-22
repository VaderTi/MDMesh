import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { renderInConsole, ROLES, stubApi, usable } from '../test/console';
import { chooseOption } from '../test/select';
import { UserAppPolicyDialog } from './UserAppPolicy';

it('requires confirmation before resetting an absent app to the Owner removal rule', async () => {
  const path = '/rest/private/agent/v1/devices/A/android-users/0/app-policy';
  const rule = { packageName: 'org.example.notes', mode: 'unmanaged', profileMode: 'uninstall' };
  const fetch = stubApi((url, init) => {
    if (url === path) return {
      profileName: 'Dispatch',
      rules: [{ ...rule, mode: init?.method === 'PUT' ? 'inherit' : rule.mode }],
    };
    return [];
  });
  renderInConsole(<UserAppPolicyDialog number="A" serial={0} name="Owner" installed={[]} allowed owner close={vi.fn()} />,
    { user: ROLES.superAdmin });
  expect(await screen.findByText(/Dispatch/)).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'Edit rule' }));
  const editor = within(screen.getByRole('dialog', { name: rule.packageName }));
  await chooseOption(editor.getByRole('combobox', { name: 'User rule' }), 'Inherit from configuration');
  const save = editor.getByRole('button', { name: 'Save rule' });
  expect(usable(save)).toBe(false);
  fireEvent.click(editor.getByRole('checkbox', { name: /Allow deletion/ }));
  fireEvent.click(save);
  await waitFor(() => expect(screen.queryByRole('dialog', { name: rule.packageName })).toBeNull());
  const write = fetch.mock.calls.find(([, init]) => init?.method === 'PUT');
  expect(write?.[0]).toBe(path);
  expect(JSON.parse(String(write?.[1]?.body))).toEqual({
    confirmSerialNumber: 0, packageName: rule.packageName, mode: 'inherit', confirmRemoval: true,
  });
});

it('sets a library-only install rule for a secondary user with explicit shared update confirmation', async () => {
  const path = '/rest/private/agent/v1/devices/A/android-users/12/app-policy';
  const app = { id: 7, pkg: 'org.example.notes', name: 'Notes' };
  const fetch = stubApi((url, init) => {
    if (url === '/rest/private/applications/search') return [app];
    if (url === '/rest/private/applications/7/versions') {
      return [{ id: 25, applicationId: 7, versionCode: 44, version: '4.4', url: '/notes.apk' }];
    }
    if (url === path) return {
      profileName: 'Dispatch',
      rules: init?.method === 'PUT' ? [{ packageName: app.pkg, mode: 'install', profileMode: 'unmanaged' }] : [],
    };
    return [];
  });
  renderInConsole(<UserAppPolicyDialog number="A" serial={12} name="Work" installed={[]} allowed owner={false} close={vi.fn()} />,
    { user: ROLES.superAdmin });
  fireEvent.click(await screen.findByRole('button', { name: 'Edit rule' }));
  const editor = within(screen.getByRole('dialog', { name: 'Notes' }));
  chooseOption(editor.getByRole('combobox', { name: 'User rule' }), 'Install');
  await editor.findByRole('combobox', { name: 'Version' });
  const save = editor.getByRole('button', { name: 'Save rule' });
  expect(usable(save)).toBe(false);
  fireEvent.click(editor.getByRole('checkbox', { name: /Allow this APK/ }));
  fireEvent.click(save);
  await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Notes' })).toBeNull());
  const write = fetch.mock.calls.find(([, init]) => init?.method === 'PUT');
  expect(JSON.parse(String(write?.[1]?.body))).toEqual({
    confirmSerialNumber: 12, packageName: app.pkg, mode: 'install', applicationId: 7, versionId: 25,
    versionCode: 44, confirmSharedUpdate: true,
  });
});
