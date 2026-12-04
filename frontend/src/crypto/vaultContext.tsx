import React, { createContext, useCallback, useContext, useEffect, useState } from 'react';
import { apiFetch } from '../api/client';
import { DeviceKeyPublic } from '../types';
import {
  createRecoveryEnvelope,
  DeviceIdentity,
  EncryptedDeviceEnvelope,
  generateRecoveryPhrase,
  generateVaultRootKey,
  toB64,
  unlockRecoveryEnvelope,
  unwrapVaultKeyFromDevice,
  wrapVaultKeyForDevice,
} from './e2ee';
import {
  clearVaultKeyLocally,
  initializeNewVault,
  loadOrCreateDeviceIdentity,
  loadVaultKeyLocally,
  saveVaultKeyLocally,
} from './keyStore';

export type VaultStatus =
  | 'loading'
  | 'uninitialized'
  | 'pending_approval'
  | 'locked'
  | 'unlocked'
  | 'revoked';

interface VaultContextValue {
  status: VaultStatus;
  vrk: Uint8Array | null;
  keyVersion: number;
  identity: DeviceIdentity | null;
  keyDevices: DeviceKeyPublic[];
  hasRecovery: boolean;
  lastRecoveryPhrase: string | null;
  refreshVault: () => Promise<void>;
  initializeVault: () => Promise<string>;
  unlockWithRecovery: (phrase: string) => Promise<void>;
  approveDevice: (target: DeviceKeyPublic) => Promise<void>;
  revokeAndRotate: (targetDeviceId: string) => Promise<void>;
  lockVault: () => Promise<void>;
}

const VaultContext = createContext<VaultContextValue | null>(null);

