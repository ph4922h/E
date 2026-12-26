# Security Specification — br.familia.e

## 1. Data Invariants
1. A `/devices/{userId}` document can only be read (`get`) or written by the authenticated, email-verified user whose `request.auth.uid == userId`.
2. `list` queries on `/devices` are strictly denied (`allow list: if false;`) to prevent enumeration.
3. `ownerId` must equal `request.auth.uid` and `userId` on create, and remain immutable on update.
4. `pairingCode` must match `^[A-Z0-9]{4,16}$` and remain immutable after creation.
5. `grantedPermissions` must only contain allowed permission IDs (`screen`, `camera`, `microphone`, `location`, `notifications`, `background`), have size <= 6, and on update must satisfy `incoming().grantedPermissions.hasAll(existing().grantedPermissions)` so previously granted permissions cannot be revoked inside the app.
6. `stage` can only be `'permissions'` or `'locked'`. Transition to `'locked'` requires all 6 permissions to be present (`size() == 6`). Once `existing().stage == 'locked'`, all future updates and deletes are permanently denied.
7. `createdAt` must equal `request.time` on create and remain immutable; `updatedAt` must equal `request.time` on both create and update.

## 2. Dirty Dozen Adversarial Payloads (Expected: PERMISSION_DENIED)
1. Unauthenticated read/create on `/devices/user123`.
2. Cross-user `get` on `/devices/otherUser` by `user123`.
3. Collection `list` query on `/devices` by signed-in user.
4. Unverified email (`email_verified: false`) attempting `create` on `/devices/user123`.
5. Identity spoofing: `ownerId: "victimUid"` in payload while authenticated as `"attackerUid"`.
6. Shadow field injection: extra key `isAdmin: true` in create payload.
7. Oversized `userId` path variable (> 128 chars) or invalid characters.
8. Invalid `pairingCode` (e.g., `"ab"` < 4 chars or `"abc!@#"`).
9. Revoking a granted permission: `existing().grantedPermissions = ['screen', 'camera']`, `incoming().grantedPermissions = ['screen']`.
10. Injecting unknown permission ID or > 6 items in `grantedPermissions`.
11. Shortcutting `stage: 'locked'` with fewer than 6 permissions granted.
12. Modifying or deleting `/devices/user123` after `existing().stage == 'locked'`, or forging client timestamps (`createdAt != request.time`).
