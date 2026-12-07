import React, { createContext, useCallback, useContext, useEffect, useState } from 'react';
import { apiFetch } from '../api/client';
import { DeviceKeyPublic, EncryptionMetadataResponse, EnrolledDeviceMetadataDto, FileEntry } from '../types';
import {
  categoryToVaultType,
  createArkPasswordBackup,
  createArkRecoverySecretBackup,
  createMasterRsaLock,
  createRecoveryEnvelope,
  DEFAULT_VAULT_CATEGORIES,
  defaultVaultIdForType,
  DeviceIdentity,
  E2EE_VERSION_V3,
  EncryptedDeviceEnvelope,
  fromB64,
  generateRandomKey256,
  generateRecoveryPhrase,
  generateRecoverySecret256,
  generateVaultRootKey,
  MasterLockBundle,
  toB64,
  unlockArkWithPassword,
  unlockArkWithRecoverySecret,
  unlockMasterRsaLock,
  unlockRecoveryEnvelope,
  unwrapFileKey,
  unwrapV3SyncEnvelopeFromDevice,
  unwrapVaultKeyFromDevice,
  unwrapVaultKeyWithArk,
  wrapFekWithVaultKey,
  wrapV3SyncEnvelopeForDevice,
  wrapVaultKeyForDevice,
  wrapVaultKeyWithArk,
  zeroizeBytes,
} from './e2ee';
import {
  clearPendingMasterPacket,
  clearVaultKeyLocally,
  initializeNewVault,
  loadHierarchyLocally,
  loadMasterLockLocally,
  loadOrCreateDeviceIdentity,
  loadOrCreateDeviceRsaKeypair,
  loadPendingMasterPacket,
  loadVaultKeyLocally,
  rsaUnwrapHybridLocally,
  rsaWrapHybridForDevice,
  saveHierarchyLocally,
  saveMasterLockLocally,
  savePendingMasterPacket,
  saveVaultKeyLocally,
  StoredHierarchyState,
  StoredVaultKeyEntry,
} from './keyStore';

export type VaultStatus =
  | 'loading'
  | 'uninitialized'
  | 'pending_approval'
  | 'awaiting_master_password'
  | 'locked'
  | 'unlocked'
  | 'revoked';

export interface ActiveCategoryVault {
  vaultId: string;
  vaultType: string;
  keyVersion: number;
  vaultKey: Uint8Array;
}

interface VaultContextValue {
  userId: string | null;
  status: VaultStatus;
  vrk: Uint8Array | null;
  keyVersion: number;
  identity: DeviceIdentity | null;
  keyDevices: DeviceKeyPublic[];
  hasRecovery: boolean;
  lastRecoveryPhrase: string | null;
  // Hierarchical ARK + Vault Keys (e2ee-v3)
  hierarchyInitialized: boolean;
  hasMasterLock: boolean;
  arkVersion: number;
  encryptionMeta: EncryptionMetadataResponse | null;
  lastRecoverySecret: string | null;
  getActiveVaultForCategory: (mimeCategory: string) => ActiveCategoryVault | null;
  getVaultKeyById: (vaultId: string, version?: number) => Uint8Array | null;
  refreshVault: () => Promise<void>;
  initializeMasterVault: (masterPassword: string) => Promise<string>;
  unlockWithMasterPassword: (masterPassword: string) => Promise<void>;
  initializeVault: () => Promise<string>;
  initializeHierarchy: (recoveryPassword?: string) => Promise<string>;
  setupPasswordRecovery: (password: string) => Promise<void>;
  regenerateRecoverySecret: () => Promise<string>;
  unlockWithRecovery: (phrase: string) => Promise<void>;
  unlockHierarchyWithSecret: (secretB64: string) => Promise<void>;
  unlockHierarchyWithPassword: (password: string) => Promise<void>;
  approveDevice: (target: DeviceKeyPublic) => Promise<void>;
  approveEnrolledDevice: (target: EnrolledDeviceMetadataDto) => Promise<void>;
  revokeAndRotate: (targetDeviceId: string) => Promise<void>;
  revokeEnrolledDevice: (deviceId: string) => Promise<void>;
  rotateVault: (vaultId: string, rekeyFiles?: FileEntry[]) => Promise<{ newKeyVersion: number; rewrappedCount: number }>;
  retireVaultVersion: (vaultId: string, keyVersion: number) => Promise<void>;
  rotateAccountRoot: (recoveryPassword?: string) => Promise<{ newArkVersion: number; newRecoverySecret: string }>;
  migrateLegacyFilesBatch: (entries: FileEntry[]) => Promise<{ migrated: number; failedFile: string | null }>;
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

  const [hierarchyState, setHierarchyState] = useState<StoredHierarchyState | null>(null);
  const [encryptionMeta, setEncryptionMeta] = useState<EncryptionMetadataResponse | null>(null);
  const [lastRecoverySecret, setLastRecoverySecret] = useState<string | null>(null);
  const [masterLockState, setMasterLockState] = useState<MasterLockBundle | null>(null);
  const [pendingPacketState, setPendingPacketState] = useState<MasterLockBundle | null>(null);

