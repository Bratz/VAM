import React, { useEffect, useRef, useState } from 'react';
import { AlertTriangle, FileUp, Loader2 } from 'lucide-react';
import { AiMark } from './AiMark';
import { invoiceExtractionApi, type ExtractedField, type ExtractionConfidence, type InvoiceExtraction } from '../../services/invoiceExtractionApi';

const DOT: Record<ExtractionConfidence, string> = {
  HIGH: 'bg-success-500',
  MEDIUM: 'bg-warning-500',
  LOW: 'bg-error-500',
};
const SAYS: Record<ExtractionConfidence, string> = { HIGH: 'Clear', MEDIUM: 'Check this', LOW: 'Doubtful' };

const Row: React.FC<{ label: string; field: ExtractedField; shown?: string }> = ({ label, field, shown }) => {
  if (!field.value) return null;
  const tip = [field.note, field.evidence && `On the invoice: "${field.evidence}"`].filter(Boolean).join('\n');
  return (
    <div className="flex items-start gap-2 text-body-sm" title={tip}>
      <span className={`mt-1.5 w-2 h-2 rounded-full flex-shrink-0 ${DOT[field.confidence]}`} aria-label={SAYS[field.confidence]} />
      <span className="w-28 flex-shrink-0 text-neutral-500 dark:text-neutral-400">{label}</span>
      <span className="min-w-0 break-words">
        <span className="font-medium tabular-nums">{shown ?? field.value}</span>
        {field.note && <span className="block text-error-600 dark:text-error-300">{field.note}</span>}
      </span>
    </div>
  );
};

/**
 * "Start from an invoice" on Create Payable: upload a supplier invoice, the form is filled from it (onRead),
 * and what was read stays on screen with how sure each value is. Nothing is saved here.
 */
export const StartFromInvoice: React.FC<{
  corporateId: string;
  onRead: (x: InvoiceExtraction) => void;
}> = ({ corporateId, onRead }) => {
  const [available, setAvailable] = useState<boolean | null>(null);
  const [reading, setReading] = useState(false);
  const [error, setError] = useState('');
  const [read, setRead] = useState<{ file: string; x: InvoiceExtraction } | null>(null);
  const input = useRef<HTMLInputElement>(null);

  useEffect(() => {
    invoiceExtractionApi.available().then(setAvailable).catch(() => setAvailable(false));
  }, []);

  const pick = async (file: File | undefined) => {
    if (!file) return;
    setReading(true);
    setError('');
    try {
      const x = await invoiceExtractionApi.extract(corporateId, file);
      setRead({ file: file.name, x });
      onRead(x);
    } catch (err: any) {
      setError(err?.response?.data?.message || 'The invoice couldn\'t be read. Enter it manually.');
    } finally {
      setReading(false);
      if (input.current) input.current.value = '';
    }
  };

  const x = read?.x;
  const account = x && (x.iban.value ? x.iban : x.accountNumber);
  return (
    <div className="space-y-3 p-4 rounded-lg border border-edge bg-surface-card">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-2 min-w-0">
          <AiMark />
          <div className="min-w-0">
            <p className="body-strong">Start from an invoice</p>
            <p className="caption">
              {available === false
                ? 'Reading invoices isn\'t available on this server.'
                : 'Upload the supplier\'s invoice (PDF or image, up to 4 MB) and the form below is filled in. Check it before you submit.'}
            </p>
          </div>
        </div>
        <input
          ref={input}
          id="invoice-upload"
          type="file"
          accept="application/pdf,image/png,image/jpeg,image/webp"
          className="sr-only"
          onChange={(e) => pick(e.target.files?.[0])}
        />
        <label
          htmlFor="invoice-upload"
          aria-disabled={!corporateId || reading || available !== true}
          className={`inline-flex items-center gap-2 px-3 py-2 rounded-lg text-body-sm font-medium border border-edge-strong
            ${!corporateId || reading || available !== true ? 'opacity-50 pointer-events-none' : 'cursor-pointer hover:bg-neutral-50 dark:hover:bg-primary-800'}`}
        >
          {reading ? <Loader2 className="w-4 h-4 animate-spin" /> : <FileUp className="w-4 h-4" />}
          {reading ? 'Reading the invoice...' : read ? 'Read another invoice' : 'Upload invoice'}
        </label>
      </div>
      {!corporateId && available && <p className="caption">Choose the corporate first.</p>}
      {error && <p className="text-body-sm text-error-600 dark:text-error-300">{error}</p>}

      {x && (
        <div className="space-y-3 pt-3 border-t border-edge">
          {x.accountWarning && (
            <div className="flex gap-2 p-3 rounded-lg border border-error-200 bg-error-50 dark:bg-error-500/10 dark:border-error-500/30 text-body-sm">
              <AlertTriangle className="w-4 h-4 mt-0.5 flex-shrink-0 text-error-600 dark:text-error-300" />
              <span>{x.accountWarning}</span>
            </div>
          )}
          <p className="caption">
            Read from {read.file}. Hover a value to see the text it came from.
            <span className="inline-flex items-center gap-3 ml-2">
              {(['HIGH', 'MEDIUM', 'LOW'] as const).map((c) => (
                <span key={c} className="inline-flex items-center gap-1"><span className={`w-2 h-2 rounded-full ${DOT[c]}`} />{SAYS[c]}</span>
              ))}
            </span>
          </p>
          <div className="grid gap-1.5 grid-cols-1 md:grid-cols-2">
            <Row label="Supplier" field={x.supplierName} shown={x.partyName ? `${x.supplierName.value} (${x.partyName})` : undefined} />
            <Row label="Invoice number" field={x.invoiceNumber} />
            <Row label="Invoice date" field={x.invoiceDate} />
            <Row label="Due date" field={x.dueDate} />
            <Row label="Currency" field={x.currency} />
            <Row label="Net" field={x.netAmount} />
            <Row label="Tax" field={x.taxAmount} />
            <Row label="Total" field={x.grossAmount} />
            {account && <Row label={x.iban.value ? 'IBAN' : 'Account'} field={account} />}
            <Row label="Bank" field={x.bankName} />
          </div>
          {x.supplierNote && <p className="text-body-sm text-warning-700 dark:text-warning-300">{x.supplierNote}</p>}
          {x.notFound.length > 0 && <p className="caption">Not on the invoice: {x.notFound.join(', ')}. Fill these in yourself.</p>}
        </div>
      )}
    </div>
  );
};
