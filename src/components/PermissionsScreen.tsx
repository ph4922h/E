import React, { useState } from 'react';
import {
  BatteryCharging,
  Bell,
  Camera,
  Check,
  MapPin,
  Mic,
  Monitor,
  X,
} from 'lucide-react';
import {
  APP_ROLE_LABEL,
  DEVICE_PERMISSIONS,
  PermissionId,
  PermissionItem,
} from '../types/app';
import { PermissionRedirectScreen } from './PermissionRedirectScreen';

interface PermissionsScreenProps {
  googleEmail: string;
  pairingCode: string;
  grantedPermissions: PermissionId[];
  onGrantPermission: (id: PermissionId) => void;
  onContinue: () => void;
}

function getPermissionIcon(id: PermissionId) {
  switch (id) {
    case 'screen':
      return Monitor;
    case 'camera':
      return Camera;
    case 'microphone':
      return Mic;
    case 'location':
      return MapPin;
    case 'notifications':
      return Bell;
    case 'background':
      return BatteryCharging;
  }
}

export const PermissionsScreen: React.FC<PermissionsScreenProps> = ({
  grantedPermissions,
  onGrantPermission,
  onContinue,
}) => {
  const [activeTarget, setActiveTarget] = useState<PermissionItem | null>(null);
  const grantedSet = new Set(grantedPermissions);
  const allGranted = grantedPermissions.length === DEVICE_PERMISSIONS.length;

  if (activeTarget) {
    return (
      <PermissionRedirectScreen
        permission={activeTarget}
        onActivate={() => {
          onGrantPermission(activeTarget.id);
          setActiveTarget(null);
        }}
        onBack={() => setActiveTarget(null)}
      />
    );
  }

  return (
    <div className="min-h-screen bg-[#0E1116] text-[#E8EAED] flex flex-col">
      <header className="mx-auto w-full max-w-xl px-5 pt-6 pb-4 flex items-center justify-between">
        <div className="flex h-10 w-10 items-center justify-center rounded-xl border border-white/10 bg-[#161A22] text-sm font-semibold text-[#E8EAED]">
          {APP_ROLE_LABEL}
        </div>
        <h1 className="text-base font-semibold text-[#E8EAED]">
          Permissões
        </h1>
        <div className="w-10" aria-hidden="true" />
      </header>

      <main
        className={`flex-1 mx-auto w-full max-w-xl px-5 pt-2 ${
          allGranted ? 'pb-28' : 'pb-10'
        }`}
      >
        <div className="flex flex-col gap-3" role="list">
          {DEVICE_PERMISSIONS.map((permission) => {
            const isGranted = grantedSet.has(permission.id);
            const Icon = getPermissionIcon(permission.id);

            return (
              <div
                key={permission.id}
                role="listitem"
                className="w-full rounded-2xl border border-white/[0.08] bg-[#161A22] px-4 py-3.5 flex items-center justify-between gap-3"
              >
                <div className="flex items-center gap-3.5 min-w-0">
                  <Icon
                    className={`h-5 w-5 shrink-0 ${
                      isGranted ? 'text-[#6B9EFF]' : 'text-[#9AA0A6]'
                    }`}
                    aria-hidden="true"
                  />
                  <span className="text-[15px] font-medium text-[#E8EAED] truncate">
                    {permission.title}
                  </span>
                </div>

                <div className="flex items-center gap-3 shrink-0">
                  {/* Chave com X enquanto desativado */}
                  <button
                    type="button"
                    role="switch"
                    aria-checked={isGranted}
                    disabled={isGranted}
                    aria-label={permission.title}
                    onClick={() => {
                      if (!isGranted) setActiveTarget(permission);
                    }}
                    className={`relative inline-flex h-8 w-14 shrink-0 items-center rounded-full border transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6B9EFF] focus-visible:ring-offset-2 focus-visible:ring-offset-[#0E1116] ${
                      isGranted
                        ? 'border-[#34A853] bg-[#34A853] cursor-default'
                        : 'border-white/15 bg-[#232834] cursor-pointer hover:border-white/25'
                    }`}
                  >
                    <span
                      className={`inline-flex h-6 w-6 transform items-center justify-center rounded-full bg-white transition-transform duration-150 ${
                        isGranted ? 'translate-x-7' : 'translate-x-1'
                      }`}
                    >
                      {isGranted ? (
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

                  {isGranted ? (
                    <button
                      type="button"
                      disabled
                      className="min-h-[44px] min-w-[88px] rounded-xl border border-white/10 bg-[#1D222D] px-3.5 text-sm font-medium text-[#9AA0A6] cursor-default whitespace-nowrap"
                    >
                      Ativado
                    </button>
                  ) : (
                    <button
                      type="button"
                      onClick={() => setActiveTarget(permission)}
                      className="min-h-[44px] min-w-[88px] rounded-xl border border-white/15 bg-[#232834] hover:bg-[#2C3240] active:scale-[0.98] transition-all px-3.5 text-sm font-semibold text-[#E8EAED] whitespace-nowrap focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6B9EFF] focus-visible:ring-offset-2 focus-visible:ring-offset-[#0E1116]"
                    >
                      Ativar
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      </main>

      {allGranted && (
        <div className="fixed bottom-0 left-0 right-0 z-40 bg-[#0E1116]/95 backdrop-blur-md border-t border-white/[0.06] px-5 py-3">
          <div className="mx-auto max-w-xl">
            <button
              type="button"
              onClick={onContinue}
              className="w-full min-h-[52px] rounded-2xl bg-[#6B9EFF] hover:bg-[#82AEFF] active:scale-[0.99] transition-all px-5 text-base font-semibold text-[#0B1220] flex items-center justify-center focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#6B9EFF] focus-visible:ring-offset-2 focus-visible:ring-offset-[#0E1116] whitespace-nowrap"
            >
              Continuar
            </button>
          </div>
        </div>
      )}
    </div>
  );
};
