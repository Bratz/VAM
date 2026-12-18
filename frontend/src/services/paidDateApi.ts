import { apiClient, ApiResponse } from './api';
import type { ModelVerdict } from './paymentRiskApi';

/** Backend PaidDatePredictor.Prediction: when an open receivable will probably be paid. HIGH = likely late. */
export interface PaidDatePrediction {
  receivableId: string;
  receivableNumber: string;
  corporateId: string;
  customerName: string;
  outstanding: number;
  currency: string;
  dueDate: string | null;
  predictedDate: string;
  earliest: string;
  latest: string;
  verdict: ModelVerdict;
}

export interface PaidDateAttention {
  prediction: PaidDatePrediction;
  corporateName: string;
}

export const paidDateApi = {
  /** Every open receivable of the corporate, by receivable id; empty when the model is off. */
  forCorporate: (corporateId: string) =>
    apiClient.get<ApiResponse<Record<string, PaidDatePrediction>>>('/receivables/paid-date', { params: { corporateId } })
      .then((res) => res.data.data ?? {}),

  attention: (corporateId?: string) =>
    apiClient.get<ApiResponse<PaidDateAttention[]>>('/receivables/paid-date/attention', { params: corporateId ? { corporateId } : {} })
      .then((res) => res.data.data ?? []),
};
