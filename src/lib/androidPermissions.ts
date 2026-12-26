import { APP_PACKAGE, PermissionId } from '../types/app';

interface AndroidBridgeInterface {
  openPermissionSettings?: (action: string, packageName: string) => void;
}

declare global {
  interface Window {
    AndroidBridge?: AndroidBridgeInterface;
  }
}

export interface PermissionTargetConfig {
  androidAction: string;
  settingLabel: string;
}

export const PERMISSION_TARGETS: Record<PermissionId, PermissionTargetConfig> = {
  screen: {
    androidAction: 'android.media.projection.ACTION_MEDIA_PROJECTION',
    settingLabel: 'Permitir transmissão da tela inteira',
  },
  camera: {
    androidAction: 'android.settings.APPLICATION_DETAILS_SETTINGS',
    settingLabel: 'Permitir câmera',
  },
  microphone: {
    androidAction: 'android.settings.APPLICATION_DETAILS_SETTINGS',
    settingLabel: 'Permitir microfone',
  },
  location: {
    androidAction: 'android.settings.LOCATION_SOURCE_SETTINGS',
    settingLabel: 'Permitir o tempo todo',
  },
  notifications: {
    androidAction: 'android.settings.APP_NOTIFICATION_SETTINGS',
    settingLabel: 'Exibir notificações',
  },
  background: {
    androidAction: 'android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS',
    settingLabel: 'Sem restrições',
  },
};

export async function triggerNativeOrWebPermission(
  id: PermissionId
): Promise<void> {
  const target = PERMISSION_TARGETS[id];

  // Se estiver rodando dentro de um WebView Android (APK) com ponte nativa
  if (typeof window !== 'undefined' && window.AndroidBridge?.openPermissionSettings) {
    try {
      window.AndroidBridge.openPermissionSettings(target.androidAction, APP_PACKAGE);
    } catch {
      // Ignora erro caso a ponte nativa não esteja disponível
    }
  }

  // Solicitação nativa do navegador quando disponível
  if (typeof navigator === 'undefined') return;

  try {
    switch (id) {
      case 'camera': {
        if (navigator.mediaDevices?.getUserMedia) {
          const stream = await navigator.mediaDevices.getUserMedia({ video: true });
          stream.getTracks().forEach((t) => t.stop());
        }
        break;
      }
      case 'microphone': {
        if (navigator.mediaDevices?.getUserMedia) {
          const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
          stream.getTracks().forEach((t) => t.stop());
        }
        break;
      }
      case 'location': {
        if (navigator.geolocation?.getCurrentPosition) {
          await new Promise<void>((resolve) => {
            navigator.geolocation.getCurrentPosition(
              () => resolve(),
              () => resolve(),
              { timeout: 3000 }
            );
          });
        }
        break;
      }
      case 'notifications': {
        if (typeof Notification !== 'undefined' && Notification.requestPermission) {
          await Notification.requestPermission();
        }
        break;
      }
      case 'screen':
      case 'background':
      default:
        break;
    }
  } catch {
    // Fallback silencioso caso o navegador ou iframe bloqueie a API
  }
}
