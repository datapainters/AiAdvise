/**
 * Card payments through Stripe: the panel staff use to make a payment link,
 * the page a payer lands on afterwards, and the report that balances
 * Stripe's month against the card payments recorded here.
 */

import { useEffect, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import {
  createStripeLink,
  downloadCsv,
  getStripeReconciliation,
  getStripeStatus,
  money,
  syncStripe,
  type StripeReconciliation,
  type StripeStatus,
} from './billing-api';
import { Paged } from './datagrid';
import { confirmStripePayment, type StripeOutcome } from './public-api';

type OnError = (e: unknown) => void;

/* ------------------------------------------------------- staff payment link */

/**
 * Makes a Stripe payment page for an invoice or an amount on account, to
 * send to the client. Nothing is recorded until the client pays; the payment
 * then appears on its own.
 */
export function StripeLinkPanel({
  clientId,
  invoiceId,
  amount,
  onError,
}: {
  clientId: number | null;
  invoiceId: number | null;
  amount: string;
  onError: OnError;
}) {
  const [status, setStatus] = useState<StripeStatus | null>(null);
  const [busy, setBusy] = useState(false);
  const [link, setLink] = useState<{ url: string; amountCents: number; invoiceNumber: string | null } | null>(null);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    getStripeStatus().then(setStatus).catch(() => setStatus({ enabled: false, testMode: false, webhookConfigured: false }));
  }, []);

  // A link made for one invoice or amount is not the link for another.
  useEffect(() => {
    setLink(null);
    setCopied(false);
  }, [clientId, invoiceId, amount]);

  async function create() {
    if (!clientId) return;
    setBusy(true);
    try {
      setLink(await createStripeLink({ clientId, invoiceId, amount: invoiceId ? undefined : amount }));
    } catch (e) {
      onError(e);
    } finally {
      setBusy(false);
    }
  }

  if (!status) return <p className="hint">Checking card payments…</p>;

  if (!status.enabled) {
    return (
      <p className="hint hint-warn">
        Card payments are not set up. Add the Stripe keys to the environment&rsquo;s Stripe secret
        and this will switch on within a few minutes.
      </p>
    );
  }

  return (
    <div className="stripe-link">
      {status.testMode && (
        <p className="hint hint-warn">Stripe is in test mode here: no real money moves.</p>
      )}
      <p className="hint">
        {invoiceId
          ? 'Creates a secure Stripe page for the invoice’s full balance.'
          : 'Creates a secure Stripe page for the amount above, as a payment on account.'}{' '}
        Send the link to the client. When they pay, the payment is recorded here automatically.
        The link expires after 24 hours.
      </p>
      {link ? (
        <div className="stripe-link-result">
          <label>
            Payment link for {money(link.amountCents)}
            {link.invoiceNumber ? ` · ${link.invoiceNumber}` : ' · on account'}
            <input readOnly value={link.url} onFocus={(e) => e.currentTarget.select()} />
          </label>
          <div className="button-row">
            <button
              type="button"
              className="btn btn-primary"
              onClick={() => {
                navigator.clipboard?.writeText(link.url).then(
                  () => setCopied(true),
                  () => setCopied(false),
                );
              }}
            >
              {copied ? 'Copied' : 'Copy link'}
            </button>
            <a className="btn" href={link.url} target="_blank" rel="noreferrer">
              Open payment page
            </a>
          </div>
        </div>
      ) : (
        <div className="button-row">
          <button type="button" className="btn btn-primary" disabled={busy || !clientId} onClick={create}>
            {busy ? 'Creating…' : 'Create Stripe payment link'}
          </button>
        </div>
      )}
    </div>
  );
}

/* ------------------------------------------------------- after paying page */

export function PayComplete() {
  const [params] = useSearchParams();
  const sessionId = params.get('session') ?? '';
  const [outcome, setOutcome] = useState<StripeOutcome | null>(null);
  const [failed, setFailed] = useState(false);
  const [tries, setTries] = useState(0);

  useEffect(() => {
    document.title = 'Payment · DataPainters';
  }, []);

  // Stripe can take a moment to settle a payment, so a first "pending"
  // answer is asked again a few times before saying so.
  useEffect(() => {
    if (!sessionId) {
      setFailed(true);
      return;
    }
    let live = true;
    confirmStripePayment(sessionId)
      .then((o) => {
        if (!live) return;
        setOutcome(o);
        if (o.status === 'pending' && tries < 5) {
          window.setTimeout(() => live && setTries((t) => t + 1), 2500);
        }
      })
      .catch(() => live && setFailed(true));
    return () => {
      live = false;
    };
  }, [sessionId, tries]);

  return (
    <main className="page narrow">
      {failed ? (
        <>
          <h1>We could not confirm that payment</h1>
          <p className="lede">
            If your card was charged, the payment will still be recorded. Check your billing page in
            a few minutes, or <Link to="/contact">contact us</Link>.
          </p>
        </>
      ) : !outcome || (outcome.status === 'pending' && tries < 5) ? (
        <>
          <h1>Confirming your payment…</h1>
          <p className="lede">This takes a few seconds. Please keep this page open.</p>
        </>
      ) : outcome.status === 'paid' ? (
        <>
          <h1>Payment received</h1>
          <p className="lede">
            Thank you. We received <strong>{money(outcome.amountCents)}</strong>
            {outcome.invoiceNumber ? (
              <>
                {' '}
                for invoice <strong>{outcome.invoiceNumber}</strong>
              </>
            ) : (
              ' on account'
            )}
            .
          </p>
        </>
      ) : outcome.status === 'expired' ? (
        <>
          <h1>That payment link has expired</h1>
          <p className="lede">Nothing was charged. Start again from your billing page, or ask us for a new link.</p>
        </>
      ) : (
        <>
          <h1>Your payment is still processing</h1>
          <p className="lede">
            Your bank has not confirmed it yet. It will appear on your billing page once it does; you
            do not need to pay again.
          </p>
        </>
      )}
      <p>
        <Link className="btn btn-primary" to="/portal?view=billing">
          Go to billing
        </Link>
      </p>
    </main>
  );
}

