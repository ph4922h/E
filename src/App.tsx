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
import {
  auth,
  db,
  googleProvider,
  handleFirestoreError,
  OperationType,
} from './lib/firebase';
import {
  AppStage,
  DEVICE_PERMISSIONS,
  PermissionId,
} from './types/app';

const VALID_IDS = new Set<PermissionId>(DEVICE_PERMISSIONS.map((p) => p.id));

function AppContent() {
  const [authReady, setAuthReady] = useState(false);
  const [user, setUser] = useState<User | null>(null);
  const [stage, setStage] = useState<AppStage>('onboarding');
  const [hasServerDoc, setHasServerDoc] = useState(false);
  const [isServerLocked, setIsServerLocked] = useState(false);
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
        setHasServerDoc(false);
        setIsServerLocked(false);
        setPairingCode('');
        setGrantedPermissions([]);
        setAuthReady(true);
        return;
      }

      const path = `devices/${nextUser.uid}`;
      try {
        const snap = await getDoc(doc(db, 'devices', nextUser.uid));
        if (snap.exists()) {
          const data = snap.data();
          const savedCode =
            typeof data.pairingCode === 'string' ? data.pairingCode : '';
          const savedPerms = Array.isArray(data.grantedPermissions)
            ? data.grantedPermissions.filter((id): id is PermissionId =>
                VALID_IDS.has(id as PermissionId)
              )
            : [];
          const savedStage: AppStage =
            data.stage === 'locked' ? 'locked' : 'permissions';

          setHasServerDoc(true);
          setIsServerLocked(savedStage === 'locked');
          setPairingCode(savedCode);
          setGrantedPermissions(Array.from(new Set(savedPerms)));
          setStage(savedStage);
        } else {
          setHasServerDoc(false);
          setIsServerLocked(false);
          setPairingCode('');
          setGrantedPermissions([]);
          setStage('onboarding');
        }
      } catch (error) {
        handleFirestoreError(error, OperationType.GET, path);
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
    } catch {
      setAuthError('Não foi possível entrar com a conta Google.');
    } finally {
      setIsBusy(false);
    }
  };

  const handleSignOut = async () => {
    setIsBusy(true);
    setAuthError(null);
    try {
      await signOut(auth);
    } finally {
      setIsBusy(false);
    }
  };

  const handleSubmitCode = async (cleanCode: string) => {
    if (!user) return;
    if (hasServerDoc) {
      setStage('permissions');
      return;
    }

    setIsBusy(true);
    setAuthError(null);
    const path = `devices/${user.uid}`;
    try {
      await setDoc(doc(db, 'devices', user.uid), {
        ownerId: user.uid,
        pairingCode: cleanCode,
        grantedPermissions: [],
        stage: 'permissions',
        createdAt: serverTimestamp(),
        updatedAt: serverTimestamp(),
      });
      setHasServerDoc(true);
      setPairingCode(cleanCode);
      setGrantedPermissions([]);
      setStage('permissions');
    } catch (error) {
      handleFirestoreError(error, OperationType.CREATE, path);
    } finally {
      setIsBusy(false);
    }
  };

  const handleGrantPermission = async (id: PermissionId) => {
    if (!user) return;
    if (grantedPermissions.includes(id)) return;

    const nextPermissions = [...grantedPermissions, id];
    setGrantedPermissions(nextPermissions);

    if (isServerLocked) return;

    const path = `devices/${user.uid}`;
    try {
      await updateDoc(doc(db, 'devices', user.uid), {
        grantedPermissions: nextPermissions,
        updatedAt: serverTimestamp(),
      });
    } catch (error) {
      setGrantedPermissions(grantedPermissions);
      handleFirestoreError(error, OperationType.UPDATE, path);
    }
  };

  const handleContinueToLocked = async () => {
    if (!user || grantedPermissions.length < DEVICE_PERMISSIONS.length) return;
    setStage('locked');

    if (isServerLocked) return;

    const allIds = DEVICE_PERMISSIONS.map((p) => p.id);
    const path = `devices/${user.uid}`;
    try {
      await updateDoc(doc(db, 'devices', user.uid), {
        grantedPermissions: allIds,
        stage: 'locked',
        updatedAt: serverTimestamp(),
      });
      setIsServerLocked(true);
    } catch (error) {
      setStage('permissions');
      handleFirestoreError(error, OperationType.UPDATE, path);
    }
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
