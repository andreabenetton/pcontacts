// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.feature.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LinkedImportListViewModelTest {

    private val rows = listOf(
        LinkedContactRow(1L, "Amy", "Device", inProton = true, newFields = 1),
        LinkedContactRow(2L, "Zoe", "WhatsApp, Signal", inProton = false, newFields = 1)
    )

    @Test fun scans_on_creation_and_filters_rows() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var scans = 0
        val vm = LinkedImportListViewModel(
            scan = {
                scans++
                rows
            },
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )
        assertEquals(LinkedImportListState.Scanning, vm.state.value)
        advanceUntilIdle()
        assertEquals(LinkedImportListState.Ready(rows), vm.state.value)
        assertEquals(1, scans)

        assertEquals(rows, rows.filteredBy(LinkedImportFilter.ALL))
        assertEquals(listOf(rows[1]), rows.filteredBy(LinkedImportFilter.NOT_IN_PROTON))
        assertEquals(listOf(rows[0]), rows.filteredBy(LinkedImportFilter.NEW_DETAILS))

        vm.setFilter(LinkedImportFilter.NEW_DETAILS)
        assertEquals(LinkedImportFilter.NEW_DETAILS, vm.filter.value)

        vm.rescan()
        advanceUntilIdle()
        assertEquals(2, scans)
    }

    @Test fun search_narrows_by_name_or_provider_case_insensitively() {
        assertEquals(listOf(rows[1]), rows.filteredBy(LinkedImportFilter.ALL, "zoe"))
        assertEquals(listOf(rows[1]), rows.filteredBy(LinkedImportFilter.ALL, "signal"))
        assertEquals(emptyList<LinkedContactRow>(), rows.filteredBy(LinkedImportFilter.NEW_DETAILS, "zoe"))
        assertEquals(rows, rows.filteredBy(LinkedImportFilter.ALL, "  "))
    }

    @Test fun the_moves_note_counts_selected_rows_a_filter_or_search_hides() {
        // Review 2026-12-24: only rows on screen were counted; the import takes the whole selection.
        val all = rows + LinkedContactRow(3L, "Bo", "Phone", inProton = false, newFields = 2, move = RowMove.MOVES)
        val selected = setOf(2L, 3L)

        assertEquals(0, all.filteredBy(LinkedImportFilter.ALL, "zoe").movesAmong(selected))
        assertEquals(1, all.movesAmong(selected))
        assertEquals(0, all.movesAmong(setOf(1L, 2L)))
    }

    @Test fun bulk_import_reports_progress_then_result_clears_selection_and_rescans() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var scans = 0
        var imported: List<Long>? = null
        val vm = LinkedImportListViewModel(
            scan = {
                scans++
                rows
            },
            importMany = { ids, progress ->
                imported = ids
                ids.forEachIndexed { i, _ -> progress(i + 1) }
                BulkResult(created = 1, enriched = 1, failed = 0)
            },
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )
        advanceUntilIdle()
        vm.toggleSelected(1L)
        vm.selectAll(listOf(1L, 2L))
        assertEquals(setOf(1L, 2L), vm.selected.value)
        vm.toggleSelected(2L)
        vm.selectAll(listOf(2L))

        vm.importSelected()
        assertEquals(BulkImportState.Running(0, 2), vm.bulk.value)
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L), imported)
        assertEquals(BulkImportState.Done(BulkResult(1, 1, 0)), vm.bulk.value)
        assertEquals(emptySet<Long>(), vm.selected.value)
        assertEquals(2, scans)

        vm.dismissBulkResult()
        assertEquals(BulkImportState.Idle, vm.bulk.value)
    }

    @Test fun a_moved_contact_stays_listed_with_its_status_after_the_bulk_import() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val doomed = LinkedContactRow(3L, "Bob", "Device", inProton = false, newFields = 1, move = RowMove.MOVES)
        var scans = 0
        val vm = LinkedImportListViewModel(
            // The first scan lists Bob; after the move the scan no longer does.
            scan = { if (scans++ == 0) rows + doomed else rows },
            importMany = { _, _ ->
                BulkResult(created = 0, enriched = 0, failed = 1, moved = 1, importedIds = setOf(3L))
            },
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )
        advanceUntilIdle()
        vm.selectAll(listOf(3L, 2L))

        vm.importSelected()
        advanceUntilIdle()

        val listed = (vm.state.value as LinkedImportListState.Ready).rows
        assertEquals(listOf("Amy", "Bob", "Zoe"), listed.map { it.name })
        assertEquals(mapOf(3L to ImportStatus.QUEUED), vm.statuses.value)
    }

    @Test fun an_imported_row_is_added_only_when_the_outbox_says_so_and_a_rescan_forgets_it() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val answers = mutableMapOf(1L to ImportStatus.SYNCED, 2L to ImportStatus.FAILED)
        val vm = LinkedImportListViewModel(
            scan = { rows },
            queryImportStatus = { answers[it] },
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )
        advanceUntilIdle()
        vm.toggleSelected(1L)
        vm.markImported(1L)
        vm.markImported(2L)
        assertEquals(mapOf(1L to ImportStatus.QUEUED, 2L to ImportStatus.QUEUED), vm.statuses.value)
        assertEquals(emptySet<Long>(), vm.selected.value)

        vm.updateSyncRunning(true)
        assertEquals(mapOf(1L to ImportStatus.SYNCING, 2L to ImportStatus.SYNCING), vm.statuses.value)

        vm.updateSyncRunning(false)
        advanceUntilIdle()
        assertEquals(mapOf(1L to ImportStatus.SYNCED, 2L to ImportStatus.FAILED), vm.statuses.value)

        vm.rescan()
        advanceUntilIdle()
        assertEquals(emptyMap<Long, ImportStatus>(), vm.statuses.value)
    }

    @Test fun a_finished_run_with_nothing_known_keeps_the_row_queued_never_added() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vm = LinkedImportListViewModel(scan = { rows }, scope = TestScope(dispatcher), workDispatcher = dispatcher)
        advanceUntilIdle()
        vm.markImported(1L)

        vm.updateSyncRunning(false)
        advanceUntilIdle()

        assertEquals(mapOf(1L to ImportStatus.QUEUED), vm.statuses.value)
    }

    @Test fun a_failing_scan_surfaces_the_exception_class_only() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vm = LinkedImportListViewModel(
            scan = { throw IllegalStateException("+39 333 leaked") },
            scope = TestScope(dispatcher),
            workDispatcher = dispatcher
        )
        advanceUntilIdle()
        assertEquals(LinkedImportListState.Failed("IllegalStateException"), vm.state.value)
    }

    @Test fun the_bulk_message_names_only_the_counts_above_zero() {
        assertEquals(
            listOf(R.string.linked_import_bulk_part_moved to 1),
            bulkResultParts(BulkResult(created = 0, enriched = 0, failed = 0, moved = 1))
        )
        assertEquals(
            listOf(R.string.linked_import_bulk_part_created to 2, R.string.linked_import_bulk_part_failed to 1),
            bulkResultParts(BulkResult(created = 2, enriched = 0, failed = 1))
        )
    }

    @Test fun an_imported_contact_in_conflict_points_to_the_conflicts_not_the_failed_changes() {
        assertEquals(SyncTone.WARN to R.string.linked_import_row_conflict, statusBadge(ImportStatus.CONFLICT))
        assertEquals(SyncTone.WARN to R.string.linked_import_row_failed, statusBadge(ImportStatus.FAILED))
    }

    @Test fun a_dialog_offering_a_move_does_not_promise_the_original_stays() {
        // Seen on the Pixel 2026-10-01: "The originals stay where they are" above "Move to Proton".
        assertEquals(R.string.linked_import_move_or_copy_detail, importDetailRes(creates = true, moves = true))
        assertEquals(R.string.linked_import_create_detail, importDetailRes(creates = true, moves = false))
        assertEquals(R.string.linked_import_review_detail, importDetailRes(creates = false, moves = false))
    }
}
