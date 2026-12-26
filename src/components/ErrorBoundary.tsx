import React from 'react';

interface ErrorBoundaryState {
  hasError: boolean;
}

export class ErrorBoundary extends React.Component<
  { children: React.ReactNode },
  ErrorBoundaryState
> {
  constructor(props: { children: React.ReactNode }) {
    super(props);
    this.state = { hasError: false };
  }

  static getDerivedStateFromError(): ErrorBoundaryState {
    return { hasError: true };
  }

  render() {
    if (this.state.hasError) {
      return (
        <main className="min-h-screen w-full bg-[#0E1116] text-[#E8EAED] flex items-center justify-center px-6">
          <div className="text-center space-y-4">
            <h1 className="text-lg font-semibold">Erro inesperado</h1>
            <button
              type="button"
              onClick={() => window.location.reload()}
              className="min-h-[44px] rounded-2xl bg-[#6B9EFF] px-6 text-sm font-semibold text-[#0B1220]"
            >
              Recarregar
            </button>
          </div>
        </main>
      );
    }
    return this.props.children;
  }
}
