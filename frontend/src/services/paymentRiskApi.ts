import { apiClient, ApiResponse } from './api';

/** One model's answer (backend ModelVerdict): reasons are true facts, largest contribution first. */
export interface ModelVerdict {
  model: string;
  score: number;
  band: 'LOW' | 'MEDIUM' | 'HIGH';
  reasons: { factor: string; detail: string; weight: number }[];
}

/** A payment about to be submitted: the paying account (fromVaId, or ownerVaId for POBO), or a payable by id. */
export interface RiskScoreRequest {
  fromVaId?: string;
  ownerVaId?: string;
  payableId?: string;
  beneficiaryName?: string;
  beneficiaryAccount?: string;
  beneficiaryCountry?: string;
  amount?: number;
  currency?: string;
}

export interface PaymentRiskAttention {
  payableId: string;
  payableNumber: string;
  corporateId: string;
  corporateName: string;
  vendorName: string;
  amount: number;
  currency: string;
  dueDate?: string;
  verdict: ModelVerdict;
}

/** The AI payment risk score (PaymentRiskController). null: the model is switched off. */
export const paymentRiskApi = {
  score: (r: RiskScoreRequest) =>
    apiClient.post<ApiResponse<ModelVerdict | null>>('/payments/risk', r).then((res) => res.data.data ?? null),
  payables: (ids: string[]) =>
    apiClient.post<ApiResponse<Record<string, ModelVerdict>>>('/payments/risk/payables', { ids })
      .then((res) => res.data.data ?? {}),
  attention: (corporateId?: string) =>
    apiClient.get<ApiResponse<PaymentRiskAttention[]>>('/payments/risk/attention', { params: corporateId ? { corporateId } : {} })
      .then((res) => res.data.data ?? []),
};

/** True when the payment may be submitted: anything but HIGH, or HIGH with a note. */
export const riskCleared = (verdict: ModelVerdict | null, note: string, noteRequired = false) =>
  (verdict?.band !== 'HIGH' && !noteRequired) || note.trim().length > 0;

/** The backend's refusal of a HIGH payment without a note (PaymentRiskService.checkBeforePayment). */
export const needsRiskNote = (message?: string) => !!message && message.startsWith('Payment needs a note');
