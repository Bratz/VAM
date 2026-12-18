import React from 'react';
import { AiMark } from './AiMark';
import { Badge } from '../ui';
import { formatDate } from '../../utils';
import type { PaidDatePrediction } from '../../services/paidDateApi';

/** "Likely paid" cell: the predicted date, a "Likely late" tag on HIGH, the reasons and range on hover. */
export const LikelyPaid: React.FC<{ prediction?: PaidDatePrediction }> = ({ prediction: p }) => {
  if (!p) return <span className="caption">-</span>;
  const why = p.verdict.reasons.length ? p.verdict.reasons.map((r) => r.detail).join('\n') : 'Nothing points to a delay';
  return (
    <div className="flex flex-col gap-1" title={`${why}\nBetween ${formatDate(p.earliest)} and ${formatDate(p.latest)}`}>
      <span className="inline-flex items-center gap-1 text-body-sm"><AiMark iconOnly />{formatDate(p.predictedDate)}</span>
      {p.verdict.band === 'HIGH' && <Badge variant="error" size="sm">Likely late</Badge>}
    </div>
  );
};
