import React, { useState } from 'react';
import { ArrowLeft, LogIn } from 'lucide-react';
import { APP_ROLE_LABEL } from '../types/app';

interface OnboardingFlowProps {
  isAuthenticated: boolean;
  initialCode?: string;
  isBusy: boolean;
  authError: string | null;
  onGoogleSignIn: () => Promise<void>;
  onSubmitCode: (pairingCode: string) => Promise<void>;
  onBackToLogin: () => Promise<void>;
}

export const OnboardingFlow: React.FC<OnboardingFlowProps> = ({
  isAuthenticated,
  initialCode = '',
  isBusy,
  authError,
  onGoogleSignIn,
  onSubmitCode,
  onBackToLogin,
}) => {
  const [code, setCode] = useState(initialCode);
  const [codeError, setCodeError] = useState<string | null>(null);

  const handleCodeSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const cleaned = code.trim().toUpperCase().replace(/[^A-Z0-9_-]/g, '');
    if (cleaned.length < 6 || cleaned.length > 32) {
      setCodeError('Código inválido (use de 6 a 32 caracteres).');
      return;
    }
    setCodeError(null);
    await onSubmitCode(cleaned);
  };

  return (
    <div className="min-h-screen bg-[#0E1116] text-[#E8EAED] flex flex-col">
      <header className="mx-auto w-full max-w-xl px-5 pt-6 pb-2 flex items-center justify-between">
        {isAuthenticated ? (
          <button
            type="button"
            disabled={isBusy}
            onClick={() => void onBackToLogin()}
            aria-label="Voltar"
            className="flex h-11 w-11 shrink-0 items-center justify-center rounded-xl border border-white/10 bg-[#161A22] text-[#E8EAED] hover:bg-[#1E2430] transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6B9EFF]"
          >
            <ArrowLeft className="h-5 w-5" aria-hidden="true" />
          </button>
        ) : (
          <div className="flex h-10 w-10 items-center justify-center rounded-xl border border-white/10 bg-[#161A22] text-sm font-semibold text-[#E8EAED]">
            {APP_ROLE_LABEL}
          </div>
        )}
      </header>

      <main className="flex-1 flex items-center justify-center px-5 pb-12">
        <div className="w-full max-w-md space-y-5">
          {!isAuthenticated ? (
            <div className="space-y-4">
              <button
                type="button"
                disabled={isBusy}
                onClick={() => void onGoogleSignIn()}
                className="w-full min-h-[52px] rounded-2xl bg-[#6B9EFF] hover:bg-[#82AEFF] disabled:opacity-60 active:scale-[0.99] transition-all px-5 text-base font-semibold text-[#0B1220] flex items-center justify-center gap-2.5 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6B9EFF] focus-visible:ring-offset-2 focus-visible:ring-offset-[#0E1116] whitespace-nowrap"
              >
                <LogIn className="h-5 w-5" aria-hidden="true" />
                <span>{isBusy ? 'Entrando...' : 'Entrar com Google'}</span>
              </button>

              {authError && (
                <p role="alert" className="text-sm text-[#FBBF24] text-center">
                  {authError}
                </p>
              )}
            </div>
          ) : (
            <form onSubmit={(e) => void handleCodeSubmit(e)} className="space-y-4" noValidate>
              <div className="rounded-2xl border border-white/[0.08] bg-[#161A22] p-4">
                <input
                  id="pairing-code"
                  type="text"
                  autoComplete="one-time-code"
                  aria-label="Código"
                  value={code}
                  onChange={(e) => {
                    const next = e.target.value.toUpperCase().replace(/[^A-Z0-9_-]/g, '');
                    setCode(next);
                    if (codeError) setCodeError(null);
                  }}
                  placeholder="Digite o código"
                  maxLength={32}
                  className="w-full min-h-[44px] bg-transparent text-center text-lg font-semibold tracking-widest font-mono-code text-[#E8EAED] placeholder:text-[#7A818E] placeholder:font-sans placeholder:tracking-normal placeholder:font-normal focus:outline-none"
                  autoFocus
                />
              </div>

              {(codeError || authError) && (
                <p role="alert" className="text-sm text-[#FBBF24] text-center">
                  {codeError || authError}
                </p>
              )}

              <button
                type="submit"
                disabled={isBusy}
                className="w-full min-h-[52px] rounded-2xl bg-[#6B9EFF] hover:bg-[#82AEFF] disabled:opacity-60 active:scale-[0.99] transition-all px-5 text-base font-semibold text-[#0B1220] flex items-center justify-center focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6B9EFF] focus-visible:ring-offset-2 focus-visible:ring-offset-[#0E1116] whitespace-nowrap"
              >
                {isBusy ? 'Salvando...' : 'Continuar'}
              </button>
            </form>
          )}
        </div>
      </main>
    </div>
  );
};
