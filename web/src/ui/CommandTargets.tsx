import type { ReactNode } from 'react';
import { FormattedMessage, useIntl } from 'react-intl';
import { Badge } from './Badge';
import { Callout } from './Card';
import { compactDeviceNumbers } from './format';
import './CommandTargets.css';

interface Target {
  number: string;
  description?: string | null;
  profile?: string;
  offPage?: boolean;
  outcome?: ReactNode;
}

/** Keep long numbers distinguishable, even for two devices with the same name and suffix. */
export function CommandTargets({ targets }: { targets: Target[] }) {
  const intl = useIntl();
  const offPage = targets.filter((target) => target.offPage).length;
  const numbers = compactDeviceNumbers(targets);
  return (
    <>
      {offPage > 0 && (
        <Callout tone="warn">
          <FormattedMessage id="devices.bulk.offPageCount" defaultMessage="{count, plural, one {# device is on another page.} other {# devices are on other pages.}}"
            values={{ count: offPage }} />
        </Callout>
      )}
      <ul className="v2-command-targets" aria-label={intl.formatMessage({ id: 'devices.bulk.targets', defaultMessage: 'Target devices' })}>
        {targets.map(({ number, description, profile, offPage, outcome }, index) => (
          <li key={number}>
            {description?.trim() && description.trim() !== number && <strong><bdi>{description.trim()}</bdi></strong>}
            <code title={number}><bdi>{numbers[index]}</bdi></code>
            {offPage && <Badge tone="warn"><FormattedMessage id="devices.bulk.offPage" defaultMessage="Other page" /></Badge>}
            {profile && <span><FormattedMessage id="devices.bulk.profile" defaultMessage="Profile “{profile}”" values={{ profile }} /></span>}
            {outcome}
          </li>
        ))}
      </ul>
    </>
  );
}
