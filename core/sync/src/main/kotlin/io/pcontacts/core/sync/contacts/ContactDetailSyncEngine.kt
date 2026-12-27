// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.accounts.Account
import android.content.OperationApplicationException
import io.pcontacts.core.contactswriter.ApplyResult
import io.pcontacts.core.contactswriter.ContactRow
import io.pcontacts.core.contactswriter.ExistingRawContacts
import io.pcontacts.core.contactswriter.ProtonLabel
import io.pcontacts.core.contactswriter.RawContactDiffer
import io.pcontacts.core.contactswriter.RawContactOpIntent
import io.pcontacts.core.logging.Logger
import io.pcontacts.core.logging.NoOpSink
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.contacts.ContactsMetadataPager
import io.pcontacts.core.proton.api.contacts.GetContactResponse
import io.pcontacts.core.proton.api.contacts.ProtonContactsApi
import io.pcontacts.core.proton.api.http.HumanVerificationRequiredException
import io.pcontacts.core.proton.api.labels.LabelType
import io.pcontacts.core.proton.api.labels.ProtonLabelsApi
import io.pcontacts.core.protoncontacts.ContactProcessor
import io.pcontacts.core.protoncontacts.DecryptedContact
import io.pcontacts.core.protoncontacts.PhotoHash
import io.pcontacts.core.storage.db.dao.ContactMapDao
import io.pcontacts.core.storage.db.entity.ContactMapEntity
import io.pcontacts.core.storage.db.entity.OutboxEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import retrofit2.HttpException

/** Contacts fetched, written and recorded together; a stopped run keeps every finished chunk (issue #70). */
private const val PULL_CHUNK = 50

/** Contact fetches in flight at once within a chunk. */
private const val FETCH_CONCURRENCY = 4

/**
 * Full-decrypt sync engine (plan §17 task 17, end-to-end). Per-contact
 * flow:
 *   1. Walk /contacts/v4/contacts → Map<sourceId, server modifyTime>.
 *   2. For each ID, cheap-skip if storedMapping.modifyTime ≥ server's
 *      (no fetch, no decrypt — just refresh `last_synced_at`).
 *   3. Otherwise GET /contacts/v4/contacts/{id} → full Cards[].
 *   4. ContactProcessor decrypts + merges Cards → DecryptedContact.
 *   5. DecryptedContactToRow projects to the MVP ContactRow shape.
 *   6. Hash-compare against the stored content_hash; skip writes when
 *      unchanged. Mapping rows still get a `last_synced_at` /
 *      `is_verified` / `proton_uid` refresh.
 *   7. RawContactDiffer + applier produce + apply ContactsContract ops.
 *   8. Reconcile the Room mapping with the post-apply RawContacts._IDs.
 *
 * Same IO seams and same idempotency
 * contract. Differs in that the displayName written to
 * ContactsContract comes from the decrypted SIGNED card's FN rather
 * than the email row's denormalised Name, and the per-contact
 * `is_verified` flag reflects whether every signed card verified.
 *
 * The two-tier skip (modifyTime first, content_hash second) means
 * second-run cost on an unchanged account is one /contacts listing
 * call — no per-contact fetches, no decrypt cycles.
 *
 * Self-healing invariant (ADR-0022): ContactsProvider is authoritative
 * for which local RawContacts exist; the Room mapping is only sync
 * metadata. Neither skip tier may fire when the provider no longer
 * holds a live row for the contact — the contact is refetched and the
 * RawContact recreated. A stale `androidRawContactId` is repaired to
 * the provider's live row, and duplicate rows sharing one SOURCE_ID
 * under our account are reconciled to a deterministic survivor.
 */