  const syncHierarchyFromServer = useCallback(
    async (meta: EncryptionMetadataResponse, currentArk: Uint8Array | null, id: DeviceIdentity) => {
      if (!userId || !meta.initialized || !currentArk) return;
      const local = await loadHierarchyLocally();
      const vaultsMap: Record<string, StoredVaultKeyEntry> = local?.vaults ? { ...local.vaults } : {};
      for (const v of meta.vaults) {
        if (v.status === 'revoked') continue;
        try {
          const vk = await unwrapVaultKeyWithArk({
            ark: currentArk,
            wrappedVaultKey: v.wrappedVaultKey,
            wrappingNonce: v.wrappingNonce,
            userId,
            vaultId: v.vaultId,
            keyVersion: v.keyVersion,
          });
          const existing = vaultsMap[v.vaultId] || {
            vaultId: v.vaultId,
            vaultType: v.vaultType,
            activeVersion: v.keyVersion,
            versions: {},
          };
          existing.versions[v.keyVersion] = toB64(vk);
          if (v.status === 'active' && v.keyVersion >= existing.activeVersion) {
            existing.activeVersion = v.keyVersion;
          }
          vaultsMap[v.vaultId] = existing;
          zeroizeBytes(vk);
        } catch {
          // Version may belong to a prior ARK version retained locally
        }
      }
      const next: StoredHierarchyState = {
        arkB64: toB64(currentArk),
        arkVersion: meta.arkVersion || local?.arkVersion || 1,
        vaults: vaultsMap,
      };
      await saveHierarchyLocally(next);
      setHierarchyState(next);

      const thisEnrolled = meta.devices.find((d) => d.deviceId === id.deviceId);
      const rsaKp = await loadOrCreateDeviceRsaKeypair().catch(() => null);
      if (!thisEnrolled || thisEnrolled.enrollmentStatus === 'pending_approval' || (rsaKp && !thisEnrolled.rsaPublicKey)) {
        await apiFetch('/api/encryption/device/enroll', {
          method: 'POST',
          body: JSON.stringify({
            deviceId: id.deviceId,
            deviceName: `${navigator.platform || 'Web'} Browser`,
            platform: 'web',
            publicKeyBox: id.boxPublicKey,
            publicKeySign: id.signPublicKey,
            ...(rsaKp ? { publicKeyRsa: rsaKp.publicKeySpkiB64, keyWrapAlgorithm: 'rsa-oaep-2048+x25519' } : {}),
            fingerprint: id.fingerprint,
            hardwareSecurityLevel: rsaKp ? 'webcrypto_rsa2048_non_extractable' : 'webcrypto_non_extractable',
            arkVersion: next.arkVersion,
            markEnrolled: true,
          }),
        }).catch(() => {});
      }
    },
    [userId]
  );

