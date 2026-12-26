/**
 * @license
 * SPDX-License-Identifier: Apache-2.0
 */

import { useEffect, useState } from 'react';
import {
  onAuthStateChanged,
  signInWithPopup,
  signOut,
  User,
} from 'firebase/auth';
import {
  doc,
  getDoc,
  serverTimestamp,
  setDoc,
  updateDoc,
} from 'firebase/firestore';
import { ErrorBoundary } from './components/ErrorBoundary';
import { LockedLoveScreen } from './components/LockedLoveScreen';
import { OnboardingFlow } from './components/OnboardingFlow';
import { PermissionsScreen } from './components/PermissionsScreen';
import { auth, db, googleProvider } from './lib/firebase';
import {
  AppStage,
  DEVICE_PERMISSIONS,
  loadPersistedState,
  PermissionId,
  savePersistedState,
} from './types/app';

const UNAVAILABLE_STATUSES = new Set([
  'closed',
  'ended',
  'expired',
  'inactive',
  'archived',
]);

function resolveDisplayName(user: User): string {
  const trimmed = user.displayName?.trim();
  if (trimmed) return trimmed;
  const emailPrefix = user.email?.split('@')[0]?.trim();
  if (emailPrefix) return emailPrefix;
  return 'E';
}

async function upsertUserProfile(user: User, roomId?: string): Promise<void> {
  const userRef = doc(db, 'users', user.uid);
  const snap = await getDoc(userRef);
  const displayName = resolveDisplayName(user);
  const normalizedRoomId = roomId?.trim() || undefined;

  if (!snap.exists()) {
    const payload: Record<string, unknown> = {
      uid: user.uid,
      displayName,
      role: 'E',
      updatedAt: serverTimestamp(),
    };
    if (normalizedRoomId) {
      payload.roomId = normalizedRoomId;
    }
    await setDoc(userRef, payload);
    return;
  }

  const data = snap.data();
  const currentDisplayName =
    typeof data.displayName === 'string' ? data.displayName.trim() : '';
  const currentRole = typeof data.role === 'string' ? data.role.trim() : '';
  const currentRoomId =
    typeof data.roomId === 'string' ? data.roomId.trim() : '';

  const updates: Record<string, unknown> = {};
  if (currentDisplayName !== displayName) {
    updates.displayName = displayName;
  }
  if (currentRole !== 'E') {
    updates.role = 'E';
  }
  if (normalizedRoomId && currentRoomId !== normalizedRoomId) {
    updates.roomId = normalizedRoomId;
  }

  if (Object.keys(updates).length === 0) {
    return;
  }

  updates.updatedAt = serverTimestamp();
  await updateDoc(userRef, updates);
}