export const VaultProvider: React.FC<{ userId: string | null; children: React.ReactNode }> = ({
  userId,
  children,
}) => {
  const [status, setStatus] = useState<VaultStatus>('loading');
  const [vrk, setVrk] = useState<Uint8Array | null>(null);
  const [keyVersion, setKeyVersion] = useState(1);
  const [identity, setIdentity] = useState<DeviceIdentity | null>(null);
  const [keyDevices, setKeyDevices] = useState<DeviceKeyPublic[]>([]);
  const [hasRecovery, setHasRecovery] = useState(false);
  const [lastRecoveryPhrase, setLastRecoveryPhrase] = useState<string | null>(null);

  const refreshVault = useCallback(async () => {
    if (!userId) {
      setStatus('locked');
      setVrk(null);
      return;
    }

    try {
      const id = await loadOrCreateDeviceIdentity();
      setIdentity(id);

      const keyStatus = await apiFetch<{
        vaultInitialized: boolean;
        currentKeyVersion: number;
        hasRecoveryEnvelope: boolean;
        devices: DeviceKeyPublic[];
      }>('/api/keys/status');

      setKeyDevices(keyStatus.devices);
      setHasRecovery(keyStatus.hasRecoveryEnvelope);
      setKeyVersion(keyStatus.currentKeyVersion || 1);

      const thisDev = keyStatus.devices.find((d) => d.deviceId === id.deviceId);
      if (thisDev?.status === 'revoked') {
        await clearVaultKeyLocally();
        setVrk(null);
        setStatus('revoked');
        return;
      }

      if (!keyStatus.vaultInitialized) {
        setStatus('uninitialized');
        return;
      }

      // Check local IndexedDB keystore first so unlocking with Recovery Key persists across refreshes
      // even if this browser is still marked pending_approval on the server.
      const local = await loadVaultKeyLocally();
      if (local && local.keyVersion >= (keyStatus.currentKeyVersion || 1)) {
        setVrk(local.vrk);
        setKeyVersion(local.keyVersion);
        setStatus('unlocked');
        return;
      }

      // Register this browser device as pending_approval if not yet registered
      if (!thisDev) {
        const regRes = await apiFetch<{
          device: DeviceKeyPublic;
          requiresApproval: boolean;
        }>('/api/keys/device/register', {
          method: 'POST',
          body: JSON.stringify({
            deviceId: id.deviceId,
            deviceName: `${navigator.platform || 'Web'} Browser`,
            deviceType: 'web',
            boxPublicKey: id.boxPublicKey,
            signPublicKey: id.signPublicKey,
            fingerprint: id.fingerprint,
          }),
        });
        setKeyDevices((prev) => [regRes.device, ...prev]);
        if (regRes.requiresApproval) {
          setStatus('pending_approval');
          return;
        }
      }

      if (thisDev?.status === 'pending_approval') {
        setStatus('pending_approval');
        return;
      }

      // Fetch encrypted envelope from server (wrapped for this device by an approving trusted device)
      try {
        const envRes = await apiFetch<{
          envelope: EncryptedDeviceEnvelope;
          senderBoxPublicKey: string;
          senderSignPublicKey: string;
        }>(`/api/keys/device/${encodeURIComponent(id.deviceId)}/envelope`);

        const unwrappedVrk = await unwrapVaultKeyFromDevice(
          envRes.envelope,
          id,
          envRes.senderBoxPublicKey,
          envRes.senderSignPublicKey
        );
        await saveVaultKeyLocally(unwrappedVrk, envRes.envelope.keyVersion);
        setVrk(unwrappedVrk);
        setKeyVersion(envRes.envelope.keyVersion);
        setStatus('unlocked');
      } catch {
        setVrk(null);
        setStatus('locked');
      }
    } catch {
      setStatus('locked');
    }
  }, [userId]);

  useEffect(() => {
    refreshVault();
  }, [refreshVault]);

  const initializeVault = useCallback(async () => {
    const id = identity || (await loadOrCreateDeviceIdentity());
    setIdentity(id);
    const { vrk: newVrk, keyVersion: ver } = await initializeNewVault();
    const phrase = await generateRecoveryPhrase();
    const recovery = await createRecoveryEnvelope(newVrk, phrase);

    await apiFetch('/api/keys/device/register', {
      method: 'POST',
      body: JSON.stringify({
        deviceId: id.deviceId,
        deviceName: `${navigator.platform || 'Web'} Browser`,
        deviceType: 'web',
        boxPublicKey: id.boxPublicKey,
        signPublicKey: id.signPublicKey,
        fingerprint: id.fingerprint,
        initializeVault: true,
        recoveryEnvelope: {
          saltB64: recovery.saltB64,
          wrappedVrk: recovery.wrappedVrk,
        },
      }),
    });

    setVrk(newVrk);
    setKeyVersion(ver);
    setHasRecovery(true);
    setLastRecoveryPhrase(phrase);
    setStatus('unlocked');
    await refreshVault();
    return phrase;
  }, [identity, refreshVault]);

  const unlockWithRecovery = useCallback(
    async (phrase: string) => {
      const rec = await apiFetch<{ saltB64: string; wrappedVrk: string; keyVersion: number }>('/api/keys/recovery');
      const unwrapped = await unlockRecoveryEnvelope(rec.wrappedVrk, rec.saltB64, phrase.trim());
      await saveVaultKeyLocally(unwrapped, rec.keyVersion || 1);
      setVrk(unwrapped);
      setKeyVersion(rec.keyVersion || 1);
      setStatus('unlocked');
    },
    []
  );

  const approveDevice = useCallback(
    async (target: DeviceKeyPublic) => {
      if (!vrk || !identity) throw new Error('Vault must be unlocked to approve devices');
      const envelope = await wrapVaultKeyForDevice(
        vrk,
        target.boxPublicKey,
        identity,
        target.deviceId,
        keyVersion
      );
      await apiFetch('/api/keys/device/approve', {
        method: 'POST',
        body: JSON.stringify({
          targetDeviceId: target.deviceId,
          approverDeviceId: identity.deviceId,
          envelope,
        }),
      });
      await refreshVault();
    },
    [vrk, identity, keyVersion, refreshVault]
  );

  const revokeAndRotate = useCallback(
    async (targetDeviceId: string) => {
      if (!vrk || !identity) throw new Error('Vault must be unlocked to rotate keys');
      await apiFetch(`/api/keys/device/${encodeURIComponent(targetDeviceId)}/revoke`, {
        method: 'POST',
      });

      const newVrk = await generateVaultRootKey();
      const newVersion = keyVersion + 1;

      const remainingTrusted = keyDevices.filter(
        (d) => d.status === 'trusted' && d.deviceId !== targetDeviceId
      );
      const envelopes = await Promise.all(
        remainingTrusted.map((d) =>
          wrapVaultKeyForDevice(newVrk, d.boxPublicKey, identity, d.deviceId, newVersion)
        )
      );

      await apiFetch('/api/keys/rotate', {
        method: 'POST',
        body: JSON.stringify({
          senderDeviceId: identity.deviceId,
          newKeyVersion: newVersion,
          envelopes,
        }),
      });

      await saveVaultKeyLocally(newVrk, newVersion);
      setVrk(newVrk);
      setKeyVersion(newVersion);
      await refreshVault();
    },
    [vrk, identity, keyVersion, keyDevices, refreshVault]
  );

  const lockVault = useCallback(async () => {
    await clearVaultKeyLocally();
    setVrk(null);
    setStatus('locked');
  }, []);

  return (
    <VaultContext.Provider
      value={{
        status,
        vrk,
        keyVersion,
        identity,
        keyDevices,
        hasRecovery,
        lastRecoveryPhrase,
        refreshVault,
        initializeVault,
        unlockWithRecovery,
        approveDevice,
        revokeAndRotate,
        lockVault,
      }}
    >
      {children}
    </VaultContext.Provider>
  );
};

export function useVault(): VaultContextValue {
  const ctx = useContext(VaultContext);
  if (!ctx) throw new Error('useVault must be used within VaultProvider');
  return ctx;
}

export { toB64 };
