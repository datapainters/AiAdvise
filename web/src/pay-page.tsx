/**
 * Our pay page: what is being paid and a card form, in the site's own look,
 * at the site's own address. Reached from the portal's Pay by card button or
 * from a link staff send.
 *
 * Nothing here names the payment processor. The card fields themselves are
 * drawn by the processor's script inside frames it controls, which is what
 * keeps card numbers out of our code and off our servers; they are styled to
 * match the rest of the form.
 */

import { useEffect, useRef, useState, type FormEvent } from 'react';
import { Link, useParams } from 'react-router-dom';
import { money } from './billing-api';
import { confirmPay, getPayPage, type PayOutcome, type PayPageInfo } from './public-api';

/** The slice of the card script this page uses. It is loaded at run time. */
interface CardElement {
  mount(target: HTMLElement): void;
  unmount(): void;
  on(event: 'ready' | 'change', handler: (e: { complete?: boolean }) => void): void;
}
interface CardElements {
  create(type: 'payment', options?: Record<string, unknown>): CardElement;
  submit(): Promise<{ error?: { message?: string } }>;
}
interface CardScript {
  elements(options: Record<string, unknown>): CardElements;
  confirmPayment(options: Record<string, unknown>): Promise<{
    error?: { message?: string; type?: string };
    paymentIntent?: { status: string };
  }>;
}
declare global {
  interface Window {
    Stripe?: (key: string) => CardScript;
  }
}

let scriptLoading: Promise<void> | null = null;

/**
 * Loads the card form's script once. It has to come from the processor's
 * own address; a copy served from ours would not be allowed to take cards.
 */
function loadCardScript(): Promise<void> {
  if (window.Stripe) return Promise.resolve();
  if (!scriptLoading) {
    scriptLoading = new Promise<void>((resolve, reject) => {
      const el = document.createElement('script');
      el.src = 'https://js.stripe.com/v3';
      el.async = true;
      el.onload = () => resolve();
      el.onerror = () => {
        scriptLoading = null;
        reject(new Error('The card form could not be loaded. Check your connection and reload the page.'));
      };
      document.head.appendChild(el);
    });
  }
  return scriptLoading;
}

/** The card fields, styled to sit in our own form. */
const CARD_FORM_LOOK = {
  theme: 'stripe',
  variables: {
    colorPrimary: '#8a5a2b',
    colorBackground: '#ffffff',
    colorText: '#16181d',
    colorTextSecondary: '#595f6b',
    colorDanger: '#b3261e',
    fontFamily: 'Helvetica, Arial, sans-serif',
    fontSizeBase: '15px',
    borderRadius: '6px',
    spacingUnit: '4px',
  },
  rules: {
    '.Input': { border: '1px solid #d9dce2', boxShadow: 'none', padding: '11px 12px' },
    '.Input:focus': { border: '1px solid #8a5a2b', boxShadow: '0 0 0 3px rgba(138, 90, 43, 0.18)' },
    '.Label': { fontWeight: '600', fontSize: '13px', color: '#16181d' },
  },
};

