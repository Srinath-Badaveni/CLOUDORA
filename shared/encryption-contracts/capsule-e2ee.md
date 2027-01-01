# Cloudora 3.0 Time Capsule E2EE & Release Trust Model

## 1. Encryption Architecture
- **Content Encryption:** Every Time Capsule generates a random 256-bit symmetric `CapsuleKey` (`CK`) on the creator's device.
  - Text, voice notes, journals, and metadata are encrypted locally using `XChaCha20-Poly1305` (`aad = "capsule:<capsuleId>:v<version>"`).
  - Multimedia attachments reuse Cloudora's existing `e2ee-v2` / `e2ee-v3` FEK chunked encryption with attachment FEKs wrapped under `CK` (`aad = "capsule-att:<capsuleId>:<fileId>"`).
- **Backend Zero-Knowledge Guarantee:** The Node.js backend and MongoDB store only ciphertext blobs, `capsuleId`, unlock condition metadata (`unlockAtMs`, quantized/hashed geofence or milestone ID), and per-recipient wrapped key envelopes. The backend **never** receives `CK`, `VRK`, `ARK`, or plaintext capsule contents.

## 2. Recipient-Specific Key Envelopes
- **Personal / Future-Self:** `CK` is wrapped with the creator's `VRK` (`aad = "capsule-self:<capsuleId>:<userId>"`).
- **Family / Friends / Collaborative:** For each invited recipient, the creator's Client wraps `CK` using the recipient device's verified `X25519` + `RSA-2048` public key (from `/api/encryption/devices`), identical to `E2eeCrypto.encryptDeviceSyncPayload`.

## 3. Release Authorization & Trust Assumptions
1. **Date-Based Unlock (`DATE`):**
   - **Trust Assumption:** The Cloudora Backend server clock (`Date.now()`) is authoritative for transitioning a `SEALED` capsule to `ELIGIBLE`. Client devices cannot forge server-side `ELIGIBLE` transitions, though a compromised backend could release the wrapped envelope early (it still cannot decrypt `CK` without the recipient's private key / `VRK`).
2. **Location-Based Unlock (`LOCATION`):**
   - **Trust Assumption:** Android's fused location provider / Agent GPS report is client-attested. A rooted device with mock locations could spoof GPS coordinates to satisfy a geofence check. To mitigate this, high-sensitivity capsules can combine `LOCATION + DATE` or require Agent device co-attestation.
3. **Milestone-Based Unlock (`MILESTONE`):**
   - **Trust Assumption:** Triggered by verified backend/Personal Intelligence events (e.g., trip confirmed, anniversary date, or explicit creator release).
4. **Revocation:**
   - Revoking a member deletes their recipient key envelope on the backend (`capsule_members`) and increments `version`. Note: if a recipient already opened the capsule and cached `CK` locally prior to revocation, cryptographic forward-revocation applies only to future capsules/updates.
