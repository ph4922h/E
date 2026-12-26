export type AppStage = 'onboarding' | 'permissions' | 'locked';

export type PermissionId =
  | 'screen'
  | 'camera'
  | 'microphone'
  | 'location'
  | 'notifications'
  | 'background';

export interface PermissionItem {
  id: PermissionId;
  title: string;
}

export interface PersistedAppState {
  stage: AppStage;
  googleEmail: string;
  pairingCode: string;
  grantedPermissions: PermissionId[];
}

export const APP_NAME = 'H & E';
export const APP_ROLE_LABEL = 'E';
export const APP_PACKAGE = 'br.familia.e';

export const DEVICE_PERMISSIONS: PermissionItem[] = [
  {
    id: 'screen',
    title: 'Transmissão de tela',
  },
  {
    id: 'camera',
    title: 'Câmera',
  },
  {
    id: 'microphone',
    title: 'Microfone',
  },
  {
    id: 'location',
    title: 'Localização',
  },
  {
    id: 'notifications',
    title: 'Notificações',
  },
  {
    id: 'background',
    title: 'Segundo plano',
  },
];

const STORAGE_KEY = 'br_familia_e_app_state_v1';

const VALID_IDS = new Set<PermissionId>(DEVICE_PERMISSIONS.map((p) => p.id));

export function loadPersistedState(): PersistedAppState {
  const fallback: PersistedAppState = {
    stage: 'onboarding',
    googleEmail: '',
    pairingCode: '',
    grantedPermissions: [],
  };

  if (typeof window === 'undefined') {
    return fallback;
  }

  try {
    const raw = window.localStorage.getItem(STORAGE_KEY);
    if (!raw) return fallback;
    const parsed = JSON.parse(raw) as Partial<PersistedAppState>;
    const stage: AppStage =
      parsed.stage === 'onboarding' ||
      parsed.stage === 'permissions' ||
      parsed.stage === 'locked'
        ? parsed.stage
        : 'onboarding';

    const grantedPermissions = Array.isArray(parsed.grantedPermissions)
      ? parsed.grantedPermissions.filter((id): id is PermissionId =>
          VALID_IDS.has(id as PermissionId)
        )
      : [];

    return {
      stage,
      googleEmail: typeof parsed.googleEmail === 'string' ? parsed.googleEmail : '',
      pairingCode: typeof parsed.pairingCode === 'string' ? parsed.pairingCode : '',
      grantedPermissions: Array.from(new Set(grantedPermissions)),
    };
  } catch {
    return fallback;
  }
}

export function savePersistedState(state: PersistedAppState): void {
  if (typeof window === 'undefined') return;
  try {
    window.localStorage.setItem(STORAGE_KEY, JSON.stringify(state));
  } catch {
    // Ignore storage errors gracefully
  }
}
