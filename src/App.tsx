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
  collection,
  deleteDoc,
  doc,
  getDoc,
  getDocs,
  onSnapshot,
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

const ROOM_CODE_REGEX = /^[A-Za-z0-9_-]{6,32}$/;

interface IncomingMessageState {
  type: string;
  status: string;
  fromUid: string;
  toUid: string;
  messageText: string;
  offerSdp: string | null;
  answerSdp: string | null;
}

function resolveDisplayName(user: User): string {
  const trimmed = user.displayName?.trim();
  const base = trimmed || user.email?.split('@')[0]?.trim() || 'E';
  return base.slice(0, 40) || 'E';
}

async function upsertUserProfile(user: User, roomId?: string): Promise<void> {
  const userRef = doc(db, 'users', user.uid);
  const snap = await getDoc(userRef);
  const displayName = resolveDisplayName(user);
  const normalizedRoomId =
    roomId && ROOM_CODE_REGEX.test(roomId.trim()) ? roomId.trim() : undefined;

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

async function clearRoomSignalsBeforeUnpair(roomCode: string): Promise<void> {
  if (!ROOM_CODE_REGEX.test(roomCode)) return;

  for (const channel of ['call', 'screen']) {
    try {
      const candidatesSnap = await getDocs(
        collection(db, 'rooms', roomCode, 'signals', channel, 'candidates')
      );
      await Promise.allSettled(candidatesSnap.docs.map((d) => deleteDoc(d.ref)));
    } catch (err) {
      console.warn(`Cleanup candidates/${channel} skipped:`, err);
    }
  }

  await Promise.allSettled([
    deleteDoc(doc(db, 'rooms', roomCode, 'signals', 'call')),
    deleteDoc(doc(db, 'rooms', roomCode, 'signals', 'screen')),
    deleteDoc(doc(db, 'rooms', roomCode, 'signals', 'message')),
    deleteDoc(doc(db, 'rooms', roomCode, 'state', 'telemetry')),
  ]);
}

function AppContent() {
  const [authReady, setAuthReady] = useState(false);
  const [user, setUser] = useState<User | null>(null);
  const [stage, setStage] = useState<AppStage>('onboarding');
  const [pairingCode, setPairingCode] = useState('');
  const [hostName, setHostName] = useState('H');
  const [grantedPermissions, setGrantedPermissions] = useState<PermissionId[]>([]);
  const [incomingMessage, setIncomingMessage] = useState<IncomingMessageState | null>(null);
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
        setIncomingMessage(null);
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
        if (candidateRoom && ROOM_CODE_REGEX.test(candidateRoom)) {
          const roomSnap = await getDoc(doc(db, 'rooms', candidateRoom));
          if (roomSnap.exists()) {
            const roomData = roomSnap.data();
            const guestUid =
              typeof roomData.guestUid === 'string' ? roomData.guestUid.trim() : '';
            const status =
              typeof roomData.status === 'string' ? roomData.status.trim().toLowerCase() : '';
            if (guestUid === nextUser.uid && status !== 'waiting') {
              const restoredStage: AppStage =
                local.stage === 'locked' ? 'locked' : 'permissions';
              setPairingCode(candidateRoom);
              setHostName(
                typeof roomData.hostName === 'string' && roomData.hostName.trim()
                  ? roomData.hostName.trim()
                  : 'H'
              );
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

  // Listener da sala (detecta desvinculação iniciada por H) e mensagens (signals/message)
  useEffect(() => {
    if (!user || !pairingCode || !ROOM_CODE_REGEX.test(pairingCode)) {
      setIncomingMessage(null);
      return;
    }

    const unsubRoom = onSnapshot(
      doc(db, 'rooms', pairingCode),
      (snap) => {
        if (!snap.exists()) {
          savePersistedState({
            stage: 'onboarding',
            googleEmail: user.email ?? '',
            pairingCode: '',
            grantedPermissions: [],
          });
          setPairingCode('');
          setGrantedPermissions([]);
          setIncomingMessage(null);
          setStage('onboarding');
          setAuthError('O vínculo com H foi encerrado.');
          return;
        }
        const data = snap.data();
        const guestUid =
          typeof data.guestUid === 'string' ? data.guestUid.trim() : '';
        const status =
          typeof data.status === 'string' ? data.status.trim().toLowerCase() : '';
        if (!guestUid || guestUid !== user.uid || status === 'waiting') {
          savePersistedState({
            stage: 'onboarding',
            googleEmail: user.email ?? '',
            pairingCode: '',
            grantedPermissions: [],
          });
          setPairingCode('');
          setGrantedPermissions([]);
          setIncomingMessage(null);
          setStage('onboarding');
          setAuthError('O vínculo com H foi encerrado.');
          return;
        }
        if (typeof data.hostName === 'string' && data.hostName.trim()) {
          setHostName(data.hostName.trim());
        }
      },
      (err) => {
        console.warn('Room listener error:', err);
      }
    );

    const unsubMessage = onSnapshot(
      doc(db, 'rooms', pairingCode, 'signals', 'message'),
      (snap) => {
        if (!snap.exists()) {
          setIncomingMessage(null);
          return;
        }
        const data = snap.data();
        const type = typeof data.type === 'string' ? data.type : '';
        const status = typeof data.status === 'string' ? data.status : '';
        const fromUid = typeof data.fromUid === 'string' ? data.fromUid : '';
        const toUid = typeof data.toUid === 'string' ? data.toUid : '';
        const messageText =
          typeof data.messageText === 'string' ? data.messageText.trim() : '';

        if (
          type === 'screen_message' &&
          status === 'ringing' &&
          toUid === user.uid &&
          messageText.length > 0
        ) {
          setIncomingMessage({
            type,
            status,
            fromUid,
            toUid,
            messageText,
            offerSdp: typeof data.offerSdp === 'string' ? data.offerSdp : null,
            answerSdp: typeof data.answerSdp === 'string' ? data.answerSdp : null,
          });
        } else {
          setIncomingMessage(null);
        }
      },
      (err) => {
        console.warn('Message signal listener error:', err);
      }
    );

    return () => {
      unsubRoom();
      unsubMessage();
    };
  }, [user, pairingCode]);

  const handleAcknowledgeMessage = async () => {
    if (!incomingMessage || !pairingCode) return;
    const msg = incomingMessage;
    setIncomingMessage(null);
    try {
      await setDoc(doc(db, 'rooms', pairingCode, 'signals', 'message'), {
        type: msg.type,
        status: 'ended',
        fromUid: msg.fromUid,
        toUid: msg.toUid,
        messageText: msg.messageText.slice(0, 280),
        offerSdp: msg.offerSdp,
        answerSdp: msg.answerSdp,
        updatedAt: serverTimestamp(),
      });
    } catch (err) {
      console.warn('Failed acknowledging message:', err);
    }
  };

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
        const roomToClean = pairingCode.trim();
        if (roomToClean && ROOM_CODE_REGEX.test(roomToClean)) {
          await clearRoomSignalsBeforeUnpair(roomToClean);
          try {
            await updateDoc(doc(db, 'rooms', roomToClean), {
              guestUid: null,
              guestName: null,
              status: 'waiting',
              updatedAt: serverTimestamp(),
            });
          } catch (error) {
            console.warn('Room reset skipped/denied:', error);
          }
        }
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
      setPairingCode('');
      setIncomingMessage(null);
      await signOut(auth);
    } finally {
      setIsBusy(false);
    }
  };

  const handleSubmitCode = async (cleanCode: string) => {
    if (!user) return;
    const roomCode = cleanCode.trim().toUpperCase().replace(/[^A-Z0-9_-]/g, '');
    if (!ROOM_CODE_REGEX.test(roomCode)) {
      setAuthError('Código inválido (use de 6 a 32 caracteres).');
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

  let screenContent = (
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

  if (stage === 'locked') {
    screenContent = <LockedLoveScreen />;
  } else if (stage === 'permissions' && user) {
    screenContent = (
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
    <>
      {screenContent}
      {incomingMessage && (
        <div
          role="dialog"
          aria-modal="true"
          className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 px-5"
        >
          <div className="w-full max-w-md rounded-2xl border border-white/10 bg-[#161A22] p-6 text-[#E8EAED] shadow-2xl space-y-4">
            <h2 className="text-lg font-semibold">Mensagem de {hostName}</h2>
            <p className="text-base leading-relaxed whitespace-pre-wrap break-words text-[#E8EAED]/95">
              {incomingMessage.messageText}
            </p>
            <button
              type="button"
              onClick={() => void handleAcknowledgeMessage()}
              className="w-full min-h-[48px] rounded-xl bg-[#6B9EFF] hover:bg-[#82AEFF] text-[#0B1220] font-semibold transition-colors"
            >
              OK
            </button>
          </div>
        </div>
      )}
    </>
  );
}

export default function App() {
  return (
    <ErrorBoundary>
      <AppContent />
    </ErrorBoundary>
  );
}
