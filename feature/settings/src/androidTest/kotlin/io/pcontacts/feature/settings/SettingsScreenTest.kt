// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.feature.settings

import android.content.ClipboardManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsScreenTest {

    @get:Rule val composeRule = createComposeRule()

    private fun viewModel(
        syncNow: suspend () -> SettingsActionResult = { SettingsActionResult.Success("Sync requested") },
        signOut: suspend () -> SettingsActionResult = { SettingsActionResult.Success() },
        queryVerificationStats: suspend () -> VerificationStats? = { null },
        queryUnsignedContacts: suspend () -> List<UnverifiedContactSummary> = { emptyList() },
        queryOutboxStats: suspend () -> OutboxStats = { OutboxStats(0, 0) },
        queryPendingDeletes: suspend () -> List<PendingDelete> = { emptyList() },
        queryConflicts: suspend () -> List<ConflictInfo> = { emptyList() },
        cancelDelete: suspend (String) -> Unit = {},
        resolveConflict: suspend (String, ConflictResolution) -> Unit = { _, _ -> },
        querySystemContactsAccessApps: suspend () -> List<ContactsAccessApp> = { emptyList() }
    ): SettingsViewModel {
        val dispatcher = UnconfinedTestDispatcher()
        return SettingsViewModel(
            syncNow = syncNow,
            signOut = signOut,
            queryVerificationStats = queryVerificationStats,
            queryUnsignedContacts = queryUnsignedContacts,
            queryOutboxStats = queryOutboxStats,
            queryPendingDeletes = queryPendingDeletes,
            queryConflicts = queryConflicts,
            cancelDelete = cancelDelete,
            resolveConflict = resolveConflict,
            querySystemContactsAccessApps = querySystemContactsAccessApps,
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )
    }

    @Test
    fun initial_idle_state_shows_title_and_buttons() {
        val vm = viewModel()
        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.onNodeWithText("Sync interval").assertIsDisplayed()
        composeRule.onNodeWithText("Sync now").assertIsDisplayed()
        // The sign-out button sits at the bottom; on tall-inset images (API 35) it starts off-screen.
        composeRule.onNodeWithText("Sign out").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun tapping_the_bitcoin_address_copies_it() {
        val vm = viewModel()
        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.onNode(hasContentDescription("support_btc_address")).performScrollTo().performClick()
        composeRule.waitForIdle()

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        var copied: String? = null
        // On the main thread: before API 28 the clipboard service needs a Looper to be created.
        instrumentation.runOnMainSync {
            val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
            copied = clip?.getItemAt(0)?.text?.toString()
        }
        assertEquals(context.getString(R.string.support_btc_address), copied)
    }

    @Test
    fun sync_now_shows_progress_then_done() {
        val gate = CompletableDeferred<SettingsActionResult>()
        val vm = viewModel(syncNow = { gate.await() })

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.onNodeWithText("Sync now").performClick()
        composeRule.waitForIdle()

        // While syncing, button should be disabled
        composeRule.onNodeWithText("Sync now").assertIsNotEnabled()

        gate.complete(SettingsActionResult.Success("Sync requested"))
        composeRule.waitForIdle()

        // The request went through: the card reports the run the framework is about to start,
        // and the button stays disabled until the sync observer reports it finished.
        composeRule.onNodeWithText("Sync in progress…").assertIsDisplayed()
        composeRule.onNodeWithText("Sync now").assertIsNotEnabled()
        vm.updateSyncRunning(false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sync now").assertIsEnabled()
    }

    @Test
    fun sync_now_failure_shows_error() {
        val vm = viewModel(
            syncNow = { SettingsActionResult.Failure("no_account") }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.onNodeWithText("Sync now").performClick()
        composeRule.waitForIdle()

        composeRule.onNode(hasText("no_account", substring = true))
            .assertIsDisplayed()
    }

    @Test
    fun os_apps_notice_links_the_rom_explanation_instead_of_showing_a_placeholder() {
        var opened = 0
        val vm = viewModel(
            querySystemContactsAccessApps = { listOf(ContactsAccessApp("Dialer", "com.example.dialer")) }
        )
        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}, onOpenDeGoogledRoms = { opened++ }))
        }
        composeRule.onNodeWithText("%1\$s", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("de-Googled ROM", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.clickLink("de-Googled ROM")
        assertEquals(1, opened)
    }

    @Test
    fun sign_out_shows_progress_then_calls_callback() {
        val gate = CompletableDeferred<SettingsActionResult>()
        var signedOutCalled = false
        val vm = viewModel(signOut = { gate.await() })

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = { signedOutCalled = true }))
        }
        composeRule.onNodeWithText("Sign out").performScrollTo().performClick()
        confirmSignOut()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Sign out").assertIsNotEnabled()

        gate.complete(SettingsActionResult.Success())
        composeRule.waitForIdle()

        assertTrue(signedOutCalled)
    }

    /** A sync that keeps failing and retrying used to keep "Sign out" greyed out (issue #121). */
    @Test
    fun sign_out_stays_available_while_a_sync_runs() {
        var signOutCalls = 0
        val vm = viewModel(
            signOut = {
                signOutCalls++
                SettingsActionResult.Success()
            }
        )
        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        vm.updateSyncRunning(true)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Sync now").assertIsNotEnabled()
        composeRule.onNodeWithText("Sign out").performScrollTo().assertIsEnabled().performClick()
        confirmSignOut()
        composeRule.waitForIdle()

        assertEquals(1, signOutCalls)
    }

    private fun confirmSignOut() {
        composeRule.onNode(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
    }

    @Test
    fun sign_out_asks_first_and_cancel_keeps_the_account() {
        var signOuts = 0
        val vm = viewModel(
            signOut = {
                signOuts++
                SettingsActionResult.Success()
            }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.onNodeWithText("Sign out").performScrollTo().performClick()
        composeRule.onNodeWithText("Sign out?").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        assertEquals(0, signOuts)
        composeRule.onNodeWithText("Sign out?").assertDoesNotExist()
    }

    @Test
    fun sign_out_failure_shows_error() {
        val vm = viewModel(
            signOut = { SettingsActionResult.Failure("missing_contacts_permission") }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.onNodeWithText("Sign out").performScrollTo().performClick()
        confirmSignOut()
        composeRule.waitForIdle()

        composeRule.onNode(hasText("missing_contacts_permission", substring = true))
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun outbox_banner_shows_pending_count() {
        val vm = viewModel(
            queryOutboxStats = { OutboxStats(pending = 3, quarantined = 0) }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNode(hasText("3 changes pending sync", substring = true))
            .assertIsDisplayed()
    }

    @Test
    fun outbox_banner_shows_quarantined_count() {
        val vm = viewModel(
            queryOutboxStats = { OutboxStats(pending = 0, quarantined = 2) }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNode(hasText("2 changes failed permanently", substring = true))
            .assertIsDisplayed()
    }

    @Test
    fun pending_delete_banner_shows_with_cancel() {
        val vm = viewModel(
            queryPendingDeletes = { listOf(PendingDelete("ct-abc123def456", 1000L)) }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNode(hasText("1 contact scheduled for deletion", substring = true))
            .assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
    }

    @Test
    fun cancel_pending_delete_calls_seam() {
        val cancelled = mutableListOf<String>()
        val vm = viewModel(
            queryPendingDeletes = { listOf(PendingDelete("ct-abc123def456", 1000L)) },
            cancelDelete = { cancelled += it }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("ct-abc123def456"), cancelled)
    }

    /** A batch of deletions held for confirmation (ADR-0017, 2026-12-24): the row says so, the dialog settles it. */
    @Test
    fun a_held_batch_of_deletions_is_confirmed_from_its_dialog() {
        var confirmations = 0
        val dispatcher = UnconfinedTestDispatcher()
        val vm = SettingsViewModel(
            syncNow = { SettingsActionResult.Success() },
            signOut = { SettingsActionResult.Success() },
            queryPendingDeletes = { List(11) { PendingDelete("ct-$it", 1000L, held = true) } },
            confirmHeldDeletes = { confirmations++ },
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNode(hasText("need your confirmation", substring = true)).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Keep all").assertIsDisplayed()
        composeRule.onNodeWithText("Delete on Proton").performClick()
        composeRule.waitForIdle()

        assertEquals(1, confirmations)
    }

    @Test
    fun conflict_banner_shows_with_resolve_button() {
        val vm = viewModel(
            queryConflicts = { listOf(ConflictInfo("ct-1", "Alice", "fullName")) }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNode(hasText("1 contact with sync conflicts", substring = true))
            .assertIsDisplayed()
        composeRule.onNodeWithText("Resolve").assertIsDisplayed()
    }

    @Test
    fun conflict_resolution_dialog_shows_options() {
        val vm = viewModel(
            queryConflicts = { listOf(ConflictInfo("ct-1", "Alice", "fullName")) }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Resolve").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Resolve conflict").assertIsDisplayed()
        composeRule.onNodeWithText("Use phone version").assertIsDisplayed()
        composeRule.onNodeWithText("Use Proton version").assertIsDisplayed()
    }

    @Test
    fun resolve_conflict_use_local_calls_seam() {
        val resolved = mutableListOf<Pair<String, ConflictResolution>>()
        val vm = viewModel(
            queryConflicts = { listOf(ConflictInfo("ct-1", "Alice", "fullName")) },
            resolveConflict = { id, res -> resolved += id to res }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Resolve").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Use phone version").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("ct-1" to ConflictResolution.USE_LOCAL), resolved)
    }

    @Test
    fun verification_warning_shows_when_unverified_contacts_exist() {
        val vm = viewModel(
            queryVerificationStats = { VerificationStats(totalContacts = 10, unverifiedContacts = 3) }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNode(hasText("3 of 10 contacts could not be verified", substring = true))
            .assertIsDisplayed()
    }

    @Test
    fun unsigned_contacts_show_a_neutral_row_that_opens_their_list() {
        val vm = viewModel(
            queryUnsignedContacts = {
                listOf(
                    UnverifiedContactSummary(5L, "ct-5", "Eve", null),
                    UnverifiedContactSummary(6L, "ct-6", "Mallory", null)
                )
            }
        )

        composeRule.setContent {
            SettingsScreen(vm, SettingsActions(onSignedOut = {}))
        }
        composeRule.waitForIdle()

        composeRule.onNode(hasText("2 contacts have no signature", substring = true)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Contacts without a signature").assertIsDisplayed()
        composeRule.onNodeWithText("Mallory").assertIsDisplayed()
    }
}
