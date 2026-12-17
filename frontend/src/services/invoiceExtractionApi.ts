import { apiClient, ApiResponse } from './api';

export type ExtractionConfidence = 'HIGH' | 'MEDIUM' | 'LOW';

/** One field read from the invoice: blank when not found, `note` says why it is in doubt. */
export interface ExtractedField {
  value: string;
  confidence: ExtractionConfidence;
  evidence: string;
  note: string | null;
}

/** Backend InvoiceExtractionService.Extraction. Nothing is saved: the form is filled and the user submits it. */
export interface InvoiceExtraction {
  supplierName: ExtractedField;
  invoiceNumber: ExtractedField;
  invoiceDate: ExtractedField;
  dueDate: ExtractedField;
  currency: ExtractedField;
  netAmount: ExtractedField;
  taxAmount: ExtractedField;
  grossAmount: ExtractedField;
  iban: ExtractedField;
  accountNumber: ExtractedField;
  bankName: ExtractedField;
  bic: ExtractedField;
  partyId: string | null;
  partyName: string | null;
  partyBankAccountId: string | null;
  supplierNote: string | null;
  accountWarning: string | null;
  notFound: string[];
}

export const invoiceExtractionApi = {
  available: () =>
    apiClient.get<ApiResponse<{ available: boolean }>>('/payables/extract/available').then((r) => !!r.data.data?.available),

  extract: (corporateId: string, file: File) => {
    const form = new FormData();
    form.append('file', file);
    form.append('corporateId', corporateId);
    // Reading a document takes a while; the default timeout is for ordinary calls.
    return apiClient.post<ApiResponse<InvoiceExtraction>>('/payables/extract', form, {
      headers: { 'Content-Type': 'multipart/form-data' },
      timeout: 180_000,
    })
      .then((r) => r.data.data);
  },
};
