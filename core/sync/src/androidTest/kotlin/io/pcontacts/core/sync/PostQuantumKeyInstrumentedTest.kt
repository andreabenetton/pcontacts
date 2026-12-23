// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.pcontacts.core.crypto.openpgp.BouncyCastleKeyUnlock
import io.pcontacts.core.crypto.openpgp.BouncyCastleOpenPgpService
import io.pcontacts.core.crypto.openpgp.VerificationStatus
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A post-quantum (v6) user key and its contact cards, made by Proton's OpenPGP library, on a real
 * Android runtime: the key opens, the cards read and verify, and what this code makes with the
 * key reads back (issue #112). The JVM test of the same vector is `CapturedVectorsTest` in
 * `:core:crypto`; this one answers whether the phone's runtime changes anything, without an
 * account that has such keys.
 */
@RunWith(AndroidJUnit4::class)
class PostQuantumKeyInstrumentedTest {

    private val vector: JSONObject = InstrumentationRegistry.getInstrumentation().context.assets
        .open("proton-crypto-vectors.json")
        .bufferedReader()
        .use { JSONObject(it.readText()).getJSONArray("openPgp") }
        .let { entries -> (0 until entries.length()).map(entries::getJSONObject) }
        .single { it.getString("operation") == "contactCards" }

    private val service = BouncyCastleOpenPgpService()
    private val key = BouncyCastleKeyUnlock.unlock(
        vector.getString("armoredPrivateKey"),
        vector.getString("passphrase").toCharArray()
    )
    private val verifiers = listOf(key.public)
    private val card = vector.getString("plaintext").toByteArray(Charsets.UTF_8)
    private val signedCard = vector.getString("signedText").toByteArray(Charsets.UTF_8)

    @Test fun the_key_opens_and_names_its_encryption_subkey() {
        assertEquals(vector.getString("keyDescription"), key.public.description)
        val encryptTo = key.encryptionPublicKeys.joinToString { it.keyIdHex.lowercase() }
        assertEquals(vector.getString("encryptionKeyId"), encryptTo)
    }

    @Test fun the_cards_Proton_made_read_and_verify() {
        val theirs = service.decryptAndVerify(
            armoredMessage = vector.getString("armoredMessage"),
            detachedSignature = vector.getString("armoredDetachedSignature"),
            decryptionKeys = key.allPrivateKeys,
            verificationKeys = verifiers
        )
        assertArrayEquals(card, theirs.plaintext)
        assertEquals(VerificationStatus.SIGNED_AND_VALID, theirs.verificationStatus)
        assertEquals(VerificationStatus.SIGNED_AND_VALID, verifySigned(vector.getString("armoredSignedSignature")))
    }

    @Test fun the_cards_this_code_makes_read_back_and_verify() {
        val ours = service.encryptAndSignDetached(card, key.encryptionPublicKeys, key.private)
        val readBack = service.decryptAndVerify(
            armoredMessage = ours.armoredMessage,
            detachedSignature = ours.armoredDetachedSignature,
            decryptionKeys = key.allPrivateKeys,
            verificationKeys = verifiers
        )
        assertArrayEquals(card, readBack.plaintext)
        assertEquals(VerificationStatus.SIGNED_AND_VALID, readBack.verificationStatus)
        val signature = service.signDetached(signedCard, key.private, canonicalText = true, stripTrailingSpaces = true)
        assertEquals(VerificationStatus.SIGNED_AND_VALID, verifySigned(signature))
    }

    private fun verifySigned(signature: String): VerificationStatus =
        service.verifyDetached(signedCard, signature, verifiers, canonicalText = true, stripTrailingSpaces = true)
}