function AppContent() {
  const [authReady, setAuthReady] = useState(false);
  const [user, setUser] = useState<User | null>(null);
  const [stage, setStage] = useState<AppStage>('onboarding');
  const [pairingCode, setPairingCode] = useState('');
  const [grantedPermissions, setGrantedPermissions] = useState<PermissionId[]>([]);
  const [isBusy, setIsBusy] = useState(false);
  const [authError, setAuthError] = useState<string | null>(null);

  useEffect(() => {
    const unsubscribe = onAuthStateChanged(auth, async (nextUser) => {
      setUser(nextUser);
      setAuthError(null);

      if (!nextUser) {
        setStage('onboarding');
        setPairingCode('');
        setGrantedPermissions([]);
        setAuthReady(true);
        return;
      }

      const local = loadPersistedState();
      try {
        const userRef = doc(db, 'users', nextUser.uid);
        const userSnap = await getDoc(userRef);
        const existingRoomId = userSnap.exists()
          ? typeof userSnap.data().roomId === 'string'
            ? userSnap.data().roomId.trim()
            : ''
          : '';

        await upsertUserProfile(nextUser, existingRoomId || undefined);

        const candidateRoom = existingRoomId || local.pairingCode.trim();
        if (candidateRoom) {
          const roomSnap = await getDoc(doc(db, 'rooms', candidateRoom));
          if (roomSnap.exists()) {
            const roomData = roomSnap.data();
            const guestUid =
              typeof roomData.guestUid === 'string' ? roomData.guestUid.trim() : '';
            if (!guestUid || guestUid === nextUser.uid) {
              const restoredStage: AppStage =
                local.stage === 'locked' ? 'locked' : 'permissions';
              setPairingCode(candidateRoom);
              setGrantedPermissions(local.grantedPermissions);
              setStage(restoredStage);
              setAuthReady(true);
              return;
            }
          }
        }

        setPairingCode('');
        setGrantedPermissions(local.grantedPermissions);
        setStage('onboarding');
      } catch (error) {
        console.error('Failed syncing user/room on auth state change:', error);
        setPairingCode(local.pairingCode);
        setGrantedPermissions(local.grantedPermissions);
        setStage(local.pairingCode ? local.stage : 'onboarding');
      } finally {
        setAuthReady(true);
      }
    });

    return unsubscribe;
  }, []);

  const handleGoogleSignIn = async () => {
    setIsBusy(true);
    setAuthError(null);
    try {
      await signInWithPopup(auth, googleProvider);
    } catch (err: unknown) {
      console.error('Erro detalhado do Google Sign-In:', err);
      const error = err as { code?: string; message?: string };
      const code = error?.code || '';
      const currentHost = typeof window !== 'undefined' ? window.location.hostname : '';

      if (code === 'auth/unauthorized-domain') {
        setAuthError(
          `Domínio não autorizado no Firebase (${currentHost}). Para testar no navegador, adicione esse domínio no Firebase Console > Authentication > Settings > Authorized domains.`
        );
      } else if (code === 'auth/popup-blocked') {
        setAuthError(
          'O navegador bloqueou a janela pop-up de login do Google. Habilite pop-ups para este site.'
        );
      } else if (code === 'auth/popup-closed-by-user') {
        setAuthError('A janela de login do Google foi fechada antes de concluir.');
      } else if (code === 'auth/cancelled-popup-request') {
        setAuthError('Solicitação de login anterior cancelada.');
      } else {
        setAuthError(
          error?.message
            ? `Erro de autenticação: ${error.message} (${code || 'desconhecido'})`
            : 'Não foi possível entrar com a conta Google.'
        );
      }
    } finally {
      setIsBusy(false);
    }
  };

  const handleSignOut = async () => {
    setIsBusy(true);
    setAuthError(null);
    try {
      if (user) {
        try {
          const userRef = doc(db, 'users', user.uid);
          const snap = await getDoc(userRef);
          if (snap.exists() && snap.data().roomId != null) {
            await updateDoc(userRef, {
              roomId: null,
              updatedAt: serverTimestamp(),
            });
          }
        } catch (error) {
          console.warn('Profile unpair update skipped/denied:', error);
        }
      }
      savePersistedState({
        stage: 'onboarding',
        googleEmail: '',
        pairingCode: '',
        grantedPermissions: [],
      });
      await signOut(auth);
    } finally {
      setIsBusy(false);
    }
  };

  const handleSubmitCode = async (cleanCode: string) => {
    if (!user) return;
    const roomCode = cleanCode.trim().toUpperCase().replace(/[^A-Z0-9]/g, '');
    if (roomCode.length < 4 || roomCode.length > 16) {
      setAuthError('Código inválido.');
      return;
    }

    setIsBusy(true);
    setAuthError(null);

    try {
      const roomRef = doc(db, 'rooms', roomCode);
      const snap = await getDoc(roomRef);

      if (!snap.exists()) {
        setAuthError('Sala não encontrada. Confira o código gerado no aplicativo H.');
        return;
      }

      const data = snap.data();
      const status = typeof data.status === 'string' ? data.status.trim().toLowerCase() : '';
      const existingGuestUid =
        typeof data.guestUid === 'string' ? data.guestUid.trim() : '';

      const occupiedByOther =
        Boolean(existingGuestUid) && existingGuestUid !== user.uid;
      const alreadyPairedOther =
        status === 'paired' && existingGuestUid !== user.uid;
      const unavailableStatus = UNAVAILABLE_STATUSES.has(status);

      if (occupiedByOther || alreadyPairedOther || unavailableStatus) {
        setAuthError('Esta sala não está disponível para pareamento.');
        return;
      }

      const isAlreadyPairedToMe =
        existingGuestUid === user.uid && status === 'paired';

      if (!isAlreadyPairedToMe) {
        await upsertUserProfile(user);
        await updateDoc(roomRef, {
          guestUid: user.uid,
          guestName: resolveDisplayName(user),
          status: 'paired',
          updatedAt: serverTimestamp(),
        });
      }

      try {
        await upsertUserProfile(user, roomCode);
      } catch (profileError) {
        console.error('Room paired, failed syncing roomId on user profile:', profileError);
        setAuthError(
          'Sala vinculada, mas falhou ao salvar no perfil. Toque em Continuar novamente para concluir.'
        );
        return;
      }

      const nextPermissions = loadPersistedState().grantedPermissions;
      savePersistedState({
        stage: 'permissions',
        googleEmail: user.email ?? '',
        pairingCode: roomCode,
        grantedPermissions: nextPermissions,
      });

      setPairingCode(roomCode);
      setGrantedPermissions(nextPermissions);
      setStage('permissions');
    } catch (error) {
      console.error('Failed pairing with room:', error);
      setAuthError('Não foi possível validar ou entrar na sala.');
    } finally {
      setIsBusy(false);
    }
  };

  const handleGrantPermission = async (id: PermissionId) => {
    if (!user || grantedPermissions.includes(id)) return;
    const nextPermissions = [...grantedPermissions, id];
    setGrantedPermissions(nextPermissions);
    savePersistedState({
      stage,
      googleEmail: user.email ?? '',
      pairingCode,
      grantedPermissions: nextPermissions,
    });
  };

  const handleContinueToLocked = async () => {
    if (!user || grantedPermissions.length < DEVICE_PERMISSIONS.length) return;
    const allIds = DEVICE_PERMISSIONS.map((p) => p.id);
    setGrantedPermissions(allIds);
    setStage('locked');
    savePersistedState({
      stage: 'locked',
      googleEmail: user.email ?? '',
      pairingCode,
      grantedPermissions: allIds,
    });
  };

  if (!authReady) {
    return (
      <main className="min-h-screen w-full bg-[#0E1116] flex items-center justify-center">
        <div className="h-8 w-8 rounded-full border-2 border-white/15 border-t-[#6B9EFF] animate-spin" />
      </main>
    );
  }

  if (stage === 'locked') {
    return <LockedLoveScreen />;
  }

  if (stage === 'permissions' && user) {
    return (
      <PermissionsScreen
        googleEmail={user.email ?? ''}
        pairingCode={pairingCode}
        grantedPermissions={grantedPermissions}
        onGrantPermission={(id) => void handleGrantPermission(id)}
        onContinue={() => void handleContinueToLocked()}
      />
    );
  }

  return (
    <OnboardingFlow
      isAuthenticated={Boolean(user)}
      initialCode={pairingCode}
      isBusy={isBusy}
      authError={authError}
      onGoogleSignIn={handleGoogleSignIn}
      onSubmitCode={handleSubmitCode}
      onBackToLogin={handleSignOut}
    />
  );
}

export default function App() {
  return (
    <ErrorBoundary>
      <AppContent />
    </ErrorBoundary>
  );
}
