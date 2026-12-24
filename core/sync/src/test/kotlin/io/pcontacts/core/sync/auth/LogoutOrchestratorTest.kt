// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.auth

import android.accounts.Account
import io.pcontacts.core.proton.api.InMemorySession
import io.pcontacts.core.proton.api.auth.AuthRequest
import io.pcontacts.core.proton.api.auth.AuthResponse
import io.pcontacts.core.proton.api.auth.InfoRequest
import io.pcontacts.core.proton.api.auth.InfoResponse
import io.pcontacts.core.proton.api.auth.ProtonAuthApi
import io.pcontacts.core.proton.api.auth.RefreshRequest
import io.pcontacts.core.proton.api.auth.RefreshResponse
import io.pcontacts.core.proton.api.auth.SessionResponse
import io.pcontacts.core.proton.api.auth.TwoFactorRequest
import io.pcontacts.core.proton.api.auth.TwoFactorResponse
import io.pcontacts.core.storage.InMemorySecretStore
import io.pcontacts.core.storage.InMemoryUserPreferences
import io.pcontacts.core.storage.SecretStore
import io.pcontacts.core.storage.SecretStoreWriteException
import io.pcontacts.core.storage.db.dao.SyncStateDao
import io.pcontacts.core.storage.db.entity.ContactMapEntity
import io.pcontacts.core.storage.db.entity.SyncStateEntity
import io.pcontacts.core.sync.contacts.WriteFakeContactMapDao
import io.pcontacts.core.sync.contacts.WriteFakeOutboxDao
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LogoutOrchestratorTest {

    // The mockable android.jar no-ops the constructor, and the orchestrator reads `name`.
    private val account = Account("user@proton.me", "io.pcontacts.account").also {
        Account::class.java.getField("name").apply { isAccessible = true }.set(it, "user@proton.me")
    }
    private val session = InMemorySession(uid = "uid-1", accessToken = "tok")
    private val prefs = InMemoryUserPreferences().apply {
        lastSyncSuccessAtMillis = 42L
        lastSyncErrorCode = "io"
        syncProgressTotal = 9
        syncIntervalHours = 6L
    }
    private var accountRemovals = 0

    private class FakeAuthApi(
        private val revokeFails: Boolean = false,
        private val revokeHangs: Boolean = false,
        private val storeAtRevoke: SecretStore? = null
    ) : ProtonAuthApi {
        var revoked = 0
        var uidInStoreAtRevoke: String? = null
        override suspend fun createSession(): SessionResponse = error("unused")
        override suspend fun getInfo(request: InfoRequest): InfoResponse = error("unused")
        override suspend fun auth(request: AuthRequest): AuthResponse = error("unused")
        override suspend fun auth2FA(request: TwoFactorRequest): TwoFactorResponse = error("unused")
        override suspend fun refresh(request: RefreshRequest): RefreshResponse = error("unused")
        override suspend fun revoke() {
            if (revokeFails) throw IOException("offline")
            if (revokeHangs) awaitCancellation()
            uidInStoreAtRevoke = storeAtRevoke?.uid()
            revoked++
        }
    }

    private class FakeSyncStateDao : SyncStateDao {
        val deleted = ArrayList<String>()
        override suspend fun upsert(state: SyncStateEntity) = Unit
        override suspend fun get(name: String): SyncStateEntity? = null
        override suspend fun delete(name: String) { deleted += name }
    }

    private class ThrowingSecretStore : SecretStore by InMemorySecretStore() {
        override fun logout() = throw SecretStoreWriteException("logout")
    }

    private val contactMap = WriteFakeContactMapDao()
    private val syncState = FakeSyncStateDao()
    private var contactDeletes = 0
    private var adjustmentClears = 0

    private fun orchestrator(
        authApi: FakeAuthApi = FakeAuthApi(),
        secretStore: SecretStore = InMemorySecretStore().apply { setUid("uid-1") }
    ) = LogoutOrchestrator(
        authApi = authApi,
        secretStore = secretStore,
        session = session,
        contactMapDao = contactMap,
        outboxDao = WriteFakeOutboxDao(),
        syncStateDao = syncState,
        userPreferences = prefs,
        deleteAllContactsFor = {
            contactDeletes++
            3
        },
        removeAndroidAccount = {
            accountRemovals++
            true
        },
        clearAdjustments = { adjustmentClears++ }
    )

    @Test fun the_adjustment_notes_go_with_the_account_on_both_ways_out() = runTest {
        // Review 2026-12-24: proton_adjustment kept the leaving account's contact ids.
        orchestrator().logout(account)
        assertEquals(1, adjustmentClears)

        orchestrator().wipeAfterAccountRemoval(account.name)
        assertEquals(2, adjustmentClears)
    }

    @Test fun happy_path_runs_every_step_and_is_successful() = runTest {
        val api = FakeAuthApi()
        val store = InMemorySecretStore().apply { setUid("uid-1") }

        val result = orchestrator(api, store).logout(account)

        assertTrue(result.successful)
        assertEquals(3, result.contactsDeleted)
        assertTrue(result.androidAccountRemoved)
        assertEquals(1, api.revoked)
        assertNull(store.uid())
        assertNull(session.uid())
        assertEquals(1, accountRemovals)
    }

    @Test fun revoke_failure_is_non_fatal_and_still_wipes_and_removes_the_account() = runTest {
        val store = InMemorySecretStore().apply { setUid("uid-1") }

        val result = orchestrator(FakeAuthApi(revokeFails = true), store).logout(account)

        assertEquals(listOf(LogoutOrchestrator.LOGOUT_ERR_REVOKE), result.errors)
        assertTrue(result.androidAccountRemoved)
        assertNull(store.uid())
        assertEquals(1, accountRemovals)
    }

    @Test fun secret_store_failure_keeps_the_android_account_and_reports_the_error() = runTest {
        val result = orchestrator(secretStore = ThrowingSecretStore()).logout(account)

        assertFalse(result.successful)
        assertEquals(listOf(LogoutOrchestrator.LOGOUT_ERR_SECRETSTORE), result.errors)
        assertFalse(result.androidAccountRemoved)
        assertEquals(0, accountRemovals)
        assertNull(session.uid())
    }

    @Test fun without_a_session_the_revoke_is_skipped_and_the_local_wipe_still_succeeds() = runTest {
        val api = FakeAuthApi()
        session.clear()

        val result = orchestrator(api, InMemorySecretStore()).logout(account)

        assertEquals(0, api.revoked)
        assertTrue(result.successful)
        assertTrue(result.androidAccountRemoved)
    }

    @Test fun logout_clears_the_accounts_sync_state_but_keeps_device_preferences() = runTest {
        orchestrator().logout(account)

        assertEquals(0L, prefs.lastSyncSuccessAtMillis)
        assertNull(prefs.lastSyncErrorCode)
        assertEquals(0, prefs.syncProgressTotal)
        assertEquals(6L, prefs.syncIntervalHours)
    }

    @Test fun an_account_removed_outside_the_app_leaves_no_secret_no_mapping_and_no_session() = runTest {
        // Review 2026-12-24: removing the account in Android's settings ran no sign-out, so the
        // session stayed valid and the secrets and mappings stayed on the device.
        val store = InMemorySecretStore().apply { setUid("uid-1") }
        val api = FakeAuthApi(storeAtRevoke = store)
        contactMap.upsert(sampleMappingRow())

        val errors = orchestrator(api, store).wipeAfterAccountRemoval("user@proton.me")

        assertTrue(errors.isEmpty())
        assertNull(store.uid())
        assertNull(contactMap.findByProtonId("c1"))
        assertEquals(listOf("user@proton.me"), syncState.deleted)
        assertEquals(1, api.revoked)
        assertNull("the secrets were gone before the network was asked", api.uidInStoreAtRevoke)
        assertNull(session.uid())
        assertEquals(0L, prefs.lastSyncSuccessAtMillis)
        assertEquals("the provider removes the rows of an account that is gone", 0, contactDeletes)
        assertEquals(0, accountRemovals)
    }

    @Test fun a_revoke_that_does_not_answer_does_not_hold_up_the_wipe() = runTest {
        val store = InMemorySecretStore().apply { setUid("uid-1") }

        val errors = orchestrator(FakeAuthApi(revokeHangs = true), store)
            .wipeAfterAccountRemoval(accountName = null, revokeTimeoutMillis = 50)

        assertEquals(listOf(LogoutOrchestrator.LOGOUT_ERR_REVOKE), errors)
        assertNull(store.uid())
        assertNull(session.uid())
        assertTrue("no account name, no per-account row to delete", syncState.deleted.isEmpty())
    }

    @Test fun a_secret_store_that_cannot_be_wiped_still_gets_the_rest_wiped() = runTest {
        contactMap.upsert(sampleMappingRow())

        val errors = orchestrator(secretStore = ThrowingSecretStore()).wipeAfterAccountRemoval("user@proton.me")

        assertEquals(listOf(LogoutOrchestrator.LOGOUT_ERR_SECRETSTORE), errors)
        assertNull(contactMap.findByProtonId("c1"))
        assertNull(session.uid())
    }

    private fun sampleMappingRow() = ContactMapEntity(
        protonContactId = "c1",
        protonUid = null,
        androidRawContactId = 1L,
        modifyTime = 1L,
        contentHash = "h",
        isVerified = true,
        deleted = false,
        syncStatus = ContactMapEntity.Status.CLEAN,
        lastError = null,
        lastSyncedAt = 1L
    )
}