// The constructor parameter list is the DI seam surface (Bootstrap-wired
// function seams per CLAUDE.md); splitting it would hide the wiring.
@Suppress("LongParameterList")
class ContactDetailSyncEngine(
    private val metadataPager: ContactsMetadataPager,
    private val contactsApi: ProtonContactsApi,
    private val labelsApi: ProtonLabelsApi,
    private val processor: ContactProcessor,
    private val contactMapDao: ContactMapDao,
    private val readExisting: suspend (Account) -> ExistingRawContacts,
    private val applyIntents: suspend (Account, List<RawContactOpIntent>) -> ApplyResult,
    /**
     * True when a non-quarantined DELETE for this Proton contact is
     * queued in the outbox — the user deleted it locally and the
     * deletion hasn't been pushed yet. Guards self-healing recovery
     * against resurrecting an intentional deletion whose tombstone was
     * purged externally. Default false keeps fixtures that don't
     * exercise deletion simple.
     */
    private val hasPendingDelete: suspend (protonContactId: String) -> Boolean = { false },
    /** True while any non-quarantined outbox row exists for the contact; such a mapping is never an orphan. */
    private val hasLiveOutboxRow: suspend (protonContactId: String) -> Boolean = { false },
    /**
     * Reconciles ContactsContract.Groups rows for `account` against the
     * server-side label set; returns `Map<proton label id, local Groups._ID>`.
     * Defaults to a no-op that yields empty map — keeps the constructor
     * backward-compatible for any test fixture that doesn't care about
     * groups.
     */
    private val reconcileGroups: suspend (Account, List<ProtonLabel>) -> Map<String, Long> = { _, _ -> emptyMap() },
    /**
     * The labels of the account's groups that were deleted on the phone and are still there as
     * tombstones (ADR-0027, 2026-12-24). Deleting a group on the phone is not written back: the
     * provider dropped its members' memberships, [reconcileGroups] makes the group anew, and
     * every contact Proton has under such a label is written again.
     */
    private val deletedGroupLabels: suspend (Account) -> Set<String> = { emptySet() },
    /** Removes those tombstones, once every such contact has its memberships back. */
    private val purgeDeletedGroups: suspend (Account) -> Unit = {},
    /**
     * (phase, items done, phase total) — [SyncPhase.CHECKING] when the run
     * starts, [SyncPhase.DOWNLOADING] per contact that has to be fetched
     * (the total is those contacts, not the server's; each chunk is written
     * as the download goes on), [SyncPhase.SAVING] before the deletions are
     * written. A phase with nothing to do is skipped.
     */
    private val onProgress: (phase: SyncPhase, done: Int, total: Int) -> Unit = { _, _, _ -> },
    /**
     * Records the server state just written locally as the contact's
     * merge base (ADR-0017 §3); the write engine merges against it.
     * Called after the mapping row is upserted, never before.
     */
    private val saveMergeBase: suspend (protonContactId: String, DecryptedContact) -> Unit = { _, _ -> },
    /**
     * Digest of the photo bytes the provider holds for the RawContact,
     * read back after a write: the provider re-encodes inline photos, so
     * only this digest can tell a later local photo change apart from
     * the re-encoding (ADR-0017 second amendment).
     */
    private val readLocalPhotoHash: suspend (rawContactId: Long) -> String? = { null },
    /**
     * The GroupMembership rows the provider currently holds for a
     * RawContact. Consulted only while the label state is unknown (the
     * Labels call failed), so a rewrite keeps the memberships it cannot
     * recompute instead of wiping them.
     */
    private val readGroupRowIds: suspend (rawContactId: Long) -> List<Long> = { emptyList() },
    /**
     * Whether the outbox holds any row for the contact, queued or quarantined: the phone still
     * owns a change to it, so the pull must neither overwrite nor delete the row.
     */
    private val hasLocalMutation: suspend (protonContactId: String) -> Boolean = { false },
    /** The contact as the provider holds it; read only for the one-time v3 rewrite ([ExtraFieldsGuard]). */
    private val readLocalRow: suspend (rawContactId: Long, sourceId: String) -> ContactRow? = { _, _ -> null },
    /** Queues an UPDATE for the contact, so the next push carries what only the phone holds. */
    private val queueUpdate: suspend (protonContactId: String) -> Unit = {},
    /**
     * The RawContacts the user has edited or deleted and the push has not picked up yet: read right
     * before a chunk is written, so a row edited during the run is left for the next one.
     */
    private val readDirtyRawIds: suspend (Account) -> Set<Long> = { emptySet() },
    /**
     * The creates still queued, ready or not: whatever Proton holds for them is not settled yet,
     * so the pull neither rewrites their rows, recreates their contacts, nor inserts the contact a
     * create made before its recording was cut short (found by its minted UID) (ADR-0017, 2026-10-15).
     */
    private val queuedCreates: suspend () -> List<OutboxEntity> = { emptyList() },
    /** Drops the contact's queued DELETE: it was deleted on Proton too (ADR-0017, 2026-10-01). */
    private val dropQueuedDelete: suspend (protonContactId: String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val logger: Logger = RedactingLogger(tag = "ContactDetailSync", sink = NoOpSink)
) {

    // One pass per sync run, in the order the steps must happen; the throws
    // only rethrow cancellation and the 9001 gate (previously baselined).
    @Suppress("ThrowsCount", "LongMethod", "CyclomaticComplexMethod")
    suspend fun sync(account: Account): SyncReport {
        logger.info { "contact-detail sync start accountTag=${account.name?.hashCode()}" }
        val startedAt = clock()
        onProgress(SyncPhase.CHECKING, 0, 0)

        // 1a. Labels: fetch + reconcile ContactsContract.Groups before any
        //     contact write so per-contact GroupMembership rows have a
        //     valid local Groups._ID to point at. Failure is non-fatal but
        //     leaves the group state UNKNOWN (null, not empty): contacts
        //     written this run keep the memberships the provider already
        //     holds and are marked for a refetch, so the memberships are
        //     recomputed once labels are back. An empty label set is a
        //     known state and does delete local groups.
        var deletedLabels: Set<String> = emptySet()
        val labelMap: Map<String, Long>? = try {
            val labels = labelsApi.listLabels(LabelType.CONTACT_GROUP).labels
                .map { ProtonLabel(id = it.id, name = it.name.ifBlank { it.id }) }
            deletedLabels = deletedGroupLabels(account)
            reconcileGroups(account, labels)
        } catch (e: HumanVerificationRequiredException) {
            // Don't degrade to "sync without groups" — abort the whole sync so
            // ProtonSyncAdapter shows the captcha notification.
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (t.endsTheRun()) throw t
            logger.warn(t) { "labels fetch / reconcile failed; group state unknown this run, memberships kept" }
            deletedLabels = emptySet()
            null
        }
        if (deletedLabels.isNotEmpty()) {
            logger.warn { "${deletedLabels.size} group(s) deleted on the phone are made anew; their members are rewritten" }
        }

        // 1b. Cheap metadata enumeration → ID + ModifyTime + labelIds.
        val metadata = metadataPager.metadata().toList()
        val serverModifyTimes: Map<String, Long> = metadata.associate { it.id to it.modifyTime }
        val serverLabelIds: Map<String, List<String>> =
            metadata.associate { it.id to it.labelIds }
        val serverSourceIds = serverModifyTimes.keys
        val labelOfRow: Map<Long, String> = labelMap?.entries?.associate { (label, row) -> row to label }.orEmpty()

        // 2. Local state. ContactsProvider is authoritative for which
        //    RawContacts exist; the Room mapping is only sync metadata
        //    and converges to provider reality (repairMapping below).
        val existingState = readExisting(account)
        val queued = queuedCreates()
        val pendingCreates = queued
            .mapNotNull { it.protonContactId.removePrefix(LOCAL_ID_PREFIX).toLongOrNull() }
            .toSet()
        val pendingCreateUids = queued.mapNotNull { it.createUid }.toSet()
        val uidOf = metadata.associate { it.id to it.uid }
        val storedMappings: Map<String, ContactMapEntity> = contactMapDao.listLive()
            .associateBy { it.protonContactId }

        // 2a. Orphans (ADR-0022): a mapping whose contact is on neither
        //     side any more — typically left by a batch that failed after
        //     an earlier chunk deleted the row — is sync metadata for
        //     nothing. A queued change (a local-<id> create, any live
        //     outbox row) keeps its mapping.
        val orphans = storedMappings.keys.filter { id ->
            id !in serverSourceIds && id !in existingState.rowsBySourceId &&
                !id.startsWith(LOCAL_ID_PREFIX) && !hasLiveOutboxRow(id)
        }
        if (orphans.isNotEmpty()) {
            logger.warn { "dropping ${orphans.size} orphan mapping(s)" }
            contactMapDao.deleteByProtonIds(orphans)
        }

        // 2b. Canonical SOURCE_ID → _ID view + duplicate reconciliation.
        //     Several rows sharing one SOURCE_ID under our account is an
        //     invalid state (seen in the field after an external
        //     duplicate-cleanup pass); delete the extras, keep a
        //     deterministic survivor. DeleteRawContact uses the
        //     sync-adapter URI, so the cleanup leaves no DIRTY/DELETED
        //     state and never queues a Proton DELETE.
        val existing = HashMap<String, Long>(existingState.rowsBySourceId.size)
        val dedupeIntents = ArrayList<RawContactOpIntent>()
        for (sourceId in existingState.rowsBySourceId.keys) {
            val preferred = storedMappings[sourceId]?.androidRawContactId
            val canonical = existingState.canonicalId(sourceId, preferred) ?: continue
            existing[sourceId] = canonical
            val extras = existingState.duplicateIds(sourceId, canonical)
            if (extras.isNotEmpty()) {
                logger.warn {
                    "duplicate RawContacts (${extras.size} extras) reconciled to " +
                        "rawContactId=$canonical idTag=${sourceId.hashCode()}"
                }
                extras.mapTo(dedupeIntents) { RawContactOpIntent.DeleteRawContact(it) }
            }
        }

        // 3. Per-ID: cheap-skip (modifyTime) → fetch → decrypt → project →
        //    hash-skip (content_hash) → target list. The skips need no network,
        //    so they run first and the fetch pass knows how many contacts it has.
        val target = ArrayList<ContactRow>(serverSourceIds.size)
        val perContactMeta = HashMap<String, PerContactMeta>(serverSourceIds.size)
        val now = clock()
        var fetchFailures = 0
        var modifyTimeSkips = 0
        val toFetch = ArrayList<String>()
        // Rows the phone still owns a change to: never overwritten or deleted by this pull.
        val protectedIds = HashSet<String>()
        // Contacts whose phone row holds Proton's groups once this run's writes are in.
        val groupsWritten = HashSet<String>()

        for ((sourceId, serverModifyTime) in serverModifyTimes) {
            val liveRawId = existing[sourceId]
            // A deletion undone on the phone: the row is live again while its DELETE is queued.
            // The delete goes, and the contact syncs as any other (ADR-0017, 2026-10-01).
            val restoredRow = existingState.rowsBySourceId[sourceId].orEmpty().any { !it.deleted }
            val stored = storedMappings[sourceId]?.let { clearRestoredRemoval(it, liveRawId, restoredRow) }
            if (restoredRow && hasPendingDelete(sourceId)) {
                logger.info { "row restored on the phone; queued delete dropped idTag=${sourceId.hashCode()}" }
                dropQueuedDelete(sourceId)
            }
            val deletePending = stored != null && liveRawId == null &&
                hasPendingDelete(sourceId)
            if (deletePending) {
                // The user deleted this contact locally and the DELETE is
                // still queued (grace period) while the tombstone row is
                // already gone. Leave both sides alone — recreating it
                // here would resurrect an intentional deletion before it
                // propagates to Proton.
                logger.info { "skip: local delete pending push idTag=${sourceId.hashCode()}" }
                continue
            }
            if (stored != null && liveRawId == null && askBeforeRecreate(stored, existingState.hasRecycleBin)) {
                // The row vanished on a provider with a recycle bin: most likely the user
                // deleted it there. Not recreated; the user decides (ADR-0022, 2026-09-24).
                if (stored.lastError != LOCAL_REMOVED_CONFLICT) {
                    logger.warn { "RawContact missing on a provider with a recycle bin; asking idTag=${sourceId.hashCode()}" }
                    contactMapDao.markConflict(sourceId, LOCAL_REMOVED_CONFLICT)
                }
                continue
            }
            if (unsettledCreate(stored, liveRawId, pendingCreates) || uidOf[sourceId] in pendingCreateUids) {
                logger.info { "skip: its create is still queued idTag=${sourceId.hashCode()}" }
                protectedIds += sourceId
                continue
            }
            if (liveRawId != null && stored != null && locallyOwned(stored, sourceId)) {
                // A conflict awaiting the user's decision, or a change still queued or
                // quarantined for push: the server version must not replace the row
                // the user is still the owner of (ADR-0017 §3C).
                logger.info { "skip: unresolved local state idTag=${sourceId.hashCode()}" }
                protectedIds += sourceId
                continue
            }
            val storedFormatCurrent =
                stored?.contentHash?.startsWith(EmailSyncHash.FORMAT_PREFIX) == true
            val serverUnchanged = serverModifyTime > 0L && stored != null &&
                stored.modifyTime >= serverModifyTime
            val baseKnown = stored?.lastKnownServerPayload != null
            val skipEligible = serverUnchanged && storedFormatCurrent && baseKnown
            val labelBase = labelBaseOf(serverLabelIds[sourceId], labelMap, stored)
            // Under a label whose group was deleted on the phone, the membership is gone: rewrite.
            val membershipLost = serverLabelIds[sourceId].orEmpty().any { it in deletedLabels }
            val groupsRight = !membershipLost && skipEligible && liveRawId != null &&
                labelsSettled(stored, liveRawId, labelBase, labelOfRow)
            if (groupsRight) {
                // Cheap-skip: server says unchanged AND the stored hash
                // is in the current writer format AND the merge base is
                // stored AND the provider still holds the row. If the
                // hash format has rolled (Phase 12 hash bump for the chip
                // row) or the base is missing (first pull after the v3
                // upgrade), we fall through to fetch+rewrite even when
                // the server ModifyTime hasn't advanced — otherwise the
                // one-shot migration never lands. If the row vanished
                // (external app deleted it), we fall through so the
                // contact is recreated.
                modifyTimeSkips += 1
                val skipped = repairMapping(stored, liveRawId).copy(lastSyncedAt = now, serverLabelIds = labelBase)
                contactMapDao.upsert(skipped)
                continue
            }
            if (stored != null && liveRawId == null) {
                logger.warn { "RawContact missing for mapped contact; recreating idTag=${sourceId.hashCode()}" }
            }
            toFetch += sourceId
        }

        // 3a. Fetch, decrypt, write and record in chunks (issue #70): a run the system stops
        //     keeps every finished chunk, and the next run carries on from there instead of
        //     fetching everything again. Fetches within a chunk run in parallel.
        logger.info { "pull: ${toFetch.size} to fetch, $modifyTimeSkips skipped, ${serverSourceIds.size} on Proton" }
        var applied = ApplyResult(insertedContacts = 0, updatedContacts = 0, deletedContacts = 0)
        var processed = 0
        for ((chunkIndex, chunk) in toFetch.chunked(PULL_CHUNK).withIndex()) {
            val chunkStart = clock()
            val responses = fetchAll(chunk)
            val fetchedAt = clock()
            val chunkTarget = ArrayList<ContactRow>(chunk.size)
            for (sourceId in chunk) {
                onProgress(SyncPhase.DOWNLOADING, processed++, toFetch.size)
                val stored = storedMappings[sourceId]
                val liveRawId = existing[sourceId]
                val response = responses[sourceId]
                if (response == null) {
                    fetchFailures += 1
                    continue
                }
                // Decrypt + project. A single malformed/undecryptable contact
                // must not abort the whole sync — skip it (counted) and carry on,
                // otherwise one bad card on a large account fails every contact.
                val (decrypted, baseRow) = try {
                    val d = processor.process(response.contact)
                    d to DecryptedContactToRow.convert(d)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    fetchFailures += 1
                    logger.error(t) { "contact skipped (decrypt/parse failed) idTag=${sourceId.hashCode()}" }
                    continue
                }
                if (baseRow == null) {
                    fetchFailures += 1
                    logger.warn { "contact skipped (nothing representable) idTag=${sourceId.hashCode()}" }
                    continue
                }
                if (liveRawId != null && stored != null && keepsPhoneOnlyFields(stored, liveRawId, decrypted)) {
                    protectedIds += sourceId
                    continue
                }
                // Attach the contact's group memberships (translating Proton
                // LabelIDs → local Groups._ID via the reconciled labelMap); with
                // the label state unknown, keep what the provider holds.
                val groupRowIds = if (labelMap != null) {
                    serverLabelIds[sourceId].orEmpty().mapNotNull { labelId -> labelMap[labelId] }.sorted()
                } else {
                    liveRawId?.let { readGroupRowIds(it) }.orEmpty()
                }
                val row = if (groupRowIds.isEmpty()) baseRow else baseRow.copy(groupRowIds = groupRowIds)

                val newHash = EmailSyncHash.compute(row)
                val meta = PerContactMeta(
                    // Unknown group state: forget the server time so the next pull refetches the contact.
                    modifyTime = if (labelMap == null) 0L else response.contact.modifyTime,
                    verified = decrypted.verified,
                    signed = decrypted.signed,
                    protonUid = decrypted.protonUid,
                    hash = newHash,
                    decrypted = decrypted,
                    labelBase = labelBaseOf(serverLabelIds[sourceId], labelMap, stored)
                )
                perContactMeta[sourceId] = meta
                groupsWritten += sourceId

                if (stored != null && liveRawId != null && EmailSyncHash.matches(stored.contentHash, row)) {
                    // ModifyTime bumped but visible content unchanged, and the
                    // provider still holds the row. Refresh bookkeeping; no
                    // ContactsContract write needed. A matching hash means
                    // "the data hasn't changed", not "the row still exists" —
                    // with the row missing we fall through and recreate it.
                    contactMapDao.upsert(
                        repairMapping(stored, liveRawId).copy(
                            // The same content, hashed in the current format (the roll to v5).
                            contentHash = newHash,
                            modifyTime = meta.modifyTime,
                            isVerified = meta.verified,
                            isSigned = meta.signed,
                            protonUid = meta.protonUid,
                            syncStatus = ContactMapEntity.Status.CLEAN,
                            lastError = null,
                            lastSyncedAt = now,
                            serverLabelIds = meta.labelBase
                        )
                    )
                    saveMergeBase(sourceId, decrypted.copy(localPhotoHash = settledPhotoHash(account, liveRawId)))
                    continue
                }

                chunkTarget += row
            }
            if (chunkTarget.isNotEmpty()) {
                applied += writeChunk(account, chunkTarget, existing, serverSourceIds, perContactMeta, now)
                target += chunkTarget
            }
            logger.info {
                "pull: chunk ${chunkIndex + 1}, $processed/${toFetch.size} contacts, " +
                    "fetch ${fetchedAt - chunkStart} ms, write ${clock() - fetchedAt} ms"
            }
        }
        if (toFetch.isNotEmpty()) onProgress(SyncPhase.DOWNLOADING, toFetch.size, toFetch.size)

        // 3b. Rows the server no longer has while the phone still owns a change to them
        //     (or a CREATE is queued for the raw row): not deleted, marked as a conflict
        //     the user settles — keep the phone's version on Proton anew, or let it go.
        val rawIdsWithQueuedCreate = storedMappings.values
            .filter { it.protonContactId.startsWith(LOCAL_ID_PREFIX) }
            .map { it.androidRawContactId }
            .toSet() + pendingCreates
        for ((sourceId, rawId) in existing) {
            if (sourceId in serverSourceIds) continue
            if (hasPendingDelete(sourceId)) {
                // Deleted here and on Proton: both sides agree. The queued delete goes and the
                // row is not protected, so the diff below removes the tombstone.
                logger.info { "deleted on both sides; queued delete dropped idTag=${sourceId.hashCode()}" }
                dropQueuedDelete(sourceId)
                continue
            }
            val stored = storedMappings[sourceId]
            val owned = (stored != null && locallyOwned(stored, sourceId)) || rawId in rawIdsWithQueuedCreate
            if (!owned) continue
            protectedIds += sourceId
            // Missing from the listing is not "deleted on Proton" until Proton says so (ADR-0017, 2026-10-15).
            val deletedThere = stored != null && stored.lastError != SERVER_DELETED_CONFLICT && goneFromProton(sourceId)
            if (deletedThere) {
                logger.warn { "deleted on Proton while edited here; kept as a conflict idTag=${sourceId.hashCode()}" }
                contactMapDao.markConflict(sourceId, SERVER_DELETED_CONFLICT)
            }
        }

        // 4. Deletions — duplicate cleanup, then the rows Proton no longer has. Protected rows
        //    count as present on the server so the differ leaves them alone; the rows written
        //    above are in `existing` already and on the server, so nothing else is touched.
        val deletions = dedupeIntents + RawContactDiffer.diff(
            target = emptyList(),
            existing = existing,
            serverSourceIds = serverSourceIds + protectedIds
        ).filter { it !is RawContactOpIntent.DeleteContact || goneFromProton(it.sourceId) }
        if (deletions.isNotEmpty()) {
            // 5. A chunked batch that fails leaves the earlier chunks committed; the mappings
            //    of contacts those chunks deleted are dropped so they do not outlive their rows.
            onProgress(SyncPhase.SAVING, 0, 0)
            val result = try {
                applyIntents(account, deletions)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                dropMappingsOfDeletedRows(account, deletions)
                throw t
            }
            // What was asked is not what was deleted: a row edited meanwhile stays (ADR-0010, 2026-11-18).
            applied += result.copy(deletedContacts = dropMappingsOfDeletedRows(account, deletions))
        }

        if (deletedLabels.isNotEmpty()) {
            val restored = groupsWritten - applied.tooLargeSourceIds.toSet()
            settleDeletedGroups(account, deletedLabels, serverLabelIds, restored)
        }

        val deletedCount = applied.deletedContacts
        val unchanged = (serverSourceIds.size - target.size - fetchFailures).coerceAtLeast(0)
        val unverified = contactMapDao.countUnverified()
        val wrote = target.isNotEmpty() || deletions.isNotEmpty()
        val writes = if (wrote) {
            "inserted=${applied.insertedContacts} updated=${applied.updatedContacts} deleted=$deletedCount "
        } else {
            "no writes; "
        }
        logger.info {
            "contact-detail sync done — $writes" +
                "unchanged=$unchanged modifyTimeSkips=$modifyTimeSkips fetchFailures=$fetchFailures " +
                "tooLarge=${applied.tooLargeSourceIds.size} " +
                "unverified=$unverified in ${clock() - startedAt} ms"
        }
        return SyncReport(
            totalServer = serverSourceIds.size,
            inserted = applied.insertedContacts,
            updated = applied.updatedContacts,
            deleted = deletedCount,
            unchanged = unchanged,
            unverifiedCount = unverified,
            failed = fetchFailures + applied.tooLargeSourceIds.size
        )
    }

    /** One chunk's contacts, fetched in parallel; null for a contact whose fetch failed (logged). */
    private suspend fun fetchAll(ids: List<String>): Map<String, GetContactResponse?> = coroutineScope {
        val gate = Semaphore(FETCH_CONCURRENCY)
        ids.map { id -> async { id to gate.withPermit { fetchOne(id) } } }.awaitAll().toMap()
    }

    private suspend fun fetchOne(id: String): GetContactResponse? = try {
        contactsApi.getContact(id)
    } catch (e: HumanVerificationRequiredException) {
        // 9001 on /contacts/v4/contacts/{id}: every other fetch hits the same gate. Abort so the
        // SyncAdapter notifies the user once instead of looping N times.
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        if (t.endsTheRun()) throw t
        logger.error(t) { "contact skipped (fetch failed) idTag=${id.hashCode()}" }
        null
    }

    /**
     * Writes one chunk's rows and records them (mapping, then merge base), so the chunk is done
     * even if the run stops afterwards. Creates and updates only: every id already on the
     * phone counts as kept, and deletions wait for the end of the run.
     */
    @Suppress("LongParameterList")
    private suspend fun writeChunk(
        account: Account,
        rows: List<ContactRow>,
        existing: MutableMap<String, Long>,
        serverSourceIds: Set<String>,
        perContactMeta: MutableMap<String, PerContactMeta>,
        now: Long
    ): ApplyResult {
        // A row the user edited since the run began is not overwritten: the next run merges it
        // (ADR-0017, 2026-10-15). An edit after this check fails the batch through the update's
        // assert (ADR-0010, 2026-11-17); what the phone holds is then read again, once.
        var writable = notEdited(account, rows, existing)
        val result = try {
            applyRows(account, writable, existing, serverSourceIds)
        } catch (_: OperationApplicationException) {
            logger.info { "pull: a row was edited while its batch was written; checking the rows again" }
            existing.putAll(readExisting(account).canonicalIds())
            writable = notEdited(account, rows, existing)
            applyRows(account, writable, existing, serverSourceIds)
        }
        // A contact too large to hand to the provider was left out (ADR-0010, 2026-11-18). It is
        // not recorded as written, so it counts as failed and every run tries it again.
        if (result.tooLargeSourceIds.isNotEmpty()) {
            logger.warn { "pull: ${result.tooLargeSourceIds.size} contact(s) too large for the phone's contacts, not written" }
            writable = writable.filter { it.sourceId !in result.tooLargeSourceIds }
        }
        val fresh = readExisting(account).canonicalIds()
        for (row in writable) {
            val rawId = fresh[row.sourceId]
            if (rawId == null) {
                logger.warn { "post-apply read missed source-id; skipping mapping refresh" }
                continue
            }
            existing[row.sourceId] = rawId
            val meta = perContactMeta.remove(row.sourceId) ?: continue
            contactMapDao.upsert(
                ContactMapEntity(
                    protonContactId = row.sourceId,
                    protonUid = meta.protonUid,
                    androidRawContactId = rawId,
                    modifyTime = meta.modifyTime,
                    contentHash = meta.hash,
                    isVerified = meta.verified,
                    isSigned = meta.signed,
                    deleted = false,
                    syncStatus = ContactMapEntity.Status.CLEAN,
                    lastError = null,
                    lastSyncedAt = now,
                    serverLabelIds = meta.labelBase
                )
            )
            saveMergeBase(row.sourceId, meta.decrypted.copy(localPhotoHash = settledPhotoHash(account, rawId)))
        }
        return result
    }

    private operator fun ApplyResult.plus(other: ApplyResult) = ApplyResult(
        insertedContacts = insertedContacts + other.insertedContacts,
        updatedContacts = updatedContacts + other.updatedContacts,
        deletedContacts = deletedContacts + other.deletedContacts,
        totalOpsApplied = totalOpsApplied + other.totalOpsApplied,
        tooLargeSourceIds = tooLargeSourceIds + other.tooLargeSourceIds
    )

    /**
     * Ends the recovery of groups deleted on the phone (ADR-0027, 2026-12-24): their tombstones
     * are removed once every contact Proton has under one of [deletedLabels] was [rewritten] by
     * this run, memberships included. A contact this run left alone (a change of its own still
     * queued, a conflict, a failed fetch) keeps the tombstones for the next run; while they
     * stay, the push sends nothing for those labels, so a membership still missing is not read
     * as one the user removed.
     */
    private suspend fun settleDeletedGroups(
        account: Account,
        deletedLabels: Set<String>,
        serverLabelIds: Map<String, List<String>>,
        rewritten: Set<String>
    ) {
        val waiting = serverLabelIds.count { (id, labels) -> id !in rewritten && labels.any { it in deletedLabels } }
        if (waiting > 0) {
            logger.warn { "$waiting contact(s) still wait for the memberships of a group deleted on the phone" }
            return
        }
        purgeDeletedGroups(account)
    }

    /**
     * The group base to store for a contact (ADR-0027): Proton's labels when they were read
     * this run, else whatever is stored (the label state is unknown).
     */
    private fun labelBaseOf(
        serverLabels: List<String>?,
        labelMap: Map<String, Long>?,
        stored: ContactMapEntity?
    ): String? = if (labelMap != null) GroupMembershipPusher.joined(serverLabels.orEmpty()) else stored?.serverLabelIds

    /**
     * Whether skipping the contact leaves its groups right (ADR-0027): the stored base already
     * matches Proton's labels, or it is still unknown (the first pull after the upgrade) while
     * the phone shows exactly Proton's groups. Otherwise the contact is fetched and rewritten:
     * a group changed on the web does not always move ModifyTime (`[U]`).
     */
    private suspend fun labelsSettled(
        stored: ContactMapEntity,
        liveRawId: Long,
        labelBase: String?,
        labelOfRow: Map<Long, String>
    ): Boolean {
        if (stored.serverLabelIds == labelBase) return true
        if (stored.serverLabelIds != null) return false
        val phone = GroupMembershipPusher.joined(readGroupRowIds(liveRawId).mapNotNull { labelOfRow[it] })
        return phone == labelBase
    }

    /**
     * A vanished row is put to the user instead of recreated when the question is already
     * open, or when the provider has a recycle bin — unless a refetch was asked for (content
     * hash cleared: "put it back", or a cancelled deletion), which recreates as before.
     */
    private fun askBeforeRecreate(stored: ContactMapEntity, hasRecycleBin: Boolean): Boolean =
        stored.lastError == LOCAL_REMOVED_CONFLICT || (hasRecycleBin && stored.contentHash.isNotEmpty())

    /**
     * A removed contact whose row is back (restored from the bin) no longer needs the user's
     * choice. Neither does a deletion held back for the user once its row is live again
     * ([rowIsLive]; [rawId] alone may be the tombstone): the deletion was undone, by the user or
     * by a "Keep Proton's version" stopped before its answer was recorded ([answerConflict]).
     * Proton's copy is then written to the row again.
     */
    private suspend fun clearRestoredRemoval(
        stored: ContactMapEntity,
        rawId: Long?,
        rowIsLive: Boolean
    ): ContactMapEntity {
        if (rawId == null) return stored
        val id = stored.protonContactId
        if (stored.lastError == LOCAL_REMOVED_CONFLICT) {
            logger.info { "removed contact is back; question dropped idTag=${id.hashCode()}" }
            contactMapDao.resolveConflict(id)
            return stored.copy(syncStatus = ContactMapEntity.Status.CLEAN, lastError = null)
        }
        if (!rowIsLive || !isHeldDeleteConflict(stored.lastError)) return stored
        logger.info { "deleted contact is live again; question dropped idTag=${id.hashCode()}" }
        contactMapDao.resolveConflict(id)
        contactMapDao.forceRefetch(id)
        val settled = stored.copy(syncStatus = ContactMapEntity.Status.CLEAN, lastError = null)
        return settled.copy(modifyTime = 0L, contentHash = "")
    }

    /**
     * The one-time rewrite after the hash format rolled (ADR-0023, 2026-09-24): true when the
     * phone holds new-field values Proton lacks — an UPDATE is queued so the push carries them —
     * or holds a different birthday or anniversary — a conflict for the user. Either way the
     * row is not rewritten this run.
     */
    private suspend fun keepsPhoneOnlyFields(
        stored: ContactMapEntity,
        liveRawId: Long,
        server: DecryptedContact
    ): Boolean {
        val rolled = stored.contentHash.isNotEmpty() && !stored.contentHash.startsWith(EmailSyncHash.FORMAT_PREFIX)
        if (!rolled) return false
        val local = readLocalRow(liveRawId, stored.protonContactId) ?: return false
        val idTag = stored.protonContactId.hashCode()
        return when (val verdict = ExtraFieldsGuard.judge(local, server)) {
            ExtraFieldsGuard.Verdict.Rewrite -> false
            ExtraFieldsGuard.Verdict.PushFirst -> {
                logger.info { "phone-only fields kept; update queued before the rewrite idTag=$idTag" }
                queueUpdate(stored.protonContactId)
                true
            }
            is ExtraFieldsGuard.Verdict.Clash -> {
                logger.warn { "phone and Proton differ on ${verdict.fields}; asking idTag=$idTag" }
                contactMapDao.markConflict(stored.protonContactId, "conflict: " + verdict.fields.joinToString(", "))
                true
            }
        }
    }

    /** A conflict awaiting the user, or any outbox row (queued or quarantined) for the contact. */
    /**
     * `[U]` Proton's paging is not known to be stable while contacts change: a contact missing
     * from the listing is deleted here only once Proton answers that it does not exist. Any other
     * answer keeps the row for the next run (ADR-0017, 2026-10-15).
     */
    private suspend fun goneFromProton(id: String): Boolean = try {
        contactsApi.getContact(id)
        logger.warn { "contact missing from the listing is still on Proton; not deleted idTag=${id.hashCode()}" }
        false
    } catch (e: HttpException) {
        isGoneOnProton(e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: HumanVerificationRequiredException) {
        throw e
    } catch (t: Throwable) {
        if (t.endsTheRun()) throw t
        logger.warn { "deletion check failed (${t.javaClass.simpleName}); row kept idTag=${id.hashCode()}" }
        false
    }

    /**
     * A contact whose phone row still waits for its create to be recorded: the row carries the
     * SOURCE_ID already ([liveRawId]) or not yet (the mapping points at it, the row has none).
     */
    private fun unsettledCreate(stored: ContactMapEntity?, liveRawId: Long?, pendingCreates: Set<Long>): Boolean =
        (liveRawId ?: stored?.androidRawContactId) in pendingCreates

    private suspend fun locallyOwned(stored: ContactMapEntity, sourceId: String): Boolean =
        stored.syncStatus == ContactMapEntity.Status.CONFLICT || hasLocalMutation(sourceId)

    /**
     * Points the Room mapping at the RawContact the provider actually
     * holds. A stale androidRawContactId (e.g. an external app removed
     * and recreated the row) converges here without rewriting contact
     * data.
     */
    private fun repairMapping(stored: ContactMapEntity, liveRawId: Long): ContactMapEntity {
        if (stored.androidRawContactId == liveRawId) return stored
        logger.info {
            "mapping repaired: rawContactId ${stored.androidRawContactId} -> $liveRawId " +
                "idTag=${stored.protonContactId.hashCode()}"
        }
        return stored.copy(androidRawContactId = liveRawId)
    }

    /**
     * Drops the mapping of every contact whose row [intents] really deleted, and returns how
     * many. A delete leaves a row edited on the phone since the run looked at it (ADR-0010,
     * 2026-11-18): that row keeps its mapping, so the next run finds the edit as a change to a
     * contact Proton no longer has, which the user settles (review 2026-11-18, R2). It also
     * serves a batch that failed part-way: only what is gone loses its mapping.
     */
    private suspend fun dropMappingsOfDeletedRows(account: Account, intents: List<RawContactOpIntent>): Int {
        val present = readExisting(account).rowsBySourceId.keys
        val (kept, gone) = intents.filterIsInstance<RawContactOpIntent.DeleteContact>()
            .map { it.sourceId }
            .partition { it in present }
        if (kept.isNotEmpty()) {
            logger.warn { "pull: ${kept.size} row(s) gone from Proton were edited on the phone and kept" }
        }
        if (gone.isNotEmpty()) contactMapDao.deleteByProtonIds(gone)
        return gone.size
    }

    private suspend fun notEdited(account: Account, rows: List<ContactRow>, existing: Map<String, Long>): List<ContactRow> {
        val edited = readDirtyRawIds(account)
        val writable = rows.filter { existing[it.sourceId] !in edited }
        if (writable.size < rows.size) {
            logger.info { "pull: ${rows.size - writable.size} row(s) edited on the phone during the run left for the next" }
        }
        return writable
    }

    private suspend fun applyRows(
        account: Account,
        rows: List<ContactRow>,
        existing: Map<String, Long>,
        serverSourceIds: Set<String>
    ): ApplyResult = applyIntents(
        account,
        RawContactDiffer.diff(target = rows, existing = existing, serverSourceIds = serverSourceIds + existing.keys)
    )

    /**
     * The phone's photo digest for a merge base: null when the phone has no photo, and
     * [PhotoHash.UNKNOWN] when the row was edited after it was read. The digest
     * may then be of a new photo, and as the baseline it would make that photo read as unchanged
     * (review 2026-11-17, F4); and null would make a photo just removed read as "never had one"
     * (review 2026-11-18, R1). Read first, check DIRTY after, so a row still clean proves the
     * digest predates any edit.
     */
    private suspend fun settledPhotoHash(account: Account, rawContactId: Long): String? {
        val digest = readLocalPhotoHash(rawContactId)
        return if (rawContactId in readDirtyRawIds(account)) PhotoHash.UNKNOWN else digest
    }

    private data class PerContactMeta(
        val modifyTime: Long,
        val verified: Boolean,
        /** Proton's copy has a card meant to be signed (review 2026-11-17, F7). */
        val signed: Boolean,
        val protonUid: String?,
        val hash: String,
        /** Heap only, same lifetime as the target row; becomes the sealed merge base after the write. */
        val decrypted: DecryptedContact,
        /** The group base to store (ADR-0027). */
        val labelBase: String?
    )
}
