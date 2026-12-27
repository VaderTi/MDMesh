// The configuration editor's assigned apps with search, the On devices filter and sort: what they show, and that the
// edits made through them, the changed count, Discard and the save are the same as without them. Rendered through the
// real routes against a stubbed API.
import { cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { chooseOption, selectValue } from '../../test/select';
import { applyCssAt } from '../../test/cssAt';
import { describe, expect, it, vi } from 'vitest';
import type { ConfigApp } from '../../api/configurations';
import type { Application } from '../../api/applications';
import { AppRoutes } from '../../App';
import { renderInConsole, settled } from '../../test/console';
import { APP_CONTROLS_THRESHOLD } from './AssignedApps';


/** [id, name, pkg, action] — 6 Install, 2 Do not install, 2 Remove; stored in this (unsorted) order. */
const TEN: Array<[number, string, string, number]> = [
  [1, 'Chrome', 'com.android.chrome', 1],
  [2, 'Zebra DataWedge', 'com.symbol.datawedge', 1],
  [3, 'Field Ops', 'com.acme.fieldops', 1],
  [4, 'Microsoft Teams', 'com.microsoft.teams', 0],
  [5, 'Signage Player', 'com.acme.signage', 1],
  [6, 'Barcode Reader', 'org.scan.barcode', 2],
  [7, 'Maps', 'com.google.android.apps.maps', 1],
  [8, 'Camera', 'com.acme.camera', 0],
  [9, 'Notes', 'com.acme.notes', 1],
  [10, 'Wallet', 'com.acme.wallet', 2],
];

const assigned = (list = TEN): ConfigApp[] =>
  list.map(([id, name, pkg, action]) => ({ id, name, pkg, version: '1.0', action, showIcon: true, usedVersionId: 100 + id, remove: false }));

const agenda = { id: 11, name: 'Agenda', pkg: 'com.acme.agenda', version: '2.0', type: 'app', latestVersion: 111 };
/** Configuration 7 with `apps` assigned, and one more app in the library (Agenda) to add by default. */
function open(apps = assigned(), configuration: Record<string, unknown> = {}, deviceCount = 0, library: Application[] = [agenda], unsupported = 0) {
  const puts: Record<string, unknown>[] = [];
  const answer = (path: string, init?: RequestInit): unknown => {
    const p = new URL(path, 'http://console').pathname.replace('/rest', '');
    if (p === '/private/configurations' && init?.method === 'PUT') {
      const body = JSON.parse(String(init.body)) as Record<string, unknown>;
      puts.push(body);
      return body;
    }
    if (p === '/private/configurations/7') return { id: 7, name: 'Warehouse', kioskMode: false, extensions: {}, ...configuration };
    if (p === '/private/configurations/applications/7') return apps.map((a) => ({ ...a, selected: true }));
    if (p.startsWith('/private/applications/search')) {
      return library;
    }
    if (p === '/private/agent/v1/configurations/syncSummary') {
      return [{ configurationId: 7, total: deviceCount, inSync: deviceCount - unsupported, outOfSync: 0, unsupported, neverSeen: 0 }];
    }
    return null;
  };
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const out = answer(String(input), init);
      return new Response(JSON.stringify({ status: 'OK', message: null, data: out ?? null }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    }),
  );
  renderInConsole(<AppRoutes />, { path: '/configurations/7' });
  return { puts };
}

const table = () => document.querySelector<HTMLTableElement>('.v2-cfged-apps table')!;
/** The app names in the table, in order. */
const names = () => [...table().querySelectorAll('.v2-cfged-app__name')].map((n) => n.firstChild?.textContent);
const search = () => screen.getByRole<HTMLInputElement>('searchbox', { name: 'Search assigned apps' });
const filter = () => screen.getByRole('radiogroup', { name: 'On devices' });
const pick = (name: RegExp) => fireEvent.click(within(filter()).getByRole('radio', { name }));
const sortBy = (label: string) => chooseOption(screen.getByRole('combobox', { name: 'Sort' }), label);
const actionOf = (name: string) => screen.getByRole('combobox', { name: new RegExp(`^On devices, ${name}( · |$)`) });
const saveBar = () => screen.queryByRole('region', { name: 'Unsaved changes' });
const live = () => document.querySelector('.v2-cfged-appsbar [aria-live="polite"]')!;
const loaded = () => screen.findByRole('combobox', { name: /^On devices, Chrome( · |$)/ });

async function addAgenda() {
  fireEvent.click(screen.getByRole('button', { name: 'Add apps' }));
  const dialog = await screen.findByRole('dialog', { name: 'Add apps' });
  fireEvent.click(await within(dialog).findByRole('checkbox', { name: /Agenda/ }));
  fireEvent.click(within(dialog).getByRole('button', { name: 'Add 1' }));
}

async function save(confirm = true) {
  const button = within(saveBar()!).getByRole<HTMLButtonElement>('button', { name: 'Save and apply' });
  await waitFor(() => expect(button.disabled).toBe(false));
  fireEvent.click(button);
  const review = screen.queryByRole('dialog', { name: 'Review configuration changes' });
  if (confirm && review) {
    const apply = within(review).getByRole<HTMLButtonElement>('button', { name: 'Save and apply' });
    await waitFor(() => expect(apply.disabled).toBe(false));
    fireEvent.click(apply);
  }
}

