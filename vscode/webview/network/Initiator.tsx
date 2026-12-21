// The Network view's Initiator tab (the plugin's NetworkPanel.InitiatorView).
import type { InitiatorFrame, RequestSummary } from '../../src/protocol/generated';
import { initiatorRows, noInitiator } from './initiatorRows';

/** The JavaScript stack that made the request, innermost first; the project's own frames open the source. */
export function Initiator({ r, frames, open }: { r: Pick<RequestSummary, 'isWebSocket'>; frames: InitiatorFrame[]; open: (frame: InitiatorFrame) => void }) {
  if (!frames.length) return <p className="muted">{noInitiator(r.isWebSocket)}</p>;
  return (
    <ol className="initiator" aria-label="Call stack that made the request">
      {initiatorRows(frames).map((row, i) => (
        <li key={i} className={row.link ? undefined : 'muted'}>
          <span>{row.name}</span>{' '}
          {row.link
            ? <a href="#" title={row.title} onClick={(e) => { e.preventDefault(); open(row.frame); }}>{row.place}</a>
            : <span title={row.title}>{row.place}</span>}
        </li>
      ))}
    </ol>
  );
}
