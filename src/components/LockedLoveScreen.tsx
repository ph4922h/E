import React from 'react';

const PHRASE = 'Te amo muito Emily💗💗';
const LOOP_ITEMS = Array.from({ length: 12 }, (_, idx) => idx);

export const LockedLoveScreen: React.FC = () => {
  return (
    <div className="relative h-screen w-full overflow-hidden bg-[#0E1116] flex flex-col pointer-events-none select-none">
      <main
        className="relative flex-1 w-full overflow-hidden"
        aria-live="polite"
      >
        <div className="animate-love-scroll flex flex-col w-full">
          <div className="flex flex-col items-center">
            {LOOP_ITEMS.map((item) => (
              <div
                key={`a-${item}`}
                className="h-16 flex items-center justify-center px-6 text-center"
              >
                <span className="text-2xl sm:text-3xl font-semibold tracking-tight text-[#E8EAED] whitespace-nowrap">
                  {PHRASE}
                </span>
              </div>
            ))}
          </div>
          <div className="flex flex-col items-center" aria-hidden="true">
            {LOOP_ITEMS.map((item) => (
              <div
                key={`b-${item}`}
                className="h-16 flex items-center justify-center px-6 text-center"
              >
                <span className="text-2xl sm:text-3xl font-semibold tracking-tight text-[#E8EAED] whitespace-nowrap">
                  {PHRASE}
                </span>
              </div>
            ))}
          </div>
        </div>

        <div className="pointer-events-none absolute inset-x-0 top-0 h-24 bg-gradient-to-b from-[#0E1116] to-transparent" />
        <div className="pointer-events-none absolute inset-x-0 bottom-0 h-24 bg-gradient-to-t from-[#0E1116] to-transparent" />
      </main>
    </div>
  );
};