describe('assigned apps: dependent settings and package rules', () => {
  const camera = 'android.permission.CAMERA';
  const deny = { applicationId: 1, permission: camera, state: 'deny' };
  const chrome = { ...assigned()[0], requestedPermissions: camera };
  const kiosk = { kioskMode: true, mainAppId: 101, managedAppPermissions: [deny] };
  const main = () => screen.getByRole('combobox', { name: 'Main app' });
  const cameraField = () => screen.getByRole('combobox', { name: /^Camera( · |$)/ });
  const saveButton = () => within(saveBar()!).getByRole<HTMLButtonElement>('button', { name: 'Save and apply' });
  const review = () => screen.findByRole('dialog', { name: 'Review configuration changes' });

  it('shows the changed permission, distinguishes assigned and supported devices, and returns to a filtered-out field', async () => {
    const apps = assigned();
    apps[0] = chrome;
    const { puts } = open(apps, kiosk, 6, [agenda], 2);
    await loaded();
    const details = screen.getByText('Permissions · 1 available');
    fireEvent.click(details);
    chooseOption(cameraField(), 'Grant');
    fireEvent.click(details);
    fireEvent.change(search(), { target: { value: 'zebra' } });
    expect(document.querySelector('a[href="#apps"]')?.textContent).toContain('1 changed');
    await save(false);
    const dialog = await review();
    expect(dialog.textContent).toContain('6 devices use this configuration');
    expect(dialog.textContent).toContain('Configuration sync · 4 supported, 2 unsupported');
    expect(dialog.textContent).toContain('Deny → Grant');
    expect(dialog.textContent).not.toContain('Turning off kiosk');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Edit Chrome · 1.0 · com.android.chrome · Camera' }));
    await waitFor(() => expect(document.activeElement).toBe(cameraField()));
    expect(cameraField().closest('details')?.open).toBe(true);
    expect(puts).toHaveLength(0);
  });

  it('keeps secrets out of the review and returns to the edited PIN without saving', async () => {
    const { puts } = open([chrome], {
      ...kiosk, password: '817234', wifiSSID: 'WarehouseNet', wifiPassword: 'old-wifi-secret', wifiSecurityType: 'WPA',
    });
    await loaded();
    const pin = screen.getByDisplayValue('817234');
    fireEvent.change(pin, { target: { value: '785641' } });
    fireEvent.change(screen.getByLabelText('Setup Wi-Fi password'), { target: { value: 'new-wifi-secret' } });
    fireEvent.change(screen.getByRole('textbox', { name: 'Extra QR parameters' }), {
      target: { value: '{"android.app.extra.PROVISIONING_LOCALE":"fr_FR"}' },
    });
    fireEvent.click(screen.getByRole('checkbox', { name: 'Show in kiosk, Chrome' }));
    await save(false);
    const dialog = await review();
    expect(dialog.innerHTML).not.toMatch(/817234|785641|wifi-secret|fr_FR|PROVISIONING_LOCALE/);
    expect(within(dialog).getAllByText('Value changed')).toHaveLength(3);
    expect(dialog.textContent).toContain('On → Off');
    expect(dialog.textContent).not.toContain('Turning off kiosk');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Edit Kiosk exit PIN' }));
    await waitFor(() => expect(document.activeElement).toBe(pin));
    expect(puts).toHaveLength(0);
  });

  it('adds a version and a deny rule in one save, then reopens both', async () => {
    const { puts } = open([chrome], {}, 0, [{ ...agenda, requestedPermissions: camera }]);
    await loaded();
    await addAgenda();
    const row = within(actionOf('Agenda').closest('tr')!);
    fireEvent.click(row.getByText('Permissions · 1 available'));
    chooseOption(row.getByRole('combobox', { name: 'Camera' }), 'Deny');
    expect(puts).toHaveLength(0);
    await save();
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]).toMatchObject({
      managedAppPermissions: [{ ...deny, applicationId: agenda.id }],
      applications: [{ id: 1 }, { id: agenda.id, usedVersionId: 111, requestedPermissions: camera }],
    });
    cleanup();
    open(puts[0].applications as ConfigApp[], { managedAppPermissions: puts[0].managedAppPermissions });
    await loaded();
    const reopened = within(actionOf('Agenda').closest('tr')!);
    fireEvent.click(reopened.getByText('Permissions · 1 available'));
    expect(selectValue(reopened.getByRole('combobox', { name: 'Camera' }))).toBe('deny');
  });

  it('distinguishes an empty or unmanageable manifest from missing inventory', async () => {
    open([{ ...chrome, requestedPermissions: '' }, { ...assigned()[1], requestedPermissions: 'android.permission.INTERNET' }, assigned()[2]]);
    await loaded();
    expect(screen.getAllByText(/requests no permissions that MDMesh can manage/)).toHaveLength(2);
    expect(screen.getByText(/Permission details unavailable/).closest('tr')).toBe(actionOf('Field Ops').closest('tr'));
  });

  it('distinguishes 14 versions and sends the selected assignment ID and version', async () => {
    const versions = Array.from({ length: 14 }, (_, i) => ({
      ...chrome, id: i + 1, version: `1.${i}`, usedVersionId: 101 + i,
    }));
    const { puts } = open(versions, { kioskMode: true });
    const actions = await screen.findAllByRole('combobox', { name: /^On devices, Chrome · / });
    for (const [role, prefix] of [['combobox', 'On devices,'], ['button', 'Remove row ·'], ['checkbox', 'Show in kiosk,']]) {
      const controls = screen.getAllByRole(role, { name: new RegExp(`^${prefix} Chrome · 1\\.\\d+ · com.android.chrome`) });
      expect(new Set(controls.map((c) => c.getAttribute('aria-label'))).size).toBe(14);
    }
    chooseOption(actions[8], 'Do not install');
    await save();
    await waitFor(() => expect(puts).toHaveLength(1));
    expect((puts[0].applications as ConfigApp[]).filter((app) => app.action === 0)).toEqual([
      expect.objectContaining({ id: 9, usedVersionId: 109 }),
    ]);
  });

  it('keeps the selected package and version visible in the picker and in the main app list', async () => {
    const releases = [agenda, { ...agenda, id: 12, latestVersion: 112, version: '2.1' }];
    const { puts } = open([chrome], { kioskMode: true }, 0, releases);
    await loaded();
    fireEvent.click(screen.getByRole('button', { name: 'Add apps' }));
    const picker = within(await screen.findByRole('dialog', { name: 'Add apps' }));
    for (const app of releases) {
      fireEvent.click(picker.getByRole('checkbox', { name: `Agenda · ${app.version} · com.acme.agenda` }));
    }
    expect(picker.getByText('Selected versions').parentElement?.textContent).toContain('Agenda · 2.1 · com.acme.agenda');
    fireEvent.click(picker.getByRole('button', { name: 'Add 2' }));
    chooseOption(main(), 'Agenda · 2.1 · com.acme.agenda');
    await save(false);
    const dialog = await review();
    expect(dialog.textContent).toContain('— → Agenda · 2.1 · com.acme.agenda');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save and apply' }));
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]).toMatchObject({ mainAppId: 112, applications: [
      { id: 1 }, { id: 11, usedVersionId: 111 }, { id: 12, usedVersionId: 112 },
    ] });
  });

  it('waits for updated assignments before confirming uninstall', async () => {
    const { puts } = open([chrome]);
    await loaded();
    const fetch = vi.mocked(globalThis.fetch);
    const base = fetch.getMockImplementation()!;
    let reply!: (response: Response) => void;
    const pending = new Promise<Response>((resolve) => { reply = resolve; });
    fetch.mockImplementation((url, init) => String(url).endsWith('/syncSummary') ? pending : base(url, init));
    chooseOption(actionOf('Chrome'), 'Uninstall');
    await save(false);
    const dialog = within(await review());
    const apply = dialog.getByRole<HTMLButtonElement>('button', { name: 'Save and apply' });
    expect(apply.disabled).toBe(true);
    expect(puts).toHaveLength(0);
    reply(Response.json({ status: 'OK', data: [{ configurationId: 7, total: 3, unsupported: 1 }] }));
    await dialog.findByText(/Assigned devices visible to you · 3/);
    expect(apply.disabled).toBe(false);
    await settled();
  });

  it('keeps removing a row separate from skip, legacy removal and uninstall', async () => {
    const { puts } = open(assigned(TEN.slice(0, 4)));
    await loaded();
    fireEvent.click(screen.getByRole('button', { name: 'Remove row · Chrome' }));
    chooseOption(actionOf('Zebra DataWedge'), 'Do not install');
    chooseOption(actionOf('Field Ops'), 'Remove (legacy)');
    chooseOption(actionOf('Microsoft Teams'), 'Uninstall');
    expect(screen.getByText(/A legacy launcher receives a removal request/)).toBeTruthy();
    expect(screen.getByText(/even after reinstallation/)).toBeTruthy();
    await save();
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0].applications).toMatchObject([
      { id: 2, action: 0, remove: false }, { id: 3, action: 2, remove: true }, { id: 4, action: 4, remove: false },
    ]);
  });

  it('restores app rules and the main app after undoing an action or visibility change', async () => {
    const { puts } = open([chrome], kiosk);
    await loaded();
    chooseOption(actionOf('Chrome'), 'Do not install');
    expect(selectValue(main())).toBe('');
    chooseOption(actionOf('Chrome'), 'Install');
    fireEvent.click(screen.getByText('Permissions · 1 available'));
    expect(selectValue(cameraField())).toBe('deny');
    expect(selectValue(main())).toBe('101');
    await waitFor(() => expect(saveBar()).toBeNull());
    const show = screen.getByRole('checkbox', { name: 'Show in kiosk, Chrome' });
    fireEvent.click(show);
    expect(selectValue(main())).toBe('');
    expect(selectValue(cameraField())).toBe('deny');
    fireEvent.click(show);
    expect(selectValue(main())).toBe('101');
    await waitFor(() => expect(saveBar()).toBeNull());
    expect(puts).toHaveLength(0);
  });

  it('ignores inactive rules on undo but lists them before a real save, even for a rename', async () => {
    const hidden = { ...assigned()[1], action: 0 };
    const { puts } = open([chrome, hidden], {
      managedAppPermissions: [deny, { ...deny, applicationId: 2 }, { ...deny, applicationId: agenda.id }],
    });
    await loaded();
    expect(saveBar()).toBeNull();
    chooseOption(actionOf('Chrome'), 'Do not install');
    chooseOption(actionOf('Chrome'), 'Install');
    await waitFor(() => expect(saveBar()).toBeNull());
    fireEvent.change(screen.getByDisplayValue('Warehouse'), { target: { value: 'Storage' } });
    await save(false);
    const dialog = await review();
    expect(dialog.textContent).toContain('Saving will remove the following inactive permission rules');
    expect(dialog.textContent).toContain('Zebra DataWedge · 1.0 · com.symbol.datawedge · Camera · Deny');
    expect(dialog.textContent).toContain('Agenda · 2.0 · com.acme.agenda · Camera · Deny');
    expect(within(dialog).getByRole('list', { name: 'Changed settings' }).textContent).not.toContain('App permissions');
    expect(puts).toHaveLength(0);
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save and apply' }));
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]).toMatchObject({ name: 'Storage', managedAppPermissions: [deny] });
  });

  it('restores an inactive rule if the app is set back to Install before saving', async () => {
    const hidden = { ...assigned()[1], action: 0 };
    const dormant = { ...deny, applicationId: hidden.id };
    const { puts } = open([chrome, hidden], { managedAppPermissions: [dormant] });
    await loaded();
    chooseOption(actionOf('Zebra DataWedge'), 'Install');
    await save(false);
    const dialog = await review();
    expect(dialog.textContent).not.toContain('inactive permission rules');
    expect(dialog.textContent).toContain('Package rule after saving · Deny');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save and apply' }));
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0].managedAppPermissions).toEqual([dormant]);
  });

  it('keeps an edited permission and a replacement chosen while the old main app was unavailable', async () => {
    const { puts } = open([chrome, assigned()[1]], kiosk, 3,
      [{ id: 2, name: 'Zebra DataWedge', pkg: TEN[1][2], latestVersion: 102 }]);
    await loaded();
    fireEvent.click(screen.getByText('Permissions · 1 available'));
    chooseOption(cameraField(), 'Grant');
    chooseOption(actionOf('Chrome'), 'Uninstall');
    chooseOption(main(), { value: '102' });
    chooseOption(actionOf('Chrome'), 'Install');
    expect(selectValue(main())).toBe('102');
    await save(false);
    const dialog = await review();
    expect(dialog.textContent).toContain('Deny → Grant');
    expect(dialog.textContent).not.toContain('Turning off kiosk');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save and apply' }));
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]).toMatchObject({ mainAppId: 102, managedAppPermissions: [{ ...deny, state: 'grant' }] });
  });

  it('lists the lost main app and permissions before confirmation, and Discard restores both', async () => {
    const { puts } = open([chrome], kiosk, 3);
    await loaded();
    chooseOption(actionOf('Chrome'), 'Remove (legacy)');
    await save(false);
    const dialog = await review();
    expect(dialog.textContent).toContain('Chrome · 1.0 · com.android.chrome will no longer be the main app');
    expect(dialog.textContent).toContain('com.android.chrome · Camera');
    expect(dialog.textContent).toContain('Deny → Rule removed');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Keep editing' }));
    fireEvent.click(within(saveBar()!).getByRole('button', { name: 'Discard' }));
    expect(selectValue(main())).toBe('101');
    fireEvent.click(screen.getByText('Permissions · 1 available'));
    expect(selectValue(cameraField())).toBe('deny');
    expect(puts).toHaveLength(0);
    chooseOption(actionOf('Chrome'), 'Remove (legacy)');
    await save();
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]).toMatchObject({
      mainAppId: null, managedAppPermissions: [], applications: [{ id: 1, action: 2, remove: true }],
    });
  });

  it('links to both conflicting versions even through a filter, then keeps two matching rules', async () => {
    const apps = assigned();
    apps[0] = chrome;
    apps[1] = { ...apps[1], version: '2.0', pkg: chrome.pkg, requestedPermissions: camera };
    const { puts } = open(apps, { managedAppPermissions: [deny] });
    await loaded();
    fireEvent.change(search(), { target: { value: 'zebra' } });
    fireEvent.click(screen.getByText('Permissions · 1 available'));
    chooseOption(cameraField(), 'Grant');
    expect(saveButton().disabled).toBe(true);
    expect(puts).toHaveLength(0);
    for (const [label, value] of [['Chrome · 1.0', 'deny'], ['Zebra DataWedge · 2.0', 'grant']]) {
      fireEvent.click(screen.getByRole('button', { name: new RegExp(`^${label}`) }));
      expect(selectValue(document.activeElement as HTMLElement)).toBe(value);
      expect(document.activeElement?.closest('details')?.open).toBe(true);
    }
    chooseOption(document.activeElement as HTMLElement, 'Deny');
    expect(saveButton().disabled).toBe(false);
    expect(document.querySelector('a[href="#apps"]')?.textContent).toContain('1 changed');
    await save(false);
    const dialog = await review();
    expect(dialog.textContent).toContain('Package rule after saving · Deny');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save and apply' }));
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0].managedAppPermissions).toEqual([deny, { ...deny, applicationId: 2 }]);
  });

  it('checks a newly added version against existing package rules before the first save', async () => {
    const { puts } = open([chrome], { managedAppPermissions: [deny] }, 0,
      [{ ...agenda, pkg: TEN[0][2], requestedPermissions: camera }]);
    await loaded();
    await addAgenda();
    const row = within(actionOf('Agenda').closest('tr')!);
    fireEvent.click(row.getByText('Permissions · 1 available'));
    chooseOption(row.getByRole('combobox', { name: /^Camera · Agenda/ }), 'Grant');
    expect(saveButton().disabled).toBe(true);
    expect(screen.getByRole('button', { name: /Agenda · 2.0 · com.android.chrome · Grant/ })).toBeTruthy();
    expect(puts).toHaveLength(0);
  });

  it('keeps identically named apps in different packages independent', async () => {
    const other = { ...chrome, id: 2, pkg: 'org.example.chrome', usedVersionId: 102 };
    const { puts } = open([chrome, other], { managedAppPermissions: [deny] });
    const toggles = await screen.findAllByText('Permissions · 1 available');
    fireEvent.click(toggles[1]);
    chooseOption(within(toggles[1].closest('tr')!).getByRole('combobox', { name: /^Camera · Chrome · 1.0 · org.example.chrome/ }), 'Grant');
    await save();
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0].managedAppPermissions).toEqual([deny, { ...deny, applicationId: 2, state: 'grant' }]);
  });

  it.each([2, undefined])('replaces an installation with a removed app (action %s) while keeping the allowlist', async (action) => {
    const removed = { ...assigned()[1], action, remove: true };
    const { puts } = open([chrome, removed], { restrictAppUseToAssigned: true });
    await loaded();
    expect(selectValue(actionOf('Zebra DataWedge'))).toBe('2');
    chooseOption(actionOf('Chrome'), 'Do not install');
    expect(saveButton().disabled).toBe(true);
    fireEvent.click(within(saveBar()!).getByRole('button', { name: 'Go to Apps' }));
    expect(document.activeElement?.closest('#apps')).toBeTruthy();
    chooseOption(actionOf('Zebra DataWedge'), 'Install');
    expect(saveButton().disabled).toBe(false);
    await save();
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]).toMatchObject({ restrictAppUseToAssigned: true, applications: [
      { id: 1, action: 0, remove: false }, { id: 2, action: 1, remove: false },
    ] });
    cleanup();
    open(puts[0].applications as ConfigApp[], { restrictAppUseToAssigned: true });
    await loaded();
    expect(selectValue(actionOf('Zebra DataWedge'))).toBe('1');
    expect(screen.queryByText(/Assign at least one app/)).toBeNull();
  });
});

