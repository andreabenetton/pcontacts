// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts.decrypt

import io.pcontacts.core.crypto.openpgp.BouncyCastleKeyUnlock
import io.pcontacts.core.crypto.openpgp.KeyUnlockException
import io.pcontacts.core.crypto.openpgp.OpenPgpService
import io.pcontacts.core.crypto.openpgp.PgpPrivateKeyHandle
import io.pcontacts.core.crypto.openpgp.PgpPublicKeyHandle
import io.pcontacts.core.crypto.openpgp.UnlockedKey
import io.pcontacts.core.crypto.openpgp.VerificationStatus
import io.pcontacts.core.logging.Logger
import io.pcontacts.core.logging.NoOpSink
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.addresses.AddressKeyDto
import io.pcontacts.core.proton.api.addresses.ProtonAddressesApi
import io.pcontacts.core.proton.api.users.ProtonUsersApi
import io.pcontacts.core.proton.api.users.UserDto
import io.pcontacts.core.proton.api.users.UserKeyDto
import io.pcontacts.core.protoncontacts.ContactDecrypter
import io.pcontacts.core.protoncontacts.ContactProcessor
import io.pcontacts.core.storage.SecretStore
import io.pcontacts.core.sync.contacts.endsTheRun
import kotlinx.coroutines.CancellationException

class DecryptUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Sync-run-scoped key set used by the contact decrypt path. Per
 * ADR-0020, contacts can be encrypted to ANY active user key OR any
 * active address key on the account; the decrypt path therefore
 * unlocks all of them and unions them into one [decryptionKeys] list
 * that [OpenPgpCardCryptoOp] passes to the OpenPGP service.
 *
 *   - `primary` is the user-keys[primary==1, active==1] handle and
 *     is also the recipient that decrypts AddressKey.Token blobs.
 *     The encrypt path (write-back, ADR-0017) uses it as the
 *     self-encryption + signing key.
 *   - `decryptionKeys` is the flattened set of every unlockable
 *     active user-key subkey and every unlockable active address
 *     key (skipped if Token decrypt or unlock failed).
 *   - `verificationKeys` is the matching union of public keys.
 */
data class UnlockedKeySet(
    val primary: UnlockedKey,
    val decryptionKeys: List<PgpPrivateKeyHandle>,
    val verificationKeys: List<PgpPublicKeyHandle>
)

/**
 * Builds a sync-run-scoped [ContactProcessor]. Hydrates the unlocked
 * key set from:
 *   1. `SecretStore.keyPassword()`         (persisted post-SRP)
 *   2. `ProtonUsersApi.getUser()`          (live user keys armored)
 *   3. `ProtonAddressesApi.getAddresses()` (live address keys + Token)
 *   4. `BouncyCastleKeyUnlock.unlock(...)` (passphrase → handles)
 *
 * Throws `DecryptUnavailableException` for the three actionable
 * failure modes the SyncAdapter surfaces to the user:
 *   - `KEY_PASSWORD_MISSING`  → user has not completed login or
 *     keyPassword derivation failed; re-login required.
 *   - `NO_PRIMARY_KEY`        → /users returned no Primary+Active key;
 *     server-side anomaly, surfaced for support.
 *   - `KEY_UNLOCK_FAILED`     → wrong passphrase or corrupted key
 *     material on the primary user key; almost certainly stale keyPassword
 *     (user changed their Proton password). Re-login required. Another
 *     user key that does not open is skipped, as address keys are.
 *
 * Address keys that fail to unlock (corrupt Token, missing
 * recipient, future format) are **skipped** and counted in a
 * non-sensitive log line, not raised — the decrypt path falls back
 * to whatever keys did unlock. This matches Proton WebClients'
 * `getDecryptedAddressKeys.ts` policy.
 *
 * The function returns a fresh ContactProcessor each call — its
 * underlying lambda closes over live PGP key material, so callers
 * should let it go out of scope at sync-run end (ADR-0009).
 */