export function PayCancelled() {
  useEffect(() => {
    document.title = 'Payment not completed · DataPainters';
  }, []);
  return (
    <main className="page narrow">
      <h1>Payment not completed</h1>
      <p className="lede">Nothing was charged. You can pay whenever you are ready.</p>
      <p>
        <Link className="btn btn-primary" to="/portal?view=billing">
          Go to billing
        </Link>
      </p>
    </main>
  );
}

/* --------------------------------------------------------- reconciliation */

const STATE_LABEL: Record<string, { text: string; tone: 'good' | 'warn' | 'bad' | 'neutral' }> = {
  matched: { text: 'Matched', tone: 'good' },
  stripe_only: { text: 'Not recorded here', tone: 'bad' },
  recorded_only: { text: 'Not in Stripe this month', tone: 'warn' },
  amount_differs: { text: 'Amount differs', tone: 'bad' },
  voided_here: { text: 'Voided here', tone: 'bad' },
  refund: { text: 'Refund', tone: 'warn' },
  payout: { text: 'Payout', tone: 'neutral' },
  other: { text: 'Other', tone: 'neutral' },
};

function thisMonth(): string {
  const d = new Date();
  return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}`;
}

export function StripeReport({ onError, onToast }: { onError: OnError; onToast: (m: string) => void }) {
  const [month, setMonth] = useState(thisMonth());
  const [r, setR] = useState<StripeReconciliation | null>(null);
  const [key, setKey] = useState(0);
  const [syncing, setSyncing] = useState(false);
  const [only, setOnly] = useState(false);

  useEffect(() => {
    setR(null);
    getStripeReconciliation(month).then(setR).catch(onError);
  }, [month, key, onError]);

  async function sync() {
    setSyncing(true);
    try {
      const s = await syncStripe();
      onToast(s.recorded > 0 ? `${s.recorded} card payment(s) found in Stripe and recorded` : 'Nothing new: every paid link is already recorded');
      setKey((k) => k + 1);
    } catch (e) {
      onError(e);
    } finally {
      setSyncing(false);
    }
  }

  const t = r?.totals;
  const lines = r ? (only ? r.lines.filter((l) => !['matched', 'payout', 'other'].includes(l.state)) : r.lines) : [];
  const balanced = !!t && t.differenceCents === 0 && t.unmatchedStripe === 0 && t.unmatchedRecorded === 0;
  const when = (iso: string) =>
    new Date(iso).toLocaleString('en-US', { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit', timeZone: 'UTC' });

  return (
    <section className="report">
      <div className="report-head">
        <div className="field-row report-range">
          <label>
            Month
            <input type="month" value={month} max={thisMonth()} onChange={(e) => e.target.value && setMonth(e.target.value)} />
          </label>
        </div>
        <div className="report-actions">
          <button className="btn" onClick={sync} disabled={syncing || !r?.enabled}>
            {syncing ? 'Checking Stripe…' : 'Sync with Stripe'}
          </button>
          {r && r.enabled && (
            <button
              className="btn"
              onClick={() =>
                downloadCsv(
                  `stripe-reconciliation-${r.month}.csv`,
                  ['When (UTC)', 'Type', 'Stripe ID', 'Payment intent', 'Gross', 'Fee', 'Net', 'Client', 'Invoice', 'Recorded here', 'Result', 'Note'],
                  r.lines.map((l) => [
                    l.at,
                    l.type,
                    l.stripeId ?? '',
                    l.paymentIntentId ?? '',
                    (l.grossCents / 100).toFixed(2),
                    (l.feeCents / 100).toFixed(2),
                    (l.netCents / 100).toFixed(2),
                    l.clientName ?? '',
                    l.invoiceNumber ?? '',
                    l.recordedCents === null ? '' : (l.recordedCents / 100).toFixed(2),
                    STATE_LABEL[l.state]?.text ?? l.state,
                    l.note ?? '',
                  ]),
                )
              }
            >
              Export CSV
            </button>
          )}
          <button className="btn" onClick={() => window.print()}>
            Print
          </button>
        </div>
      </div>

      {!r ? (
        <p className="empty">Loading…</p>
      ) : !r.enabled ? (
        <p className="notice">
          Card payments are not set up, so there is nothing to reconcile. Add the Stripe keys to this
          environment&rsquo;s Stripe secret and this report will fill in.
        </p>
      ) : r.error ? (
        <p className="error">{r.error}</p>
      ) : (
        t && (
          <>
            {r.testMode && <p className="hint hint-warn">Stripe is in test mode here: these are test charges, not real money.</p>}
            <p className={balanced ? 'notice notice-good' : 'notice'}>
              {balanced
                ? `Balanced. Stripe charged ${money(t.chargesCents)} this month and the same amount is recorded here.`
                : `Not balanced. Stripe charged ${money(t.chargesCents)}; ${money(t.recordedCents)} is recorded here, a difference of ${money(Math.abs(t.differenceCents))}. ${t.unmatchedStripe + t.unmatchedRecorded} line(s) need a look.`}
            </p>
            <div className="kpis kpis-compact">
              <div className="kpi kpi-static">
                <span className="kpi-label">Charged in Stripe</span>
                <span className="kpi-value kpi-value-sm">{money(t.chargesCents)}</span>
                <span className="kpi-hint">{t.matched} matched charge(s)</span>
              </div>
              <div className={t.differenceCents !== 0 ? 'kpi kpi-static kpi-bad' : 'kpi kpi-static'}>
                <span className="kpi-label">Recorded here</span>
                <span className="kpi-value kpi-value-sm">{money(t.recordedCents)}</span>
                <span className="kpi-hint">
                  {t.differenceCents === 0 ? 'Same as Stripe' : `${money(Math.abs(t.differenceCents))} ${t.differenceCents > 0 ? 'less than' : 'more than'} Stripe`}
                </span>
              </div>
              <div className="kpi kpi-static">
                <span className="kpi-label">Stripe fees</span>
                <span className="kpi-value kpi-value-sm">{money(t.feesCents)}</span>
                <span className="kpi-hint">{t.refundsCents !== 0 ? `${money(Math.abs(t.refundsCents))} refunded` : 'No refunds'}</span>
              </div>
              <div className="kpi kpi-static">
                <span className="kpi-label">Net to you</span>
                <span className="kpi-value kpi-value-sm">{money(t.netCents)}</span>
                <span className="kpi-hint">{money(Math.abs(t.payoutsCents))} paid out to your bank</span>
              </div>
            </div>

            <label className="check-row report-filter">
              <input type="checkbox" checked={only} onChange={(e) => setOnly(e.target.checked)} />
              Show only lines that need attention
            </label>

            {lines.length === 0 ? (
              <p className="empty">{only ? 'Nothing needs attention this month.' : 'No Stripe activity this month.'}</p>
            ) : (
              <Paged rows={lines} size={25}>
                {(pageRows) => (
                  <div className="grid-wrap">
                    <table className="grid report-table">
                      <thead>
                        <tr>
                          <th>When (UTC)</th>
                          <th>Type</th>
                          <th>Client</th>
                          <th>Invoice</th>
                          <th className="num">Stripe gross</th>
                          <th className="num">Fee</th>
                          <th className="num">Net</th>
                          <th className="num">Recorded here</th>
                          <th>Result</th>
                        </tr>
                      </thead>
                      <tbody>
                        {pageRows.map((l, i) => (
                          <tr key={`${l.stripeId ?? 'r'}-${l.paymentIntentId ?? i}-${l.state}`}>
                            <td className="nowrap">{when(l.at)}</td>
                            <td>
                              {l.type}
                              {l.note && <div className="small muted">{l.note}</div>}
                            </td>
                            <td>{l.clientName ?? <span className="muted">&mdash;</span>}</td>
                            <td className="nowrap">{l.invoiceNumber ?? <span className="muted">&mdash;</span>}</td>
                            <td className="num">{l.stripeId ? money(l.grossCents) : '—'}</td>
                            <td className="num">{l.stripeId ? money(l.feeCents) : '—'}</td>
                            <td className="num">{l.stripeId ? money(l.netCents) : '—'}</td>
                            <td className="num">{l.recordedCents === null ? '—' : money(l.recordedCents)}</td>
                            <td>
                              <span className={`pill pill-${STATE_LABEL[l.state]?.tone ?? 'neutral'}`}>
                                {STATE_LABEL[l.state]?.text ?? l.state}
                              </span>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </Paged>
            )}
            <p className="hint">
              The month runs midnight to midnight UTC, as Stripe reports it. Charges are matched to the
              card payments recorded here by Stripe&rsquo;s payment ID. &ldquo;Sync with Stripe&rdquo; checks
              every unpaid payment link and records any that have been paid.
            </p>
          </>
        )
      )}
    </section>
  );
}