describe('assigned apps: search, filter and sort', () => {
  it('previews changes and affected devices before sending them', async () => {
    const { puts } = open(assigned(), {}, 2);
    await loaded();
    chooseOption(actionOf('Chrome'), { value: '4' });
    await waitFor(() => expect(document.activeElement).toBe(actionOf('Chrome')));
    const trigger = within(saveBar()!).getByRole('button', { name: 'Save and apply' });
    trigger.focus();
    await save(false);
    const modal = within(await screen.findByRole('dialog', { name: 'Review configuration changes' }));
    expect(modal.getByText(/2 devices use this configuration/)).toBeTruthy();
    expect(modal.getByRole('list', { name: 'Changed settings' }).textContent).toContain('Apps');
    expect(modal.getByText(/Uninstall Chrome · 1.0 · com.android.chrome\?/).textContent).toContain('its data');
    expect(modal.getByText(/Assigned devices visible to you · 2/)).toBeTruthy();
    expect(modal.getByRole('link', { name: /View affected devices/ }).getAttribute('href')).toBe('/devices?config=7');
    expect(puts).toHaveLength(0);
    fireEvent.click(modal.getByRole('button', { name: 'Keep editing' }));
    expect(puts).toHaveLength(0);
    expect(saveBar()).toBeTruthy();
    await waitFor(() => expect(document.activeElement).toBe(trigger));
    await save(false);
    const reopened = within(await screen.findByRole('dialog', { name: 'Review configuration changes' }));
    fireEvent.click(reopened.getByRole('button', { name: 'Save and apply' }));
    await waitFor(() => expect(puts).toHaveLength(1));
  });

  it('refuses to save conflicting install and uninstall actions for the same package', async () => {
    const apps = assigned(TEN.slice(0, 2));
    apps[1].pkg = apps[0].pkg;
    const { puts } = open(apps);
    await loaded();
    chooseOption(actionOf('Zebra DataWedge'), { value: '4' });
    await save();
    expect(await screen.findByText('Conflicting app actions')).toBeTruthy();
    expect(puts).toHaveLength(0);
  });

  it('keeps an app permission disclosure inside that app’s table row', async () => {
    const chrome = assigned(TEN.slice(0, 1));
    chrome[0].requestedPermissions = 'android.permission.CAMERA';
    open(chrome);
    await loaded();

    const row = screen.getByText('Chrome', { selector: '.v2-cfged-app__name' }).closest('tr')!;
    expect(table().tBodies[0].rows).toHaveLength(1);
    expect(row.querySelector('.v2-cfged-app + .v2-cfged-app__details .v2-cfged-permission-app')).toBeTruthy();
    expect(within(row).queryByText(/Default lifts the override/)).toBeNull();
    expect(within(row).getByText('Permissions · 1 available')).toBeTruthy();

    fireEvent.click(within(row).getByText('Permissions · 1 available'));
    expect(within(row).getByText('Camera')).toBeTruthy();
    expect(table().tBodies[0].rows).toHaveLength(1);
  });

  it('saves a single location choice as requested Android rules and keeps camera intact', async () => {
    const chrome = assigned(TEN.slice(0, 1));
    const names = ['ACCESS_BACKGROUND_LOCATION', 'ACCESS_COARSE_LOCATION', 'ACCESS_FINE_LOCATION']
      .map(name => 'android.permission.' + name);
    const camera = { applicationId: 1, permission: 'android.permission.CAMERA', state: 'deny' };
    chrome[0].requestedPermissions = [...names, camera.permission].join(',');
    const { puts } = open(chrome, { managedAppPermissions: [camera] });
    await loaded();
    fireEvent.click(screen.getByText('Permissions · 2 available'));
    chooseOption(screen.getByRole('combobox', { name: 'Location' }), { value: 'foreground' });
    fireEvent.click(screen.getByRole('switch', { name: 'Precise location' }));
    await save();
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0].managedAppPermissions).toEqual([camera, ...names.map((permission, i) =>
      ({ applicationId: 1, permission, state: i === 0 ? 'deny' : 'grant' }))]);
  });

  it('setting a permission back to what it was leaves no unsaved change', async () => {
    const chrome = assigned(TEN.slice(0, 1));
    chrome[0].requestedPermissions = 'android.permission.CAMERA,android.permission.RECORD_AUDIO';
    open(chrome, {
      managedAppPermissions: [
        { applicationId: 1, permission: 'android.permission.CAMERA', state: 'deny' },
        { applicationId: 1, permission: 'android.permission.RECORD_AUDIO', state: 'grant' },
      ],
    });
    await loaded();
    const row = screen.getByText('Chrome', { selector: '.v2-cfged-app__name' }).closest('tr')!;
    const camera = within(row).getByRole('combobox', { name: /Camera/ });
    chooseOption(camera, { value: 'default' });
    expect(saveBar()?.textContent).toContain('1 unsaved change');
    // Deny again: the rule is back, now after RECORD_AUDIO in the list.
    chooseOption(camera, { value: 'deny' });
    await waitFor(() => expect(saveBar()).toBeNull());
  });

  it('drops permission rules when an app is removed or no longer installed', async () => {
    const chrome = assigned(TEN.slice(0, 1));
    const rule = { applicationId: 1, permission: 'android.permission.CAMERA', state: 'deny' };
    const first = open(chrome, { managedAppPermissions: [rule] });
    await loaded();
    chooseOption(actionOf('Chrome'), { value: '0' });
    await save();
    await waitFor(() => expect(first.puts).toHaveLength(1));
    expect(first.puts[0].managedAppPermissions).toEqual([]);
    cleanup();

    const second = open(chrome, { managedAppPermissions: [rule] });
    await loaded();
    fireEvent.click(screen.getByRole('button', { name: 'Remove row · Chrome' }));
    await save();
    await waitFor(() => expect(second.puts).toHaveLength(1));
    expect(second.puts[0].managedAppPermissions).toEqual([]);
  });

  it('lets a package name break only after its dots', async () => {
    open();
    const pkg = (await loaded()).closest('tr')!.querySelector('.v2-cfged-app__pkg')!;
    expect(pkg.innerHTML).toBe('com.<wbr>android.<wbr>chrome');
  });

  it('shows no controls for a list of the threshold or fewer, in stored order', async () => {
    open(assigned(TEN.slice(0, APP_CONTROLS_THRESHOLD)));
    await loaded();
    expect(screen.queryByRole('searchbox', { name: 'Search assigned apps' })).toBeNull();
    expect(screen.queryByRole('radiogroup', { name: 'On devices' })).toBeNull();
    expect(screen.queryByRole('combobox', { name: 'Sort' })).toBeNull();
    expect(names()).toEqual(TEN.slice(0, APP_CONTROLS_THRESHOLD).map((a) => a[1]));
  });

  it('shows them one app past it; the list sorts by name', async () => {
    open(assigned(TEN.slice(0, APP_CONTROLS_THRESHOLD + 1)));
    await loaded();
    expect(search()).toBeTruthy();
    expect(names()).toEqual(['Barcode Reader', 'Camera', 'Chrome', 'Field Ops', 'Maps', 'Microsoft Teams', 'Notes', 'Signage Player', 'Zebra DataWedge']);
  });

  it('searches name and package, trimmed and in any case, and says how many show', async () => {
    open();
    await loaded();
    expect(live().textContent).toBe('');
    fireEvent.change(search(), { target: { value: '  CHROME ' } });
    expect(names()).toEqual(['Chrome']);
    expect(live().textContent).toBe('Showing 1 of 10 apps');
    // Name or package, not text that runs across both.
    fireEvent.change(search(), { target: { value: 'chrome com' } });
    expect(names()).toEqual([]);
    fireEvent.change(search(), { target: { value: 'com.acme.' } });
    expect(names()).toEqual(['Camera', 'Field Ops', 'Notes', 'Signage Player', 'Wallet']);
    fireEvent.change(search(), { target: { value: '' } });
    expect(names()).toHaveLength(10);
    expect(live().textContent).toBe('');
  });

  it('filters by what happens on devices, each segment with its count', async () => {
    open();
    await loaded();
    const radios = within(filter()).getAllByRole('radio').map((r) => r.textContent);
    expect(radios).toEqual(['All 10', 'Install 6', 'Do not install 2', 'Remove (legacy) 2', 'Uninstall 0']);
    pick(/^Remove/);
    expect(names()).toEqual(['Barcode Reader', 'Wallet']);
    expect(live().textContent).toBe('Showing 2 of 10 apps');
    pick(/^Do not install/);
    expect(names()).toEqual(['Camera', 'Microsoft Teams']);
    // Search and filter together.
    fireEvent.change(search(), { target: { value: 'teams' } });
    expect(names()).toEqual(['Microsoft Teams']);
  });

  it('sorts by name, package and what happens on devices', async () => {
    open();
    await loaded();
    sortBy('Package');
    expect(names()).toEqual([
      'Camera', 'Field Ops', 'Notes', 'Signage Player', 'Wallet', 'Chrome', 'Maps', 'Microsoft Teams', 'Zebra DataWedge', 'Barcode Reader',
    ]);
    sortBy('On devices');
    expect(names()).toEqual([
      'Chrome', 'Field Ops', 'Maps', 'Notes', 'Signage Player', 'Zebra DataWedge', 'Camera', 'Microsoft Teams', 'Barcode Reader', 'Wallet',
    ]);
    sortBy('Name');
    expect(names()[0]).toBe('Barcode Reader');
  });

  it('keeps a row edited to a state the filter hides until the filter changes, and keeps the edit', async () => {
    open();
    await loaded();
    pick(/^Install/);
    expect(names()).toHaveLength(6);
    chooseOption(actionOf('Chrome'), { value: '2' });
    // Still there, with its new state; the counts follow the edit.
    expect(names()).toContain('Chrome');
    expect(selectValue(actionOf('Chrome'))).toBe('2');
    expect(within(filter()).getAllByRole('radio').map((r) => r.textContent)).toEqual(['All 10', 'Install 5', 'Do not install 2', 'Remove (legacy) 3', 'Uninstall 0']);
    expect(saveBar()?.textContent).toContain('1 unsaved change');
    // A new view files it by its new state.
    pick(/^Remove/);
    expect(names()).toEqual(['Barcode Reader', 'Chrome', 'Wallet']);
    pick(/^Install/);
    expect(names()).not.toContain('Chrome');
    // The edit is still there under All.
    pick(/^All/);
    expect(selectValue(actionOf('Chrome'))).toBe('2');
    expect(saveBar()?.textContent).toContain('1 unsaved change');
  });

  it('keeps a row in place when sorted by state and edited', async () => {
    open();
    await loaded();
    sortBy('On devices');
    chooseOption(actionOf('Chrome'), { value: '2' });
    expect(names()[0]).toBe('Chrome');
    sortBy('Name');
    sortBy('On devices');
    expect(names().slice(-3)).toEqual(['Barcode Reader', 'Chrome', 'Wallet']);
  });

  it('shows an app added under a filter that hides it, and files it by its state once the view changes', async () => {
    open();
    await loaded();
    pick(/^Remove/);
    await addAgenda();
    await waitFor(() => expect(names()).toEqual(['Agenda', 'Barcode Reader', 'Wallet']));
    pick(/^Install/);
    expect(names()).toContain('Agenda');
  });

  it('says when nothing matches, and Clear shows every app again', async () => {
    open();
    await loaded();
    pick(/^Remove/);
    fireEvent.change(search(), { target: { value: 'chrome' } });
    expect(screen.getByText('No apps match')).toBeTruthy();
    expect(live().textContent).toBe('Showing 0 of 10 apps');
    fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
    expect(names()).toHaveLength(10);
    expect(search().value).toBe('');
    expect(within(filter()).getByRole('radio', { name: /^All/ }).getAttribute('aria-checked')).toBe('true');
    expect(document.activeElement).toBe(search());
  });

  it('Discard under a filter restores every app, files them by their restored state and leaves no change', async () => {
    open();
    await loaded();
    pick(/^Install/);
    chooseOption(actionOf('Chrome'), { value: '0' });
    fireEvent.click(screen.getByRole('button', { name: 'Remove row · Maps' }));
    // A new view files Chrome under Do not install: Install no longer shows it.
    pick(/^Remove/);
    pick(/^Install/);
    expect(names()).not.toContain('Chrome');
    expect(saveBar()?.textContent).toContain('1 unsaved change');
    fireEvent.click(within(saveBar()!).getByRole('button', { name: 'Discard' }));
    await waitFor(() => expect(saveBar()).toBeNull());
    expect(names()).toEqual(['Chrome', 'Field Ops', 'Maps', 'Notes', 'Signage Player', 'Zebra DataWedge']);
    expect(selectValue(actionOf('Chrome'))).toBe('1');
  });

  it('starts the view again when the list drops to the threshold and grows past it', async () => {
    open(assigned(TEN.slice(0, APP_CONTROLS_THRESHOLD + 1)));
    await loaded();
    pick(/^Remove/);
    fireEvent.change(search(), { target: { value: 'barcode' } });
    expect(names()).toEqual(['Barcode Reader']);
    // Down to the threshold: no controls, every app in stored order.
    fireEvent.click(screen.getByRole('button', { name: 'Remove row · Barcode Reader' }));
    expect(screen.queryByRole('radiogroup', { name: 'On devices' })).toBeNull();
    expect(names()).toHaveLength(APP_CONTROLS_THRESHOLD);
    chooseOption(actionOf('Microsoft Teams'), { value: '2' });
    // Past it again: no search or filter left from before, and the filter sees the state changed meanwhile.
    await addAgenda();
    await waitFor(() => expect(screen.queryByRole('radiogroup', { name: 'On devices' })).toBeTruthy());
    expect(search().value).toBe('');
    expect(within(filter()).getByRole('radio', { name: /^All/ }).getAttribute('aria-checked')).toBe('true');
    expect(names()).toHaveLength(APP_CONTROLS_THRESHOLD + 1);
    pick(/^Remove/);
    expect(names()).toEqual(['Microsoft Teams']);
  });

  it('a repeated value is no change of view: an edited row stays', async () => {
    open();
    await loaded();
    pick(/^Install/);
    chooseOption(actionOf('Chrome'), { value: '2' });
    // Sort is already Name; Segmented reports its focused option again on Home/End (here: Install).
    sortBy('Name');
    expect(names()).toContain('Chrome');
    pick(/^Do not install/);
    pick(/^Install/);
    expect(names()).not.toContain('Chrome');
  });

  it('saves every assigned app, with the edits, whatever the search and filter show', async () => {
    const plain = open();
    await loaded();
    chooseOption(actionOf('Wallet'), { value: '1' });
    await save();
    await waitFor(() => expect(plain.puts).toHaveLength(1));
    expect((plain.puts[0].applications as ConfigApp[]).length).toBe(10);
    cleanup();

    const filtered = open();
    await loaded();
    pick(/^Remove/);
    fireEvent.change(search(), { target: { value: 'wallet' } });
    chooseOption(actionOf('Wallet'), { value: '1' });
    expect(names()).toEqual(['Wallet']);
    await save();
    await waitFor(() => expect(filtered.puts).toHaveLength(1));
    expect(filtered.puts[0]).toEqual(plain.puts[0]);
  });
});