  const refreshVault = useCallback(async () => {
    if (!userId) {
      setStatus('locked');
      setVrk(null);
      setHierarchyState(null);
      setEncryptionMeta(null);
      return;
    }

    try {
      const id = await loadOrCreateDeviceIdentity();
      setIdentity(id);

      const [keyStatus, encMeta] = await Promise.all([
        apiFetch<{
          vaultInitialized: boolean;
          currentKeyVersion: number;
          hasRecoveryEnvelope: boolean;
          devices: DeviceKeyPublic[];
        }>('/api/keys/status'),
        apiFetch<EncryptionMetadataResponse>('/api/encryption/metadata').catch(() => null),
      ]);

      setKeyDevices(keyStatus.devices);
      setHasRecovery(keyStatus.hasRecoveryEnvelope);
      setKeyVersion(keyStatus.currentKeyVersion || 1);
      if (encMeta) setEncryptionMeta(encMeta);
      if (encMeta?.masterLock) {
        setMasterLockState(encMeta.masterLock as MasterLockBundle);
        await saveMasterLockLocally(JSON.stringify(encMeta.masterLock)).catch(() => {});
      } else {
        const localMl = await loadMasterLockLocally().catch(() => null);
        if (localMl) {
          setMasterLockState(JSON.parse(localMl) as MasterLockBundle);
        }
      }

      const thisDev = keyStatus.devices.find((d) => d.deviceId === id.deviceId);
      const thisHierarchyDev = encMeta?.devices.find((d) => d.deviceId === id.deviceId);
      if (thisDev?.status === 'revoked' || thisHierarchyDev?.enrollmentStatus === 'revoked') {
        await clearVaultKeyLocally();
        setVrk(null);
        setHierarchyState(null);
        setPendingPacketState(null);
        setStatus('revoked');
        return;
      }

      const localHierarchy = await loadHierarchyLocally();
      if (localHierarchy) {
        setHierarchyState(localHierarchy);
        if (encMeta?.initialized) {
          const localArk = fromB64(localHierarchy.arkB64);
          await syncHierarchyFromServer(encMeta, localArk, id).catch(() => {});
          zeroizeBytes(localArk);
        }
        const localVrkRec = await loadVaultKeyLocally().catch(() => null);
        if (localVrkRec) {
          setVrk(localVrkRec.vrk);
          setKeyVersion(localVrkRec.keyVersion);
          setStatus('unlocked');
          return;
        }
      } else if (encMeta?.initialized) {
        const rsaKp = await loadOrCreateDeviceRsaKeypair().catch(() => null);
        if (thisHierarchyDev?.encryptedKeyEnvelope) {
          // Device received an approved sync packet — unwrap outer device envelope first
          try {
            const envObj = JSON.parse(thisHierarchyDev.encryptedKeyEnvelope) as {
              rsaEnvelope?: { rsaWrappedKeyB64: string; payloadIvB64: string; payloadCipherB64: string };
              ciphertext?: string;
            };
            let plainBytes: Uint8Array | null = null;
            if (envObj.rsaEnvelope && rsaKp) {
              plainBytes = await rsaUnwrapHybridLocally(envObj.rsaEnvelope).catch(() => null);
            }
            if (!plainBytes && envObj.ciphertext) {
              plainBytes = await unwrapV3SyncEnvelopeFromDevice(thisHierarchyDev.encryptedKeyEnvelope, id).catch(() => null);
            }
            if (plainBytes) {
              const decoded = JSON.parse(new TextDecoder().decode(plainBytes)) as {
                packetType?: string;
                masterLock?: MasterLockBundle;
                arkB64?: string;
                arkVersion?: number;
                vrkB64?: string;
                vrkVersion?: number;
              };
              zeroizeBytes(plainBytes);
              if (decoded.packetType === 'master-rsa-2048-locked' && decoded.masterLock) {
                await savePendingMasterPacket(JSON.stringify(decoded.masterLock));
                setPendingPacketState(decoded.masterLock);
                setStatus('awaiting_master_password');
                return;
              }
              if (encMeta.masterLock) {
                await savePendingMasterPacket(JSON.stringify(encMeta.masterLock));
                setPendingPacketState(encMeta.masterLock as MasterLockBundle);
                setStatus('awaiting_master_password');
                return;
              }
              if (decoded.vrkB64) {
                const decodedVrk = fromB64(decoded.vrkB64);
                await saveVaultKeyLocally(decodedVrk, decoded.vrkVersion || 1);
                setVrk(decodedVrk);
                setKeyVersion(decoded.vrkVersion || 1);
              }
              if (decoded.arkB64) {
                const decodedArk = fromB64(decoded.arkB64);
                await syncHierarchyFromServer(encMeta, decodedArk, id);
                zeroizeBytes(decodedArk);
              }
            }
          } catch {
            // Fall through cleanly if envelope requires master password / recovery
          }
        } else if (!thisHierarchyDev) {
          // Enroll new Web device as pending approval so an already-unlocked browser can send the RSA-2048 locked packet
          await apiFetch('/api/encryption/device/enroll', {
            method: 'POST',
            body: JSON.stringify({
              deviceId: id.deviceId,
              deviceName: `${navigator.platform || 'Web'} Browser`,
              platform: 'web',
              publicKeyBox: id.boxPublicKey,
              publicKeySign: id.signPublicKey,
              ...(rsaKp ? { publicKeyRsa: rsaKp.publicKeySpkiB64, keyWrapAlgorithm: 'rsa-oaep-2048+x25519' } : {}),
              fingerprint: id.fingerprint,
              hardwareSecurityLevel: rsaKp ? 'webcrypto_rsa2048_non_extractable' : 'webcrypto_non_extractable',
              arkVersion: encMeta.arkVersion || 1,
              markEnrolled: false,
            }),
          }).catch(() => {});
          const refreshedMeta = await apiFetch<EncryptionMetadataResponse>('/api/encryption/metadata').catch(() => null);
          if (refreshedMeta) setEncryptionMeta(refreshedMeta);
          setStatus('pending_approval');
          return;
        }
        const savedPending = await loadPendingMasterPacket().catch(() => null);
        if (savedPending) {
          setPendingPacketState(JSON.parse(savedPending) as MasterLockBundle);
          setStatus('awaiting_master_password');
          return;
        }
        if (thisHierarchyDev?.enrollmentStatus === 'pending_approval' || !thisHierarchyDev?.hasEnvelope) {
          setStatus('pending_approval');
          return;
        }
        if (encMeta.masterLock) {
          setPendingPacketState(encMeta.masterLock as MasterLockBundle);
          setStatus('awaiting_master_password');
          return;
        }
      }

      if (!keyStatus.vaultInitialized && !encMeta?.initialized) {
        setStatus('uninitialized');
        return;
      }

      const local = await loadVaultKeyLocally();
      if (local && local.keyVersion >= (keyStatus.currentKeyVersion || 1)) {
        setVrk(local.vrk);
        setKeyVersion(local.keyVersion);
        setStatus('unlocked');
        return;
      }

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
  }, [userId, syncHierarchyFromServer]);

  useEffect(() => {
    refreshVault();
  }, [refreshVault]);

  const buildFreshHierarchyPayload = useCallback(
    async (uid: string, arkVer: number, id: DeviceIdentity, recoveryPassword?: string) => {
      const ark = await generateRandomKey256();
      const { secretBytes, secretDisplay } = await generateRecoverySecret256();

      const vaultsPayload: Array<{
        vaultId: string;
        vaultType: string;
        keyVersion: number;
        wrappedVaultKey: string;
        wrappingNonce: string;
      }> = [];
      const localVaults: Record<string, StoredVaultKeyEntry> = {};

      for (const cat of DEFAULT_VAULT_CATEGORIES) {
        const vaultId = defaultVaultIdForType(cat);
        const vk = await generateRandomKey256();
        const { wrappedVaultKey, wrappingNonce } = await wrapVaultKeyWithArk({
          ark,
          vaultKey: vk,
          userId: uid,
          vaultId,
          keyVersion: 1,
        });
        vaultsPayload.push({
          vaultId,
          vaultType: cat,
          keyVersion: 1,
          wrappedVaultKey,
          wrappingNonce,
        });
        localVaults[vaultId] = {
          vaultId,
          vaultType: cat,
          activeVersion: 1,
          versions: { 1: toB64(vk) },
        };
        zeroizeBytes(vk);
      }

      const secretBackup = await createArkRecoverySecretBackup({
        ark,
        secretBytes,
        userId: uid,
        arkVersion: arkVer,
      });
      zeroizeBytes(secretBytes);

      const recoveryBackups: Array<Record<string, unknown>> = [
        {
          method: 'recovery_secret',
          encryptedArkBackup: secretBackup.encryptedArkBackup,
          recoveryNonce: secretBackup.recoveryNonce,
        },
      ];

      if (recoveryPassword && recoveryPassword.trim().length > 0) {
        const pwBackup = await createArkPasswordBackup({
          ark,
          password: recoveryPassword,
          userId: uid,
          arkVersion: arkVer,
        });
        recoveryBackups.push({
          method: 'password',
          ...pwBackup,
        });
      }

      const stored: StoredHierarchyState = {
        arkB64: toB64(ark),
        arkVersion: arkVer,
        vaults: localVaults,
      };
      zeroizeBytes(ark);

      return {
        secretDisplay,
        stored,
        apiBody: {
          arkVersion: arkVer,
          vaults: vaultsPayload,
          recoveryBackups,
          device: {
            deviceId: id.deviceId,
            deviceName: `${navigator.platform || 'Web'} Browser`,
            platform: 'web',
            publicKeyBox: id.boxPublicKey,
            publicKeySign: id.signPublicKey,
            fingerprint: id.fingerprint,
            hardwareSecurityLevel: 'webcrypto_non_extractable',
          },
        },
      };
    },
    []
  );

  const initializeMasterVault = useCallback(
    async (masterPassword: string) => {
      if (!userId) throw new Error('Must be signed in');
      if (masterPassword.trim().length < 12) {
        throw new Error('Long Master Password must be at least 12 characters');
      }
      const id = identity || (await loadOrCreateDeviceIdentity());
      setIdentity(id);

      // 1. Unified VRK + Legacy key registry backed by the same Long Master Password
      const { vrk: newVrk, keyVersion: ver, vrkB64 } = await initializeNewVault();
      const recovery = await createRecoveryEnvelope(newVrk, masterPassword);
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
      }).catch(() => {});

      // 2. Unified ARK + 4 Category Vault Keys + Master RSA-2048 Lock
      const { secretDisplay, stored, apiBody } = await buildFreshHierarchyPayload(userId, 1, id, masterPassword);
      const rsaKp = await loadOrCreateDeviceRsaKeypair().catch(() => null);
      if (rsaKp && apiBody.device) {
        Object.assign(apiBody.device, {
          publicKeyRsa: rsaKp.publicKeySpkiB64,
          keyWrapAlgorithm: 'rsa-oaep-2048+x25519',
          hardwareSecurityLevel: 'webcrypto_rsa2048_non_extractable',
        });
      }
      const masterLock = await createMasterRsaLock({
        masterPassword,
        userId,
        arkB64: stored.arkB64,
        arkVersion: 1,
        vrkB64,
        vrkVersion: ver,
      });

      await apiFetch('/api/encryption/initialize', {
        method: 'POST',
        body: JSON.stringify({ ...apiBody, masterLock }),
      });

      await saveMasterLockLocally(JSON.stringify(masterLock));
      await saveHierarchyLocally(stored);
      await clearPendingMasterPacket().catch(() => {});
      setMasterLockState(masterLock);
      setHierarchyState(stored);
      setVrk(newVrk);
      setKeyVersion(ver);
      setHasRecovery(true);
      setLastRecoverySecret(secretDisplay);
      await refreshVault();
      return secretDisplay;
    },
    [userId, identity, buildFreshHierarchyPayload, refreshVault]
  );

  const unlockWithMasterPassword = useCallback(
    async (masterPassword: string) => {
      if (!userId) throw new Error('Must be signed in');
      const id = identity || (await loadOrCreateDeviceIdentity());
      setIdentity(id);
      const meta = await apiFetch<EncryptionMetadataResponse>('/api/encryption/metadata');
      const lockToOpen = pendingPacketState || (meta.masterLock as MasterLockBundle | null) || masterLockState;
      if (!lockToOpen) {
        throw new Error('No Master RSA-2048 packet found. Approve this device first.');
      }

      const unlocked = await unlockMasterRsaLock({
        masterPassword,
        userId,
        masterLock: lockToOpen,
      });

      const decodedVrk = fromB64(unlocked.vrkB64);
      const decodedArk = fromB64(unlocked.arkB64);
      try {
        await saveVaultKeyLocally(decodedVrk, unlocked.vrkVersion || 1);
        await syncHierarchyFromServer(meta, decodedArk, id);
        await saveMasterLockLocally(JSON.stringify(lockToOpen));
        await clearPendingMasterPacket().catch(() => {});
        setPendingPacketState(null);
        setMasterLockState(lockToOpen);
        setVrk(decodedVrk);
        setKeyVersion(unlocked.vrkVersion || 1);
        await apiFetch('/api/encryption/events', {
          method: 'POST',
          body: JSON.stringify({ eventType: 'DEVICE_UNLOCKED_WITH_MASTER_RSA', deviceId: id.deviceId }),
        }).catch(() => {});
        await refreshVault();
      } finally {
        zeroizeBytes(decodedArk);
      }
    },
    [userId, identity, pendingPacketState, masterLockState, syncHierarchyFromServer, refreshVault]
  );

  const initializeHierarchy = useCallback(
    async (recoveryPassword?: string) => {
      if (!userId) throw new Error('Must be signed in');
      const id = identity || (await loadOrCreateDeviceIdentity());
      setIdentity(id);
      const { secretDisplay, stored, apiBody } = await buildFreshHierarchyPayload(userId, 1, id, recoveryPassword);
      const rsaKp = await loadOrCreateDeviceRsaKeypair().catch(() => null);
      if (rsaKp && apiBody.device) {
        Object.assign(apiBody.device, {
          publicKeyRsa: rsaKp.publicKeySpkiB64,
          keyWrapAlgorithm: 'rsa-oaep-2048+x25519',
          hardwareSecurityLevel: 'webcrypto_rsa2048_non_extractable',
        });
      }
      await apiFetch('/api/encryption/initialize', {
        method: 'POST',
        body: JSON.stringify(apiBody),
      });
      await saveHierarchyLocally(stored);
      setHierarchyState(stored);
      setLastRecoverySecret(secretDisplay);
      await refreshVault();
      return secretDisplay;
    },
    [userId, identity, buildFreshHierarchyPayload, refreshVault]
  );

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

    if (userId && !encryptionMeta?.initialized) {
      await initializeHierarchy().catch(() => {});
    } else {
      await refreshVault();
    }
    return phrase;
  }, [identity, userId, encryptionMeta?.initialized, initializeHierarchy, refreshVault]);

  const setupPasswordRecovery = useCallback(
    async (password: string) => {
      if (!userId || !hierarchyState) throw new Error('Account Root Key must be unlocked first');
      if (password.trim().length < 8) throw new Error('Recovery password must be at least 8 characters');
      const ark = fromB64(hierarchyState.arkB64);
      try {
        const pwBackup = await createArkPasswordBackup({
          ark,
          password,
          userId,
          arkVersion: hierarchyState.arkVersion,
        });
        await apiFetch('/api/encryption/recovery/backup', {
          method: 'POST',
          body: JSON.stringify({
            method: 'password',
            arkVersion: hierarchyState.arkVersion,
            ...pwBackup,
          }),
        });
        await refreshVault();
      } finally {
        zeroizeBytes(ark);
      }
    },
    [userId, hierarchyState, refreshVault]
  );

  const regenerateRecoverySecret = useCallback(async () => {
    if (!userId || !hierarchyState) throw new Error('Account Root Key must be unlocked first');
    const ark = fromB64(hierarchyState.arkB64);
    const { secretBytes, secretDisplay } = await generateRecoverySecret256();
    try {
      const backup = await createArkRecoverySecretBackup({
        ark,
        secretBytes,
        userId,
        arkVersion: hierarchyState.arkVersion,
      });
      await apiFetch('/api/encryption/recovery/backup', {
        method: 'POST',
        body: JSON.stringify({
          method: 'recovery_secret',
          arkVersion: hierarchyState.arkVersion,
          encryptedArkBackup: backup.encryptedArkBackup,
          recoveryNonce: backup.recoveryNonce,
        }),
      });
      setLastRecoverySecret(secretDisplay);
      await refreshVault();
      return secretDisplay;
    } finally {
      zeroizeBytes(ark);
      zeroizeBytes(secretBytes);
    }
  }, [userId, hierarchyState, refreshVault]);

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

  const unlockHierarchyWithSecret = useCallback(
    async (secretB64: string) => {
      if (!userId) throw new Error('Must be signed in');
      const id = identity || (await loadOrCreateDeviceIdentity());
      setIdentity(id);
      const meta = await apiFetch<EncryptionMetadataResponse>('/api/encryption/metadata');
      const backup = meta.recoveryBackups.find((b) => b.method === 'recovery_secret');
      if (!backup) throw new Error('No recovery-secret backup configured on server');

      const ark = await unlockArkWithRecoverySecret({
        secretDisplayOrBytes: secretB64,
        encryptedArkBackup: backup.encryptedArkBackup,
        recoveryNonce: backup.recoveryNonce,
        userId,
        arkVersion: backup.arkVersion || meta.arkVersion,
      });
      try {
        await syncHierarchyFromServer(meta, ark, id);
        await apiFetch('/api/encryption/events', {
          method: 'POST',
          body: JSON.stringify({ eventType: 'ARK_RECOVERED_BY_SECRET', deviceId: id.deviceId }),
        }).catch(() => {});
        await refreshVault();
      } finally {
        zeroizeBytes(ark);
      }
    },
    [userId, identity, syncHierarchyFromServer, refreshVault]
  );

  const unlockHierarchyWithPassword = useCallback(
    async (password: string) => {
      if (!userId) throw new Error('Must be signed in');
      const id = identity || (await loadOrCreateDeviceIdentity());
      setIdentity(id);
      const meta = await apiFetch<EncryptionMetadataResponse>('/api/encryption/metadata');
      const backup = meta.recoveryBackups.find((b) => b.method === 'password');
      if (!backup || !backup.recoverySalt) {
        throw new Error('No password-protected ARK backup configured on server');
      }

      const ark = await unlockArkWithPassword({
        password,
        encryptedArkBackup: backup.encryptedArkBackup,
        recoveryNonce: backup.recoveryNonce,
        recoverySalt: backup.recoverySalt,
        kdfParameters: backup.kdfParameters,
        userId,
        arkVersion: backup.arkVersion || meta.arkVersion,
      });
      try {
        await syncHierarchyFromServer(meta, ark, id);
        await apiFetch('/api/encryption/events', {
          method: 'POST',
          body: JSON.stringify({ eventType: 'ARK_RECOVERED_BY_PASSWORD', deviceId: id.deviceId }),
        }).catch(() => {});
        await refreshVault();
      } finally {
        zeroizeBytes(ark);
      }
    },
    [userId, identity, syncHierarchyFromServer, refreshVault]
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

  const approveEnrolledDevice = useCallback(
    async (target: EnrolledDeviceMetadataDto) => {
      if (!identity || (!hierarchyState && !vrk)) {
        throw new Error('Unlock your Web Vault or Account Root Key before approving another device');
      }
      if (!target.boxPublicKey && !target.rsaPublicKey) {
        throw new Error('Target device missing RSA-2048 and X25519 public keys');
      }
      const targetArkVer = hierarchyState?.arkVersion || encryptionMeta?.arkVersion || 1;
      const activeMasterLock =
        (encryptionMeta?.masterLock as MasterLockBundle | null) ||
        masterLockState ||
        (await loadMasterLockLocally().then((s) => (s ? (JSON.parse(s) as MasterLockBundle) : null)).catch(() => null));

      if (!activeMasterLock) {
        throw new Error('Master RSA-2048 lock packet is missing; initialize or upgrade with a Long Master Password first.');
      }

      // Forward ONLY the RSA-2048 encrypted main key packet — target device MUST enter Long Master Password to open it
      const syncPayload = new TextEncoder().encode(
        JSON.stringify({
          packetType: 'master-rsa-2048-locked',
          arkVersion: activeMasterLock.arkVersion || targetArkVer,
          vrkVersion: activeMasterLock.vrkVersion || keyVersion,
          masterLock: activeMasterLock,
        })
      );
      try {
        const rsaEnvelope = target.rsaPublicKey
          ? await rsaWrapHybridForDevice(target.rsaPublicKey, syncPayload).catch(() => null)
          : null;
        let x25519Obj: Record<string, unknown> = {};
        if (target.boxPublicKey) {
          const xRaw = await wrapV3SyncEnvelopeForDevice(
            syncPayload,
            target.boxPublicKey,
            identity,
            target.deviceId,
            targetArkVer
          );
          x25519Obj = JSON.parse(xRaw) as Record<string, unknown>;
        }
        const encryptedKeyEnvelope = JSON.stringify({
          format: rsaEnvelope ? 'master-rsa-2048+device-rsa-x25519' : 'master-rsa-2048+x25519',
          ...(rsaEnvelope ? { rsaEnvelope } : {}),
          ...x25519Obj,
        });
        await apiFetch('/api/encryption/device/enroll', {
          method: 'POST',
          body: JSON.stringify({
            deviceId: target.deviceId,
            deviceName: target.deviceName,
            platform: target.platform,
            publicKeyBox: target.boxPublicKey || '',
            publicKeySign: target.signPublicKey || '',
            ...(target.rsaPublicKey ? { publicKeyRsa: target.rsaPublicKey, keyWrapAlgorithm: 'rsa-oaep-2048+x25519' } : {}),
            fingerprint: target.fingerprint,
            hardwareSecurityLevel: target.hardwareSecurityLevel,
            arkVersion: targetArkVer,
            markEnrolled: true,
            encryptedKeyEnvelope,
          }),
        });
        await refreshVault();
      } finally {
        zeroizeBytes(syncPayload);
      }
    },
    [identity, hierarchyState, encryptionMeta, masterLockState, vrk, keyVersion, refreshVault]
  );

  const revokeEnrolledDevice = useCallback(
    async (deviceId: string) => {
      await apiFetch('/api/encryption/device/revoke', {
        method: 'POST',
        body: JSON.stringify({ deviceId }),
      });
      await refreshVault();
    },
    [refreshVault]
  );

  const getActiveVaultForCategory = useCallback(
    (mimeCategory: string): ActiveCategoryVault | null => {
      if (!hierarchyState) return null;
      const vaultType = categoryToVaultType(mimeCategory);
      const vaultId = defaultVaultIdForType(vaultType);
      const entry = hierarchyState.vaults[vaultId];
      if (!entry) return null;
      const keyB64 = entry.versions[entry.activeVersion];
      if (!keyB64) return null;
      return {
        vaultId: entry.vaultId,
        vaultType: entry.vaultType,
        keyVersion: entry.activeVersion,
        vaultKey: fromB64(keyB64),
      };
    },
    [hierarchyState]
  );

  const getVaultKeyById = useCallback(
    (vaultId: string, version?: number): Uint8Array | null => {
      if (!hierarchyState) return null;
      const entry = hierarchyState.vaults[vaultId];
      if (!entry) return null;
      const v = version || entry.activeVersion;
      const b64 = entry.versions[v];
      return b64 ? fromB64(b64) : null;
    },
    [hierarchyState]
  );

  const rotateVault = useCallback(
    async (vaultId: string, rekeyFiles: FileEntry[] = []) => {
      if (!userId || !hierarchyState) throw new Error('Account Root Key must be unlocked');
      const entry = hierarchyState.vaults[vaultId];
      if (!entry) throw new Error(`Unknown vault ${vaultId}`);

      const newVer = entry.activeVersion + 1;
      const ark = fromB64(hierarchyState.arkB64);
      const newVk = await generateRandomKey256();
      try {
        const { wrappedVaultKey, wrappingNonce } = await wrapVaultKeyWithArk({
          ark,
          vaultKey: newVk,
          userId,
          vaultId,
          keyVersion: newVer,
        });

        const rekeyPayload: Array<Record<string, unknown>> = [];
        for (const f of rekeyFiles) {
          if (!f.entryId || !f.wrappedFek) continue;
          let plainFek: Uint8Array | null = null;
          if (f.vaultId && f.keyWrapNonce) {
            const vkVer = f.vaultKeyVersion || f.keyVersion || entry.activeVersion;
            const oldVk = getVaultKeyById(f.vaultId, vkVer);
            if (!oldVk) continue;
            try {
              plainFek = await unwrapFileKeyByMetaCompat({
                vaultKey: oldVk,
                wrappedFek: f.wrappedFek,
                keyWrapNonce: f.keyWrapNonce,
                userId,
                vaultId: f.vaultId,
                fileId: f.entryId,
                keyVersion: vkVer,
                encryptionVersion: f.encryptionVersion || E2EE_VERSION_V3,
              });
            } finally {
              zeroizeBytes(oldVk);
            }
          } else if (vrk) {
            plainFek = await unwrapFileKey(vrk, f.wrappedFek, f.entryId, f.keyVersion || 1);
          }
          if (!plainFek) continue;
          try {
            const { wrappedFileKey, keyWrapNonce } = await wrapFekWithVaultKey({
              vaultKey: newVk,
              fek: plainFek,
              userId,
              vaultId,
              fileId: f.entryId,
              keyVersion: newVer,
              encryptionVersion: f.encryptionVersion || E2EE_VERSION_V3,
            });
            const devId = (f as FileEntry & { deviceId?: string }).deviceId || '';
            rekeyPayload.push({
              id: `${devId}:${f.volumeKey}:${f.entryId}`,
              deviceId: devId,
              vaultKeyVersion: newVer,
              wrappedFileKey,
              keyWrapNonce,
              encryptionVersion: f.encryptionVersion,
            });
          } finally {
            zeroizeBytes(plainFek);
          }
        }

        await apiFetch('/api/encryption/vault/rotate', {
          method: 'POST',
          body: JSON.stringify({
            vaultId,
            vaultType: entry.vaultType,
            arkVersion: hierarchyState.arkVersion,
            newKeyVersion: newVer,
            wrappedVaultKey,
            wrappingNonce,
            rekeyFiles: rekeyPayload,
          }),
        });

        const updatedEntry: StoredVaultKeyEntry = {
          ...entry,
          activeVersion: newVer,
          versions: { ...entry.versions, [newVer]: toB64(newVk) },
        };
        const nextState: StoredHierarchyState = {
          ...hierarchyState,
          vaults: { ...hierarchyState.vaults, [vaultId]: updatedEntry },
        };
        await saveHierarchyLocally(nextState);
        setHierarchyState(nextState);
        await refreshVault();
        return { newKeyVersion: newVer, rewrappedCount: rekeyPayload.length };
      } finally {
        zeroizeBytes(ark);
        zeroizeBytes(newVk);
      }
    },
    [userId, hierarchyState, vrk, getVaultKeyById, refreshVault]
  );

  const retireVaultVersion = useCallback(
    async (vaultId: string, ver: number) => {
      await apiFetch('/api/encryption/vault/retire', {
        method: 'POST',
        body: JSON.stringify({ vaultId, keyVersion: ver }),
      });
      await refreshVault();
    },
    [refreshVault]
  );

  const rotateAccountRoot = useCallback(
    async (recoveryPassword?: string) => {
      if (!userId || !hierarchyState) throw new Error('Account Root Key must be unlocked');
      const newArkVer = hierarchyState.arkVersion + 1;
      const newArk = await generateRandomKey256();
      const { secretBytes, secretDisplay } = await generateRecoverySecret256();

      const vaultsPayload: Array<Record<string, unknown>> = [];
      const nextVaults: Record<string, StoredVaultKeyEntry> = {};

      try {
        for (const [vaultId, entry] of Object.entries(hierarchyState.vaults)) {
          const newVk = await generateRandomKey256();
          const newVkVer = entry.activeVersion + 1;
          const { wrappedVaultKey, wrappingNonce } = await wrapVaultKeyWithArk({
            ark: newArk,
            vaultKey: newVk,
            userId,
            vaultId,
            keyVersion: newVkVer,
          });
          vaultsPayload.push({
            vaultId,
            vaultType: entry.vaultType,
            keyVersion: newVkVer,
            wrappedVaultKey,
            wrappingNonce,
          });
          nextVaults[vaultId] = {
            ...entry,
            activeVersion: newVkVer,
            versions: { ...entry.versions, [newVkVer]: toB64(newVk) },
          };
          zeroizeBytes(newVk);
        }

        const secretBackup = await createArkRecoverySecretBackup({
          ark: newArk,
          secretBytes,
          userId,
          arkVersion: newArkVer,
        });
        const recoveryBackups: Array<Record<string, unknown>> = [
          {
            method: 'recovery_secret',
            encryptedArkBackup: secretBackup.encryptedArkBackup,
            recoveryNonce: secretBackup.recoveryNonce,
          },
        ];
        if (recoveryPassword && recoveryPassword.trim().length > 0) {
          const pwBackup = await createArkPasswordBackup({
            ark: newArk,
            password: recoveryPassword,
            userId,
            arkVersion: newArkVer,
          });
          recoveryBackups.push({ method: 'password', ...pwBackup });
        }

        const rotatedMasterLock =
          recoveryPassword && recoveryPassword.trim().length >= 12 && vrk
            ? await createMasterRsaLock({
                masterPassword: recoveryPassword,
                userId,
                arkB64: toB64(newArk),
                arkVersion: newArkVer,
                vrkB64: toB64(vrk),
                vrkVersion: keyVersion,
              })
            : null;

        await apiFetch('/api/encryption/keys/rotate', {
          method: 'POST',
          body: JSON.stringify({
            newArkVersion: newArkVer,
            vaults: vaultsPayload,
            recoveryBackups,
            ...(rotatedMasterLock ? { masterLock: rotatedMasterLock } : {}),
          }),
        });

        const nextState: StoredHierarchyState = {
          arkB64: toB64(newArk),
          arkVersion: newArkVer,
          vaults: nextVaults,
        };
        if (rotatedMasterLock) {
          await saveMasterLockLocally(JSON.stringify(rotatedMasterLock));
          setMasterLockState(rotatedMasterLock);
        }
        await saveHierarchyLocally(nextState);
        setHierarchyState(nextState);
        setLastRecoverySecret(secretDisplay);
        await refreshVault();
        return { newArkVersion: newArkVer, newRecoverySecret: secretDisplay };
      } finally {
        zeroizeBytes(newArk);
        zeroizeBytes(secretBytes);
      }
    },
    [userId, hierarchyState, vrk, keyVersion, refreshVault]
  );

  const migrateLegacyFilesBatch = useCallback(
    async (entries: FileEntry[]) => {
      if (!userId || !vrk || !hierarchyState) {
        return { migrated: 0, failedFile: 'Vault and hierarchy must both be unlocked' };
      }
      const updates: Array<Record<string, unknown>> = [];
      for (const f of entries) {
        if (f.isDir || !f.entryId || !f.wrappedFek || f.vaultId) continue;
        const activeVault = getActiveVaultForCategory(f.mimeCategory || 'file');
        if (!activeVault) continue;
        let plainFek: Uint8Array | null = null;
        try {
          plainFek = await unwrapFileKey(vrk, f.wrappedFek, f.entryId, f.keyVersion || 1);
          const { wrappedFileKey, keyWrapNonce } = await wrapFekWithVaultKey({
            vaultKey: activeVault.vaultKey,
            fek: plainFek,
            userId,
            vaultId: activeVault.vaultId,
            fileId: f.entryId,
            keyVersion: activeVault.keyVersion,
            encryptionVersion: f.encryptionVersion || 'e2ee-v2',
          });
          const devId = (f as FileEntry & { deviceId?: string }).deviceId;
          if (!devId) continue;
          updates.push({
            deviceId: devId,
            volumeKey: f.volumeKey,
            entryId: f.entryId,
            vaultId: activeVault.vaultId,
            vaultKeyVersion: activeVault.keyVersion,
            wrappedFileKey,
            keyWrapNonce,
          });
        } catch {
          return { migrated: 0, failedFile: f.name || f.entryId };
        } finally {
          zeroizeBytes(plainFek);
          zeroizeBytes(activeVault.vaultKey);
        }
      }
      if (updates.length === 0) return { migrated: 0, failedFile: null };
      const res = await apiFetch<{ updated: number }>('/api/encryption/file/rewrap', {
        method: 'POST',
        body: JSON.stringify({ updates }),
      });
      await refreshVault();
      return { migrated: res.updated || 0, failedFile: null };
    },
    [userId, vrk, hierarchyState, getActiveVaultForCategory, refreshVault]
  );

  const lockVault = useCallback(async () => {
    await clearVaultKeyLocally();
    setVrk(null);
    setHierarchyState(null);
    setPendingPacketState(null);
    setStatus(masterLockState || encryptionMeta?.masterLock ? 'awaiting_master_password' : 'locked');
  }, [masterLockState, encryptionMeta?.masterLock]);

  return (
    <VaultContext.Provider
      value={{
        userId,
        status,
        vrk,
        keyVersion,
        identity,
        keyDevices,
        hasRecovery,
        lastRecoveryPhrase,
        hierarchyInitialized: Boolean(encryptionMeta?.initialized || hierarchyState),
        hasMasterLock: Boolean(masterLockState || encryptionMeta?.masterLock || pendingPacketState),
        arkVersion: hierarchyState?.arkVersion || encryptionMeta?.arkVersion || 0,
        encryptionMeta,
        lastRecoverySecret,
        getActiveVaultForCategory,
        getVaultKeyById,
        refreshVault,
        initializeMasterVault,
        unlockWithMasterPassword,
        initializeVault,
        initializeHierarchy,
        setupPasswordRecovery,
        regenerateRecoverySecret,
        unlockWithRecovery,
        unlockHierarchyWithSecret,
        unlockHierarchyWithPassword,
        approveDevice,
        approveEnrolledDevice,
        revokeAndRotate,
        revokeEnrolledDevice,
        rotateVault,
        retireVaultVersion,
        rotateAccountRoot,
        migrateLegacyFilesBatch,
        lockVault,
      }}
    >
      {children}
    </VaultContext.Provider>
  );
};

async function unwrapFileKeyByMetaCompat(params: {
  vaultKey: Uint8Array;
  wrappedFek: string;
  keyWrapNonce: string;
  userId: string;
  vaultId: string;
  fileId: string;
  keyVersion: number;
  encryptionVersion: string;
}): Promise<Uint8Array> {
  const { unwrapFekWithVaultKey } = await import('./e2ee');
  return unwrapFekWithVaultKey({
    vaultKey: params.vaultKey,
    wrappedFileKey: params.wrappedFek,
    keyWrapNonce: params.keyWrapNonce,
    userId: params.userId,
    vaultId: params.vaultId,
    fileId: params.fileId,
    keyVersion: params.keyVersion,
    encryptionVersion: params.encryptionVersion,
  });
}

export function useVault(): VaultContextValue {
  const ctx = useContext(VaultContext);
  if (!ctx) throw new Error('useVault must be used within VaultProvider');
  return ctx;
}

export { toB64 };
