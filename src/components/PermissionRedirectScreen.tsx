import React, { useState } from 'react';
import { ArrowLeft, Check, X } from 'lucide-react';
import {
  PERMISSION_TARGETS,
  triggerNativeOrWebPermission,
} from '../lib/androidPermissions';
import { PermissionItem } from '../types/app';

interface PermissionRedirectScreenProps {
  permission: PermissionItem;
  onActivate: () => void;
  onBack: () => void;
}

export const PermissionRedirectScreen: React.FC<
  PermissionRedirectScreenProps
> = ({ permission, onActivate, onBack }) => {
  const [activated, setActivated] = useState(false);
  const [isProcessing, setIsProcessing] = useState(false);
  const target = PERMISSION_TARGETS[permission.id];

  const handleToggle = async () => {
    if (activated || isProcessing) return;
    setIsProcessing(true);
    await triggerNativeOrWebPermission(permission.id);
    setActivated(true);
    setIsProcessing(false);
    window.setTimeout(() => {
      onActivate();
    }, 220);
  };

  return (
    <div className="min-h-screen bg-[#0E1116] text-[#E8EAED] flex flex-col">
      <header className="mx-auto w-full max-w-xl px-5 pt-6 pb-4 flex items-center gap-3">
        <button
          type="button"
          onClick={onBack}
          aria-label="Voltar"
          className="flex h-11 w-11 shrink-0 items-center justify-center rounded-xl border border-white/10 bg-[#161A22] text-[#E8EAED] hover:bg-[#1E2430] transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6B9EFF]"
        >
          <ArrowLeft className="h-5 w-5" aria-hidden="true" />
        </button>
        <h1 className="text-lg font-semibold text-[#E8EAED] truncate">
          {permission.title}
        </h1>
      </header>

      <main className="flex-1 mx-auto w-full max-w-xl px-5 pt-2 pb-10">
        <div className="w-full rounded-2xl border border-white/[0.08] bg-[#161A22] px-4 py-4 flex items-center justify-between gap-4">
          <span className="text-[15px] font-medium text-[#E8EAED]">
            {target.settingLabel}
          </span>

          <button
            type="button"
            role="switch"
            aria-checked={activated}
            disabled={activated || isProcessing}
            aria-label={target.settingLabel}
            onClick={() => void handleToggle()}
            className={`relative inline-flex h-8 w-14 shrink-0 items-center rounded-full border transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6B9EFF] focus-visible:ring-offset-2 focus-visible:ring-offset-[#0E1116] ${
              activated
                ? 'border-[#34A853] bg-[#34A853] cursor-default'
                : 'border-white/15 bg-[#232834] cursor-pointer hover:border-white/25'
            }`}
          >
            <span
              className={`inline-flex h-6 w-6 transform items-center justify-center rounded-full bg-white transition-transform duration-150 ${
                activated ? 'translate-x-7' : 'translate-x-1'
              }`}
            >
              {activated ? (
                <Check
                  className="h-3.5 w-3.5 text-[#1E7E34] stroke-[2.5]"
                  aria-hidden="true"
                />
              ) : (
                <X
                  className="h-3.5 w-3.5 text-[#DC2626] stroke-[2.5]"
                  aria-hidden="true"
                />
              )}
            </span>
          </button>
        </div>
      </main>
    </div>
  );
};