describe('assigned apps table width', () => {
  const CSS = readFileSync(resolve(import.meta.dirname, '../ConfigEditorPage.css'), 'utf8');

  // The column the table gets depends on the window and on the section rail beside it, so a narrow column comes at a
  // wide window too (518px at 1000). Each app must stack there, not scroll sideways out of view.
  it('stacks each app in a column narrower than the table, whatever the window, and never asks for more than the column', async () => {
    open();
    await loaded();
    document.body.classList.add('v2'); // as index.html sets it
    const row = table().querySelector('tbody tr')!;
    const sheet = applyCssAt(CSS, 1440);
    // The column the query reads: the table's own scroll box.
    expect(getComputedStyle(table().parentElement!).getPropertyValue('container')).toBe('v2-cfged-apps / inline-size');
    sheet.remove();
    for (const [win, column] of [[390, 324], [641, 575], [900, 578], [901, 419], [1000, 518], [1080, 598], [1100, 618], [1440, 958]]) {
      const sheet = applyCssAt(CSS, win, { 'v2-cfged-apps': column });
      const stacked = getComputedStyle(row).display === 'grid';
      expect(stacked, `${column}px column at ${win}px`).toBe(column < 600);
      if (!stacked) expect(parseFloat(getComputedStyle(table()).minWidth) || 0, `${column}px column`).toBeLessThanOrEqual(column);
      sheet.remove();
    }
    document.body.classList.remove('v2');
  });

  // The header row is hidden while the rows stack, so each control shows its column's header over it instead. Either
  // way, the column text the user sees starts the control's name, so they can say it to voice control (WCAG 2.5.3).
  it('names each control by the column text the user sees, shown over it while the row stacks and read once', async () => {
    open(assigned(), { kioskMode: true });
    await loaded();
    document.body.classList.add('v2');
    const row = table().querySelector('tbody tr')!;
    const app = row.querySelector('.v2-cfged-app__name')!.firstChild!.textContent!;
    const cells = [row.querySelector<HTMLElement>('.v2-cfged-apps__action')!, row.querySelector<HTMLElement>('.v2-cfged-apps__kiosk')!];
    const headers = [...table().querySelectorAll('thead th')];
    const header = (cell: HTMLElement) => headers[[...row.children].indexOf(cell)];
    const label = (cell: HTMLElement) => cell.querySelector('.v2-cfged-apps__label')!;
    for (const [win, column] of [[390, 324], [1000, 518], [1100, 618], [1440, 958]]) {
      const sheet = applyCssAt(CSS, win, { 'v2-cfged-apps': column });
      const stacked = column < 600;
      for (const [cell, role] of [[cells[0], 'combobox'], [cells[1], 'checkbox']] as const) {
        // What the user sees as the control's column: its label while stacked, else the header row.
        expect(getComputedStyle(label(cell)).display !== 'none', `${column}px column`).toBe(stacked);
        expect(label(cell).textContent).toBe(header(cell).textContent);
        const seen = (stacked ? label(cell) : header(cell)).textContent;
        expect(within(cell).getByRole(role, { name: `${seen}, ${app}` })).toBeTruthy();
      }
      sheet.remove();
    }
    document.body.classList.remove('v2');
    // The stacked label is hidden from screen readers: the name starts with it already.
    expect(cells.map((c) => label(c).getAttribute('aria-hidden'))).toEqual(['true', 'true']);
    // The word beside the box says its state, or why it can't change, as its description.
    const box = within(cells[1]).getByRole('checkbox');
    expect(document.getElementById(box.getAttribute('aria-describedby')!)!.textContent).toBe(box.matches(':disabled') ? 'Outside kiosk' : 'Shown');
  });
});
