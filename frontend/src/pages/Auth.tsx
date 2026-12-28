import { useState, type FormEvent } from 'react';
import { ApiError, api, refresh, setSession } from '../api/client';
import type { TokenResponse } from '../api/types';
import { ErrorBox, Field, Link, navigate, useAction } from '../ui';

const param = (name: string) => new URLSearchParams(location.search).get(name) ?? '';
/** Only same-site paths: an absolute or protocol-relative ?next= would be an open redirect. */
export const safeNext = (next: string) => (/^\/(?![/\\])/.test(next) ? next : '/dashboard');

const formData = (e: FormEvent<HTMLFormElement>) => {
  e.preventDefault();
  return Object.fromEntries(new FormData(e.currentTarget)) as Record<string, string>;
};
const passwordProps = { type: 'password', name: 'password', required: true, minLength: 10, maxLength: 72, pattern: '(?=.*[A-Za-z])(?=.*[0-9]).+' } as const;

export function Login() {
  const { busy, error, run } = useAction();
  const [mfa, setMfa] = useState(false);
  return (
    <Shell title="Sign in">
      <form className="stack" onSubmit={(e) => {
        const f = formData(e);
        void run(async () => {
          try {
            setSession(await api<TokenResponse>('/auth/login', { method: 'POST', body: f }));
          } catch (err) {
            if (err instanceof ApiError && err.code.startsWith('MFA')) setMfa(true);
            throw err;
          }
          navigate(safeNext(param('next')));
        });
      }}>
        <Field label="Email"><input type="email" name="email" autoComplete="email" required /></Field>
        <Field label="Password"><input type="password" name="password" autoComplete="current-password" required /></Field>
        {mfa && <Field label="Authenticator code"><input name="mfaCode" inputMode="numeric" autoComplete="one-time-code" maxLength={8} /></Field>}
        {error && <ErrorBox error={error} />}
        <button className="btn" disabled={busy}>{busy ? 'Signing in…' : 'Sign in'}</button>
      </form>
      <p className="small"><Link to="/forgot-password">Forgot password?</Link> · <Link to={`/register${location.search}`}>Create an account</Link></p>
    </Shell>
  );
}

export function Register() {
  const { busy, error, run } = useAction();
  return (
    <Shell title="Create your account">
      <form className="stack" onSubmit={(e) => {
        const f = formData(e);
        void run(async () => {
          setSession(await api<TokenResponse>('/auth/register', { method: 'POST', body: { ...f, phone: f.phone || null, countryCode: 'RW' } }));
          navigate(safeNext(param('next')));
        });
      }}>
        <Field label="Name"><input name="displayName" autoComplete="name" required maxLength={100} /></Field>
        <Field label="Email"><input type="email" name="email" autoComplete="email" required /></Field>
        <Field label="Phone (optional)"><input type="tel" name="phone" autoComplete="tel" maxLength={32} placeholder="+250 7…" /></Field>
        <Field label="Password" hint="10–72 characters with a letter and a digit."><input {...passwordProps} autoComplete="new-password" /></Field>
        {error && <ErrorBox error={error} />}
        <button className="btn" disabled={busy}>{busy ? 'Creating…' : 'Create account'}</button>
      </form>
      <p className="small">Already registered? <Link to="/login">Sign in</Link></p>
    </Shell>
  );
}

export function VerifyEmail() {
  const [state, setState] = useState<{ done?: boolean; error?: Error }>({});
  const { busy, run } = useAction();
  return (
    <Shell title="Confirm your email">
      {state.done ? <p className="alert good">Email confirmed. You can now create and join groups. <Link to="/groups">See open groups</Link></p> : (
        <>
          {state.error && <ErrorBox error={state.error} />}
          {/* a click, not an effect: the token is single-use and mail scanners open links */}
          <button className="btn" disabled={busy} onClick={() => run(async () => {
            try {
              await api('/auth/verify-email', { method: 'POST', body: { token: param('token') } });
              await refresh(); // the verified flag lives in the access token
              setState({ done: true });
            } catch (e) { setState({ error: e as Error }); }
          })}>Confirm my email</button>
        </>
      )}
    </Shell>
  );
}

export function ForgotPassword() {
  const { busy, error, run } = useAction();
  const [sent, setSent] = useState(false);
  return (
    <Shell title="Reset your password">
      {sent ? <p className="alert good">If that account exists, a reset link has been sent.</p> : (
        <form className="stack" onSubmit={(e) => { const f = formData(e); void run(async () => { await api('/auth/password/forgot', { method: 'POST', body: f }); setSent(true); }); }}>
          <Field label="Email"><input type="email" name="email" required /></Field>
          {error && <ErrorBox error={error} />}
          <button className="btn" disabled={busy}>Send reset link</button>
        </form>
      )}
    </Shell>
  );
}

export function ResetPassword() {
  const { busy, error, run } = useAction();
  return (
    <Shell title="Choose a new password">
      <form className="stack" onSubmit={(e) => {
        const f = formData(e);
        void run(async () => {
          await api('/auth/password/reset', { method: 'POST', body: { token: param('token'), newPassword: f.password } });
          setSession(null);
          navigate('/login');
        });
      }}>
        <Field label="New password" hint="10–72 characters with a letter and a digit."><input {...passwordProps} autoComplete="new-password" /></Field>
        {error && <ErrorBox error={error} />}
        <button className="btn" disabled={busy}>Save password</button>
      </form>
    </Shell>
  );
}

function Shell({ title, children }: { title: string; children: React.ReactNode }) {
  return <div className="wrap section auth"><div className="card pad stack"><h1>{title}</h1>{children}</div></div>;
}