object ContactDecryptBootstrap {

    private const val SUFFIX_LEGACY = " (legacy v1)"

    suspend fun createProcessor(
        secretStore: SecretStore,
        usersApi: ProtonUsersApi,
        addressesApi: ProtonAddressesApi,
        openPgp: OpenPgpService,
        logger: Logger = RedactingLogger(tag = "ContactDecrypt", sink = NoOpSink)
    ): ContactProcessor {
        val keySet = unlockAllKeys(secretStore, usersApi, addressesApi, openPgp, logger)
        val cardCryptoOp = OpenPgpCardCryptoOp.build(
            openPgp = openPgp,
            decryptionKeys = keySet.decryptionKeys,
            verificationKeys = keySet.verificationKeys
        )
        return ContactProcessor(ContactDecrypter(cardCryptoOp))
    }

    /**
     * Fan-out unlock: returns the merged key set the decrypt path
     * needs. Exposed so [io.pcontacts.core.sync.contacts.SyncBootstrap]
     * can share the same fan-out with the bidirectional engine
     * (which also needs the primary handle for the write path's
     * signing + self-encryption).
     */
    suspend fun unlockAllKeys(
        secretStore: SecretStore,
        usersApi: ProtonUsersApi,
        addressesApi: ProtonAddressesApi,
        openPgp: OpenPgpService,
        logger: Logger = RedactingLogger(tag = "ContactDecrypt", sink = NoOpSink)
    ): UnlockedKeySet {
        val keyPasswordBytes = secretStore.keyPassword()
            ?: throw DecryptUnavailableException("KEY_PASSWORD_MISSING")

        try {
            val user = usersApi.getUser().user
            val primaryDto = user.keys.firstOrNull { it.primary == 1 && it.active == 1 }
                ?: throw DecryptUnavailableException("NO_PRIMARY_KEY")

            val passphrases = userKeyPassphrases(user, keyPasswordBytes, openPgp, logger)
            val allUserUnlocked = try {
                val primary = unlockPrimaryUserKey(primaryDto, passphrases, logger)
                // [V] WebClients getDecryptedUserKeys: only the primary key must open; another one
                // that does not (e.g. from before a password reset) is left out, not fatal (#65).
                listOf(primary) + user.keys
                    .filter { it.active == 1 && it.id != primaryDto.id }
                    .mapNotNull { tryUnlockUserKey(it, passphrases, logger) }
            } finally {
                passphrases.wipe()
            }
            val primaryUnlocked = allUserUnlocked.first()

            val addresses = fetchAddressesOrEmpty(addressesApi, logger)
            val activeAddressKeys = addresses.flatMap { it.keys }.filter { it.active == 1 }

            val unlockedAddressKeys = mutableListOf<UnlockedKey>()
            var skipped = 0
            for (ak in activeAddressKeys) {
                val result = tryUnlockAddressKey(ak, allUserUnlocked, openPgp, keyPasswordBytes, logger)
                if (result != null) unlockedAddressKeys += result else skipped += 1
            }

            val decryptionKeys = allUserUnlocked.flatMap { it.allPrivateKeys } +
                unlockedAddressKeys.flatMap { it.allPrivateKeys }
            val verificationKeys = allUserUnlocked.map { it.public } +
                unlockedAddressKeys.map { it.public }

            // The primary's kind and how many keys a card is encrypted to: public metadata that
            // tells an RSA account from an ECC one when a write is refused (issue #71).
            logger.info {
                "unlocked U=${allUserUnlocked.size} user keys + " +
                    "A=${unlockedAddressKeys.size} address keys (skipped=$skipped); " +
                    "user key ${primaryUnlocked.public.description}, " +
                    "cards encrypted to ${primaryUnlocked.encryptionPublicKeys.size} key(s)"
            }

            return UnlockedKeySet(
                primary = primaryUnlocked,
                decryptionKeys = decryptionKeys,
                verificationKeys = verificationKeys
            )
        } finally {
            keyPasswordBytes.fill(0)
        }
    }

