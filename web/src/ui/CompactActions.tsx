import { FormattedMessage, useIntl } from 'react-intl';
import { Menu, type MenuEntry } from './Menu';
import { MOBILE_QUERY, useMediaQuery } from './useMediaQuery';

/** When the facts rail sits beside the device tabs, the panel can be narrower than a tablet. */
export function useCompactTable(inDevice = true) {
  const phone = useMediaQuery(MOBILE_QUERY);
  const narrowPanel = useMediaQuery('(min-width: 861px) and (max-width: 1279px)');
  return phone || (inDevice && narrowPanel);
}

/** Name the target when navigating buttons outside the context of their table rows. */
export function CompactActions({ target, items, disabled }: { target: string; items: MenuEntry[]; disabled?: boolean }) {
  const intl = useIntl();
  const label = intl.formatMessage({ id: 'ui.row.actionsFor', defaultMessage: 'Actions for {target}' }, { target });
  return <Menu trigger="button" buttonSize="sm" label={label} items={items} disabled={disabled}
    buttonText={<>
      <span aria-hidden="true"><FormattedMessage id="ui.row.actions" defaultMessage="Actions" /></span>
      <span className="v2-visually-hidden">{label}</span>
    </>} />;
}
