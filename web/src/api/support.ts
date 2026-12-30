import { apiClient } from './client';

type SupportReply = {
  state: 'idle' | 'pending' | 'active' | 'ended';
  sessionId?: string;
  answer?: string;
  expiresAt?: number;
  iceServers?: RTCIceServer[];
};

export function supportSignal(device: number, body:
  | { action: 'ice' }
  | { action: 'start'; offer: string }
  | { action: 'poll' | 'stop'; sessionId: string },
) {
  const path = `/private/agent/v1/devices/${device}/support`;
  // Give the small, session-bound cancellation a chance to finish on tab close.
  return body.action === 'stop' ? apiClient.post<SupportReply>(path, body, undefined, { keepalive: true })
    : apiClient.post<SupportReply>(path, body);
}