export function PayPage() {
  const token = useParams().token ?? '';
  const [info, setInfo] = useState<PayPageInfo | null>(null);
  const [problem, setProblem] = useState<'not-found' | 'unavailable' | null>(null);
  const [formReady, setFormReady] = useState(false);
  const [complete, setComplete] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState<PayOutcome | null>(null);
  const holder = useRef<HTMLDivElement | null>(null);
  const card = useRef<CardScript | null>(null);
  const elements = useRef<CardElements | null>(null);

  useEffect(() => {
    document.title = 'Pay · DataPainters';
    getPayPage(token)
      .then(setInfo)
      .catch((e: Error) => setProblem(e.message === 'not-found' ? 'not-found' : 'unavailable'));
  }, [token]);

  // Draw the card form once there is something to pay.
  useEffect(() => {
    if (!info || info.status !== 'pending' || !info.publishableKey || !info.clientSecret) return;
    let element: CardElement | null = null;
    let live = true;
    loadCardScript()
      .then(() => {
        if (!live || !holder.current || !window.Stripe) return;
        card.current = window.Stripe(info.publishableKey!);
        elements.current = card.current.elements({
          clientSecret: info.clientSecret,
          appearance: CARD_FORM_LOOK,
        });
        element = elements.current.create('payment', {
          layout: 'tabs',
          // Our own page states the terms; the form adds none of its own.
          terms: { card: 'never' },
          wallets: { applePay: 'never', googlePay: 'never' },
        });
        element.on('ready', () => live && setFormReady(true));
        element.on('change', (e) => live && setComplete(!!e.complete));
        element.mount(holder.current);
      })
      .catch((e: Error) => live && setError(e.message));
    return () => {
      live = false;
      element?.unmount();
    };
  }, [info]);

  async function pay(e: FormEvent) {
    e.preventDefault();
    if (!card.current || !elements.current || !info?.clientSecret) return;
    setBusy(true);
    setError(null);
    try {
      const checked = await elements.current.submit();
      if (checked.error) {
        setError(checked.error.message ?? 'Please check the card details.');
        return;
      }
      const result = await card.current.confirmPayment({
        elements: elements.current,
        clientSecret: info.clientSecret,
        // Only used if the bank insists on taking the payer to its own page
        // to approve; they come back here and the page picks up.
        confirmParams: { return_url: window.location.href },
        redirect: 'if_required',
      });
      if (result.error) {
        setError(result.error.message ?? 'The payment did not go through. No charge was made.');
        return;
      }
      // Paid as far as the browser knows; the server checks for itself and
      // records it. A bank can take a moment, so ask a few times.
      for (let attempt = 0; attempt < 6; attempt++) {
        const outcome = await confirmPay(token);
        if (outcome.status !== 'pending') {
          setDone(outcome);
          return;
        }
        await new Promise((r) => window.setTimeout(r, 2000));
      }
      setDone({
        status: 'pending',
        amountCents: info.amountCents,
        invoiceNumber: info.invoiceNumber,
        clientName: info.clientName,
      });
    } catch {
      setError(
        'We could not confirm the payment. If your card was charged it will still be recorded; please do not pay again.',
      );
    } finally {
      setBusy(false);
    }
  }

  const what = info?.invoiceNumber ? `Invoice ${info.invoiceNumber}` : 'Payment on account';
  const paid = done?.status === 'paid' || info?.status === 'paid';
  const amount = done?.amountCents ?? info?.amountCents ?? 0;
  const toBilling = (
    <Link className="btn btn-primary" to="/portal?view=billing">
      Go to billing
    </Link>
  );

  return (
    <main className="pay-page">
      <div className="pay-card">
        {problem === 'not-found' ? (
          <>
            <h1>This payment link is not valid</h1>
            <p className="pay-lede">
              Check that the whole link was copied, or <Link to="/contact">contact us</Link> for a new
              one.
            </p>
          </>
        ) : problem ? (
          <>
            <h1>Card payments are unavailable right now</h1>
            <p className="pay-lede">
              Please try again in a few minutes, or <Link to="/contact">contact us</Link>.
            </p>
          </>
        ) : !info ? (
          <p className="pay-lede">Loading…</p>
        ) : paid ? (
          <>
            <div className="pay-tick" aria-hidden="true">
              ✓
            </div>
            <h1>Payment received</h1>
            <p className="pay-lede">
              Thank you. We received <strong>{money(amount)}</strong>
              {info.invoiceNumber ? (
                <>
                  {' '}
                  for invoice <strong>{info.invoiceNumber}</strong>
                </>
              ) : (
                ' on account'
              )}
              .
            </p>
            {toBilling}
          </>
        ) : done?.status === 'pending' ? (
          <>
            <h1>Your payment is processing</h1>
            <p className="pay-lede">
              Your bank has not confirmed it yet. It will appear on your billing page once it does;
              you do not need to pay again.
            </p>
            {toBilling}
          </>
        ) : info.status === 'settled' ? (
          <>
            <h1>This invoice is already paid</h1>
            <p className="pay-lede">Nothing more is due on invoice {info.invoiceNumber}. Thank you.</p>
            {toBilling}
          </>
        ) : info.status !== 'pending' ? (
          <>
            <h1>This payment link is out of date</h1>
            <p className="pay-lede">
              The amount owed has changed since the link was made, so nothing can be charged from it.
              Pay from your billing page, or <Link to="/contact">ask us for a new link</Link>.
            </p>
            {toBilling}
          </>
        ) : (
          <form onSubmit={pay}>
            <p className="pay-for">{info.clientName}</p>
            <h1>{what}</h1>
            <p className="pay-amount">{money(info.amountCents)}</p>
            {info.testMode && <p className="hint hint-warn">Test mode: no real money moves. Use a test card.</p>}
            <div className="pay-form" ref={holder} />
            {!formReady && !error && <p className="pay-lede">Loading the card form…</p>}
            {error && (
              <div className="error" role="alert">
                {error}
              </div>
            )}
            <button className="btn btn-primary pay-submit" type="submit" disabled={!formReady || !complete || busy}>
              {busy ? 'Processing…' : `Pay ${money(info.amountCents)}`}
            </button>
            <p className="pay-note">
              Card details are encrypted in your browser and are never stored on our systems. By
              paying you agree to our <Link to="/terms">terms</Link>.
            </p>
          </form>
        )}
      </div>
    </main>
  );
}
