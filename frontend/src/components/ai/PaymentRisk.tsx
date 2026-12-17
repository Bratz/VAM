import React from 'react';
import { AiMark } from './AiMark';
import { Badge } from '../ui';
import type { ModelVerdict } from '../../services/paymentRiskApi';

const LABEL = { LOW: 'Low risk', MEDIUM: 'Medium risk', HIGH: 'High risk' } as const;
const VARIANT = { LOW: 'success', MEDIUM: 'warning', HIGH: 'error' } as const;

/** The risk band with the AI mark, for table rows; LOW shows nothing (the proposal's "LOW: nothing"). */
export const PaymentRiskBadge: React.FC<{ verdict?: ModelVerdict | null }> = ({ verdict }) => {
  if (!verdict || verdict.band === 'LOW') return null;
  return (
    <span className="inline-flex items-center gap-1" title={verdict.reasons.map((r) => r.detail).join('\n')}>
      <AiMark iconOnly />
      <Badge variant={VARIANT[verdict.band]} size="sm">{LABEL[verdict.band]}</Badge>
    </span>
  );
};

interface PaymentRiskPanelProps {
  verdict: ModelVerdict | null;
  note: string;
  onNoteChange: (note: string) => void;
  /** The backend asked for a note though the preview was not HIGH (it scores the converted amount of an FX payment). */
  noteRequired?: boolean;
}

/**
 * The AI risk check on a payment about to be released: the band and its reasons, and for HIGH the note the backend
 * requires (decision D6). Nothing for LOW or when the model is off.
 */
export const PaymentRiskPanel: React.FC<PaymentRiskPanelProps> = ({ verdict, note, onNoteChange, noteRequired }) => {
  if (!noteRequired && (!verdict || verdict.band === 'LOW')) return null;
  const high = verdict?.band === 'HIGH' || !!noteRequired;
  return (
    <div className={high
      ? 'space-y-2 p-4 rounded-lg border border-error-200 bg-error-50 dark:bg-error-500/10 dark:border-error-500/30'
      : 'space-y-2 p-4 rounded-lg border border-warning-200 bg-warning-50 dark:bg-warning-500/10 dark:border-warning-500/30'}>
      <p className="flex items-center gap-2 body-strong">
        <AiMark />
        <Badge variant={high ? 'error' : 'warning'} size="sm">{high ? LABEL.HIGH : LABEL.MEDIUM}</Badge>
      </p>
      {verdict && verdict.band !== 'LOW' && (
        <ul className="list-disc pl-5 text-body-sm space-y-0.5">
          {verdict.reasons.map((r) => <li key={r.factor}>{r.detail}</li>)}
        </ul>
      )}
      {high && (
        <div className="space-y-1">
          <label htmlFor="payment-risk-note" className="body-sm font-medium">
            Why is it safe to pay? (required, kept in the audit trail)
          </label>
          <textarea
            id="payment-risk-note"
            rows={2}
            value={note}
            onChange={(e) => onNoteChange(e.target.value)}
            placeholder="e.g. New bank details confirmed by phone with the supplier's finance team"
            className="w-full border border-edge-strong rounded-lg px-3 py-2 resize-none text-body-sm bg-surface-page"
          />
        </div>
      )}
    </div>
  );
};
