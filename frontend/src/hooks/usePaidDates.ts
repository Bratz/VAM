import { useEffect, useState } from 'react';
import { paidDateApi, type PaidDatePrediction } from '../services/paidDateApi';

/** Predictions for the corporate's open receivables, reloaded whenever the list it decorates is. */
export function usePaidDates(corporateId: string, reloadOn: unknown): Record<string, PaidDatePrediction> {
  const [byId, setById] = useState<Record<string, PaidDatePrediction>>({});
  useEffect(() => {
    if (!corporateId) { setById({}); return; }
    let live = true;
    paidDateApi.forCorporate(corporateId)
      .then((r) => { if (live) setById(r); })
      .catch(() => { if (live) setById({}); });
    return () => { live = false; };
  }, [corporateId, reloadOn]);
  return byId;
}