    /** The primary key must open; when it does not, the log says why, without secrets (#65). */
    /**
     * The passphrases of the user keys (review 2026-11-17, F8): an organization key that does not
     * open stops the run, as no user key opens without it.
     */
    private fun userKeyPassphrases(
        user: UserDto,
        keyPasswordBytes: ByteArray,
        openPgp: OpenPgpService,
        logger: Logger
    ): UserKeyPassphrases {
        val keyPassword = String(keyPasswordBytes, Charsets.UTF_8).toCharArray()
        return try {
            UserKeyPassphrases.of(user, keyPassword, openPgp)
        } catch (e: KeyUnlockException) {
            keyPassword.fill(' ')
            logger.warn { "organization key did not open: ${e.message}" }
            throw DecryptUnavailableException("KEY_UNLOCK_FAILED", e)
        }
    }

    private fun unlockPrimaryUserKey(uk: UserKeyDto, passphrases: UserKeyPassphrases, logger: Logger): UnlockedKey = try {
        unlockUserKey(uk, passphrases)
    } catch (e: DecryptUnavailableException) {
        // A wrong passphrase, or a key protection this build cannot open.
        logger.warn { "primary user key keyTag=${uk.id.hashCode()} did not open: ${e.cause?.message}" }
        throw e
    }

    private fun tryUnlockUserKey(uk: UserKeyDto, passphrases: UserKeyPassphrases, logger: Logger): UnlockedKey? = try {
        unlockUserKey(uk, passphrases)
    } catch (e: DecryptUnavailableException) {
        logger.warn { "skipped user key keyTag=${uk.id.hashCode()}: ${e.cause?.message}" }
        null
    }

    private fun unlockUserKey(uk: UserKeyDto, passphrases: UserKeyPassphrases): UnlockedKey {
        val passphrase = try {
            passphrases.forKey(uk)
        } catch (kue: KeyUnlockException) {
            throw DecryptUnavailableException("KEY_UNLOCK_FAILED", kue)
        }
        return try {
            BouncyCastleKeyUnlock.unlock(uk.privateKey, passphrase)
        } catch (kue: KeyUnlockException) {
            throw DecryptUnavailableException("KEY_UNLOCK_FAILED", kue)
        } finally {
            passphrase.fill(' ')
        }
    }

    /**
     * The account's addresses, or none when the address service fails: the user keys alone still
     * read most cards. A failure of the whole run is not such a failure and goes up (ADR-0029,
     * rule 5): a revoked session or a refused client version used to look like an account with
     * no address keys, and the run went on with keys missing (review 2026-12-27).
     */
    internal suspend fun fetchAddressesOrEmpty(
        addressesApi: ProtonAddressesApi,
        logger: Logger
    ) = try {
        addressesApi.getAddresses().addresses
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        if (t.endsTheRun()) throw t
        logger.warn(t) { "address fetch failed: ${t.javaClass.simpleName}" }
        emptyList()
    }

    /**
     * Returns the unlocked handle, or null if the address key cannot
     * be unlocked. Caller logs + skips. Two paths:
     *
     *   - **Modern**: `Token` is a PGP message encrypted to the user's
     *     primary public; decrypting it yields the address-key
     *     passphrase, accepted only when `Signature` verifies under the
     *     user's keys. [V] WebClients `addressKeys.ts`
     *     (`decryptAddressKeyToken` requires SIGNED_AND_VALID); ADR-0020
     *     amendment. A key whose Token is unsigned or wrongly signed is
     *     skipped: it joins neither the decryption nor the verification
     *     key set.
     *   - **Legacy v1**: `Token == null`; the address key was created
     *     before key-transparency and unlocks with the user
     *     `keyPassword` directly. [V] same WebClients file's
     *     `hasMigratedKeys=false` branch.
     */
    private fun tryUnlockAddressKey(
        ak: AddressKeyDto,
        userKeys: List<UnlockedKey>,
        openPgp: OpenPgpService,
        userKeyPasswordBytes: ByteArray,
        logger: Logger
    ): UnlockedKey? {
        val token = ak.token
        return if (token == null) {
            unlockLegacyV1(ak, userKeyPasswordBytes, logger)
        } else {
            unlockModern(ak, token, userKeys, openPgp, logger)
        }
    }

    private fun unlockLegacyV1(
        ak: AddressKeyDto,
        userKeyPasswordBytes: ByteArray,
        logger: Logger
    ): UnlockedKey? {
        val pp = String(userKeyPasswordBytes, Charsets.UTF_8).toCharArray()
        return try {
            BouncyCastleKeyUnlock.unlock(ak.privateKey, pp)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warn(t) { "skipped address key keyTag=${ak.id.hashCode()}$SUFFIX_LEGACY: ${t.javaClass.simpleName}" }
            null
        } finally {
            pp.fill(' ')
        }
    }

    // Four returns: no signature, undecryptable token, failed verification, unlock.
    @Suppress("ReturnCount")
    private fun unlockModern(
        ak: AddressKeyDto,
        token: String,
        userKeys: List<UnlockedKey>,
        openPgp: OpenPgpService,
        logger: Logger
    ): UnlockedKey? {
        val signature = ak.signature
        if (signature == null) {
            logger.warn { "skipped address key keyTag=${ak.id.hashCode()}: token has no signature" }
            return null
        }
        val tokenPlaintext = try {
            openPgp.decryptAndVerify(
                armoredMessage = token,
                detachedSignature = null,
                decryptionKeys = userKeys.flatMap { it.allPrivateKeys },
                verificationKeys = emptyList()
            ).plaintext
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val keyTag = ak.id.hashCode()
            logger.warn(t) { "skipped address key keyTag=$keyTag: token decrypt failed (${t.javaClass.simpleName})" }
            return null
        }
        // [U] Proton signs the Token as a detached signature over the token
        // text; a hex token has no line endings, so text and binary
        // canonicalisation agree. Anything but SIGNED_AND_VALID fails closed.
        val status = tokenSignatureStatus(tokenPlaintext, signature, userKeys, openPgp, logger)
        if (status != VerificationStatus.SIGNED_AND_VALID) {
            tokenPlaintext.fill(0)
            logger.warn { "skipped address key keyTag=${ak.id.hashCode()}: token signature $status" }
            return null
        }

        // [U] Token charset assumed US-ASCII (Proton ships hex-encoded
        // random bytes). If a future server ever delivers binary
        // Tokens, this conversion mis-encodes and the unlock fails;
        // the skip-and-continue policy keeps sync alive.
        val tokenChars = String(tokenPlaintext, Charsets.US_ASCII).toCharArray()
        return try {
            BouncyCastleKeyUnlock.unlock(ak.privateKey, tokenChars)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val keyTag = ak.id.hashCode()
            logger.warn(t) { "skipped address key keyTag=$keyTag: key unlock failed (${t.javaClass.simpleName})" }
            null
        } finally {
            tokenChars.fill(' ')
            tokenPlaintext.fill(0)
        }
    }
}

/** A signature that does not parse throws; that is one more key to skip, not the end of the run. */
private fun tokenSignatureStatus(
    tokenPlaintext: ByteArray,
    signature: String,
    userKeys: List<UnlockedKey>,
    openPgp: OpenPgpService,
    logger: Logger
): VerificationStatus = try {
    openPgp.verifyDetached(
        plaintext = tokenPlaintext,
        armoredSignature = signature,
        verificationKeys = userKeys.map { it.public },
        canonicalText = false,
        stripTrailingSpaces = false
    )
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    logger.warn(t) { "address key token signature unreadable (${t.javaClass.simpleName})" }
    VerificationStatus.SIGNED_INVALID
}
