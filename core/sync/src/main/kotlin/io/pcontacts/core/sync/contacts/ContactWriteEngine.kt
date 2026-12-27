// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.accounts.Account
import io.pcontacts.core.contactswriter.ContactRow
import io.pcontacts.core.contactswriter.DirtyContact
import io.pcontacts.core.contactswriter.DirtyContactReader
import io.pcontacts.core.contactswriter.DirtyFlagClearer
import io.pcontacts.core.contactswriter.RawContactDataReader
import io.pcontacts.core.logging.Logger
import io.pcontacts.core.logging.NoOpSink
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.contacts.BulkDeleteRequest
import io.pcontacts.core.proton.api.contacts.BulkDeleteResponse
import io.pcontacts.core.proton.api.contacts.ContactCardBundle
import io.pcontacts.core.proton.api.contacts.ContactCardDto
import io.pcontacts.core.proton.api.contacts.ContactDto
import io.pcontacts.core.proton.api.contacts.ContactsMetadataPager
import io.pcontacts.core.proton.api.contacts.CreateContactsRequest
import io.pcontacts.core.proton.api.contacts.ProtonContactsApi
import io.pcontacts.core.proton.api.contacts.UpdateContactRequest
import io.pcontacts.core.proton.api.http.HumanVerificationRequiredException
import io.pcontacts.core.proton.api.http.ProtonApiException
import io.pcontacts.core.proton.api.http.ProtonCodeInterceptor
import io.pcontacts.core.protoncontacts.ContactPatch
import io.pcontacts.core.protoncontacts.ContactSerializer
import io.pcontacts.core.protoncontacts.DecryptedContact
import io.pcontacts.core.protoncontacts.DecryptedPhoto
import io.pcontacts.core.protoncontacts.PhotoHash
import io.pcontacts.core.protoncontacts.ProtonAdjustment
import io.pcontacts.core.protoncontacts.ProtonEditorRules
import io.pcontacts.core.storage.InMemoryMergeBaseStore
import io.pcontacts.core.storage.MergeBaseStore
import io.pcontacts.core.storage.db.dao.ContactMapDao
import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.dao.OutboxEnqueue
import io.pcontacts.core.storage.db.entity.ContactMapEntity
import io.pcontacts.core.storage.db.entity.OutboxEntity
import io.pcontacts.core.sync.contacts.encrypt.NoEncryptionKeyException
import io.pcontacts.core.sync.contacts.merge.MergeBaseCodec
import io.pcontacts.core.sync.contacts.merge.ThreeWayMerger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.IOException
import kotlin.math.min

/**
 * Drains the persistent outbox (ADR-0017 §5B) by pushing pending
 * CREATE / UPDATE / DELETE mutations to the Proton API. Called by the
 * SyncAdapter **before** the pull engine (push-before-pull per
 * ADR-0017 §7B).
 *
 * Every UPDATE is a three-way merge (ADR-0017 §3, as amended): the
 * persisted server state in [mergeBases], the server-current contact
 * and the local row. No base, no server state, or a same-field
 * conflict all end as a user-visible CONFLICT on the mapping — never a
 * merge against an empty base and never a local-wins push. A
 * FORCE_UPDATE (the user chose the phone version) skips the merge.
 *
 * The outbox holds one live row per contact; [push] still groups by
 * contact and runs at most one row per contact, with groups bounded by
 * a [Semaphore] of [MAX_CONCURRENT_PUSHES] permits (ADR-0017 §4A). One
 * failure does not abort the run. After a push the local row is read
 * again: if it changed meanwhile, the change is re-queued (§5).
 *
 * Error classification:
 *   - Transient (5xx, 429, [IOException]) → [OutboxDao.recordFailure]
 *     with exponential backoff.
 *   - Permanent (4xx except 429) → [OutboxDao.quarantine].
 */
// Many injectable seams by design (readers, writers, API, clock, logger)
// so the whole engine stays pure-JVM testable; the count is structural.
// One engine owns every outbound operation; splitting it is a follow-up of its own.
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
class ContactWriteEngine(
    private val contactsApi: ProtonContactsApi,
    private val serializer: ContactSerializer,
    private val outboxDao: OutboxDao,
    private val contactMapDao: ContactMapDao,
    private val mergeBases: MergeBaseStore = InMemoryMergeBaseStore(),
    private val readDirtyContacts: suspend (Account) -> List<DirtyContact> = { emptyList() },
    /**
     * Whether the provider holds a live (not deleted) row for the contact under [Account]: a
     * deletion undone on the phone. An undo clears DELETED without setting DIRTY, so only the
     * row itself shows it (ADR-0017, 2026-10-01).
     */
    private val hasLiveRow: suspend (Account, String) -> Boolean = { _, _ -> false },
    /** `RawContacts._ID` of the live row carrying the SOURCE_ID under [Account], or null. */
    private val liveRawId: suspend (Account, String) -> Long? = { _, _ -> null },
    private val readContactRow: suspend (rawContactId: Long, sourceId: String) -> ContactRow? = { _, _ -> null },
    private val clearDirtyFlag: suspend (Account, Long) -> Unit = { _, _ -> },
    /** Removes a deleted row Proton never had, through the sync-adapter URI (ADR-0010). */
    private val purgeRow: suspend (Account, Long) -> Unit = { _, _ -> },
    private val writeSourceId: suspend (Account, Long, String) -> Unit = { _, _, _ -> },
    /** Server-current contact; throws on transport failure (handled like any push failure), null if there is none. */
    private val fetchServerContact: suspend (protonContactId: String) -> DecryptedContact? = { null },
    /**
     * A photo as Proton's own client sends it — fitted to 180 px, JPEG — or null when it is no
     * image. Applied only to a photo that goes out (ADR-0017, 2026-10-15).
     */
    private val fitPhoto: (DecryptedPhoto) -> DecryptedPhoto? = { it },
    /** `Groups._ID → Proton label ID` for the account's groups (ADR-0027); empty when unreadable. */
    private val groupLabelIds: suspend (Account) -> Map<Long, String> = { emptyMap() },
    /** Values conformed to Proton's editor rules in a change Proton took, often none (ADR-0017, 2026-10-15). */
    private val recordAdjustments: suspend (protonContactId: String, Set<ProtonAdjustment>) -> Unit = { _, _ -> },
    /**
     * Whether a large batch of deletions waits for the user ([BulkDeleteGuard]). Off by default,
     * for callers that have nobody to ask (tests of other paths).
     */
    private val holdBulkDeletes: Boolean = false,
    /**
     * Runs the database writes of one decision as one transaction, so a process stopped between
     * them leaves none of them behind (ADR-0029). The default runs them as they come, for tests.
     */
    private val inTransaction: suspend (suspend () -> Unit) -> Unit = { it() },
    /**
     * False once the account this run started under was removed (ADR-0029, rule 4). Stopping the
     * run keeps it from starting new work; what it records after that point is refused here.
     */
    private val runIsCurrent: () -> Boolean = { true },
    /** ([SyncPhase.SENDING], changes sent, changes to send) — a delete still in its grace period is not one. */
    private val onProgress: (phase: SyncPhase, done: Int, total: Int) -> Unit = { _, _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    private val logger: Logger = RedactingLogger(tag = "ContactWrite", sink = NoOpSink)
) {

    private val groups = GroupMembershipPusher(contactsApi, logger)

    /**
     * Scans for locally-modified contacts (DIRTY=1 or DELETED=1) and
     * coalesces each into the outbox (ADR-0017 §1C). Called before
     * [push] in each sync run.
     *
     * Returns the number of contacts whose change entered the queue.
     */
    suspend fun detectChanges(account: Account): Int {
        val dirty = readDirtyContacts(account)
        logger.info { "detectChanges: ${dirty.size} dirty contacts" }
        if (dirty.isEmpty()) return 0

        var enqueued = 0
        for (dc in dirty) {
            val result = enqueueChange(dc)
            logger.info {
                "detectChanges: rawId=${dc.rawContactId} idTag=${dc.sourceId?.hashCode()} " +
                    "deleted=${dc.isDeleted} result=$result"
            }
            when (result) {
                EnqueueResult.ENQUEUED -> {
                    enqueued++
                    clearDirtyFlag(account, dc.rawContactId)
                }
                EnqueueResult.SKIPPED -> clearDirtyFlag(account, dc.rawContactId)
                EnqueueResult.UNCHANGED -> {
                    clearDirtyFlag(account, dc.rawContactId)
                    // An edit between the read and the clear lost its DIRTY flag with it; read the
                    // row again after the clear, once (review 2026-11-17, F5).
                    if (enqueueChange(dc) == EnqueueResult.ENQUEUED) {
                        logger.info { "detectChanges: rawId=${dc.rawContactId} edited while it was checked; queued" }
                        enqueued++
                    }
                }
                EnqueueResult.PURGE -> purgeRow(account, dc.rawContactId)
                EnqueueResult.FAILED -> Unit
            }
        }
        return enqueued
    }

    /**
     * [UNCHANGED]: the row's content matches what Proton has; [PURGE]: a deleted row with nothing
     * left to send, which goes, or it is read again on every run.
     */
    private enum class EnqueueResult { ENQUEUED, SKIPPED, UNCHANGED, PURGE, FAILED }

    private suspend fun enqueueChange(dc: DirtyContact): EnqueueResult {
        val now = clock()
        if (dc.isDeleted) return enqueueDeletion(dc, now)

        val isCreate = dc.sourceId == null
        val protonId = dc.sourceId?.let { mappedIdOf(it, dc.rawContactId) } ?: "$LOCAL_ID_PREFIX${dc.rawContactId}"
        val row = readContactRow(dc.rawContactId, protonId)
        if (row == null) {
            logger.warn { "enqueue: readContactRow returned null for rawId=${dc.rawContactId}" }
            return EnqueueResult.FAILED
        }
        val hash = EmailSyncHash.compute(row)
        if (!isCreate) {
            val mapping = contactMapDao.findByProtonId(protonId)
            if (mapping != null && EmailSyncHash.matches(mapping.contentHash, row)) {
                // A row back from deletion (an undo, a restore) is the user's decision too: its
                // queued DELETE goes even though nothing else changed (ADR-0017, 2026-10-01).
                val pendingDelete = outboxDao.findLive(protonId)?.takeIf { it.opType == OutboxEntity.OpType.DELETE }
                if (pendingDelete != null) {
                    outboxDao.deleteById(pendingDelete.id)
                    logger.info { "enqueue: row restored; queued delete cancelled idTag=${protonId.hashCode()}" }
                }
                logger.info { "enqueue: hash unchanged, skipping (stored=${mapping.contentHash.take(8)})" }
                return EnqueueResult.UNCHANGED
            }
            logger.info { "enqueue: hash differs stored=${mapping?.contentHash?.take(8)} new=${hash.take(8)}" }
            if (mapping != null && mapping.androidRawContactId != dc.rawContactId) {
                followEditedDuplicate(mapping, dc.rawContactId)
            }
        }
        val op = if (isCreate) OutboxEntity.OpType.CREATE else OutboxEntity.OpType.UPDATE
        return outboxDao.enqueue(protonId, op, hash, now).toResult()
    }

    /**
     * An edit on a row that shares its SOURCE_ID with the mapped one (several rows can carry one
     * after an external duplicate cleanup). The push reads the mapped row and the pull deletes the
     * others, so the edit would be pushed from the wrong row and then deleted with its own: the
     * edited row becomes the mapped one instead, and the pull keeps it. The mapping keeps every
     * other column, the sealed merge base included.
     */
    private suspend fun followEditedDuplicate(mapping: ContactMapEntity, rawContactId: Long) {
        logger.warn { "enqueue: edit on a duplicate row; it becomes the contact idTag=${mapping.protonContactId.hashCode()}" }
        contactMapDao.upsert(mapping.copy(androidRawContactId = rawContactId))
    }

    /**
     * The id the change belongs to: the row's SOURCE_ID, unless no mapping has it while the row is
     * mapped under another id — "use phone version" for a contact deleted on Proton moves the
     * mapping to a queued create and leaves the deleted id on the row (ADR-0017, 2026-10-15).
     */
    private suspend fun mappedIdOf(sourceId: String, rawContactId: Long): String {
        if (contactMapDao.findByProtonId(sourceId) != null) return sourceId
        return contactMapDao.findByRawContactId(rawContactId)?.protonContactId ?: sourceId
    }

    /**
     * The Proton contact a row without a SOURCE_ID is already mapped to: its create was recorded
     * as far as the mapping before the run stopped (ADR-0017, 2026-10-15).
     */
    private suspend fun mappedServerIdOf(rawContactId: Long): String? =
        contactMapDao.findByRawContactId(rawContactId)?.protonContactId?.takeIf { !it.startsWith(LOCAL_ID_PREFIX) }

    /** A row deleted on the phone: its DELETE, unless it never reached Proton or awaits a decision. */
    private suspend fun enqueueDeletion(dc: DirtyContact, now: Long): EnqueueResult {
        val localId = "$LOCAL_ID_PREFIX${dc.rawContactId}"
        val protonId = dc.sourceId?.let { mappedIdOf(it, dc.rawContactId) } ?: mappedServerIdOf(dc.rawContactId)
        if (protonId == null || protonId.startsWith(LOCAL_ID_PREFIX)) {
            return deleteUnconfirmedCreate(protonId ?: localId, now)
        }
        // A create recorded as far as its mapping: the CREATE left over goes, the deletion is ordinary.
        val leftover = outboxDao.findLive(localId)?.takeIf { it.opType == OutboxEntity.OpType.CREATE }
        leftover?.let { outboxDao.deleteById(it.id) }
        if (isHeldDeleteConflict(contactMapDao.findByProtonId(protonId)?.lastError)) {
            // The tombstone is read again on every run while the user decides whether to delete
            // a contact Proton changed meanwhile, or one that could not be compared: it is the
            // question, not a new deletion (ADR-0017, 2026-10-01). A delete queued again by an
            // earlier run goes too.
            outboxDao.findLive(protonId)
                ?.takeIf { it.opType == OutboxEntity.OpType.DELETE }
                ?.let { outboxDao.deleteById(it.id) }
            return EnqueueResult.SKIPPED
        }
        // A refused delete stays in "failed changes" until Retry or Discard; the tombstone,
        // read again on every run, is not a second deletion (ADR-0017, 2026-10-01).
        val failedDelete = outboxDao.findByContact(protonId)
            .any { it.quarantined && it.opType == OutboxEntity.OpType.DELETE }
        if (failedDelete) return EnqueueResult.SKIPPED
        // A row whose mapping was lost (ADR-0022) has no merge base either, so its delete will
        // be held for the user: the question needs a mapping to be recorded on (ADR-0029).
        if (contactMapDao.findByProtonId(protonId) == null) {
            contactMapDao.upsert(rebuiltMapping(protonId, dc.rawContactId))
        }
        return outboxDao.enqueue(protonId, OutboxEntity.OpType.DELETE, "", now).toResult()
    }

    /**
     * A row deleted before its create was confirmed. A create with a minted UID may have reached
     * Proton (committed, its acknowledgement cut short): it becomes a delete by that UID, due at
     * once — no Proton contact was ever confirmed for it, so the grace period has nothing to keep.
     * A legacy create (queued before schema v5, no minted UID) leaves the queue as before
     * (ADR-0017, 2026-10-15): its card carried [ContactSerializer.fallbackUid] of the local id,
     * which another install or phone derives the same way, so a delete by that UID could remove a
     * contact this phone never made. If such a create did reach Proton, the next pull brings the
     * contact back and the user's next deletion is an ordinary one: nothing is lost.
     *
     * Once nothing is left to send, the row is purged: no pull removes a row without a SOURCE_ID,
     * so it was read again on every run. A create Proton refused goes with it rather than staying
     * among the failed changes for a contact that no longer exists. A refused delete by UID stays,
     * with its row, until Retry or Discard, as a refused delete does.
     */
    private suspend fun deleteUnconfirmedCreate(localId: String, now: Long): EnqueueResult {
        val live = outboxDao.findLive(localId) ?: return purgeUnsent(localId)
        return when {
            live.opType == OutboxEntity.OpType.DELETE -> EnqueueResult.SKIPPED
            live.createUid != null -> {
                outboxDao.replaceLive(live.id, OutboxEntity.OpType.DELETE, "", now - GRACE_PERIOD_MS)
                EnqueueResult.ENQUEUED
            }
            else -> {
                outboxDao.deleteById(live.id)
                purgeUnsent(localId)
            }
        }
    }

    private suspend fun purgeUnsent(localId: String): EnqueueResult {
        val refused = outboxDao.findByContact(localId).filter { it.quarantined }
        if (refused.any { it.opType == OutboxEntity.OpType.DELETE }) return EnqueueResult.SKIPPED
        refused.forEach { outboxDao.deleteById(it.id) }
        contactMapDao.deleteByProtonId(localId)
        logger.info { "deleted before it reached Proton; row purged (${refused.size} refused create(s) dropped)" }
        return EnqueueResult.PURGE
    }

    private fun OutboxEnqueue.toResult(): EnqueueResult = when (this) {
        OutboxEnqueue.INSERTED, OutboxEnqueue.REPLACED -> EnqueueResult.ENQUEUED
        OutboxEnqueue.UNCHANGED, OutboxEnqueue.DROPPED -> EnqueueResult.SKIPPED
    }

    /**
     * [account] is needed only to write a created contact's server id
     * back onto its RawContact (ADR-0010 sync-adapter URI). Production
     * always supplies it — it is nullable so pure-outbox tests, which
     * exercise the API seams and not the provider, can call `push()`.
     */
    suspend fun push(account: Account? = null): WriteReport {
        val ready = outboxDao.listReady(clock())
        logger.info { "push: ${ready.size} entries ready" }
        if (ready.isEmpty()) return WriteReport.EMPTY

        // One row per contact: the newest wins, older live duplicates (pre-v3 rows) go.
        val survivors = ready.groupBy { it.protonContactId }.values.map { group ->
            val newest = group.maxBy { it.id }
            group.filter { it.id != newest.id }.forEach { outboxDao.deleteById(it.id) }
            newest
        }

        val now = clock()
        // Counted over every queued deletion, as the Settings card counts them: one waiting for a retry counts too.
        val held = heldDeletes(now)
        if (held.isNotEmpty()) logger.warn { "push: ${held.size} deletions held until confirmed in the app" }
        val sending = survivors.count { it.id !in held && !(it.opType == OutboxEntity.OpType.DELETE && inGrace(it, now)) }
        if (sending > 0) onProgress(SyncPhase.SENDING, 0, sending)
        var sent = 0
        val progressLock = Any()

        val createdUids = createdUids(survivors)
        val semaphore = Semaphore(MAX_CONCURRENT_PUSHES)
        val results = coroutineScope {
            survivors.filter { it.id !in held }.map { entry ->
                async {
                    semaphore.withPermit { pushEntry(entry, account, createdUids) }.also { report ->
                        if (report.skippedGrace == 0) {
                            synchronized(progressLock) {
                                sent += 1
                                onProgress(SyncPhase.SENDING, min(sent, sending), sending)
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        return results.fold(WriteReport(heldDeletes = held.size)) { acc, r -> acc + r }
    }

    /** The queued deletions that wait for the user; the hold is recorded on each (ADR-0017, 2026-12-27). */
    private suspend fun heldDeletes(now: Long): Set<Long> =
        if (holdBulkDeletes) BulkDeleteGuard.hold(outboxDao, now).mapTo(HashSet()) { it.id } else emptySet()

    private suspend fun pushEntry(
        entry: OutboxEntity,
        account: Account?,
        createdUids: Map<String, ListedCopy>?
    ): WriteReport = when (entry.opType) {
        OutboxEntity.OpType.DELETE -> if (entry.protonContactId.startsWith(LOCAL_ID_PREFIX)) {
            pushUnconfirmedDelete(entry, createdUids)
        } else {
            pushDelete(entry, account)
        }
        OutboxEntity.OpType.UPDATE, OutboxEntity.OpType.FORCE_UPDATE -> pushUpdate(entry, account)
        OutboxEntity.OpType.CREATE -> pushCreate(entry, account, createdUids)
        else -> {
            logger.warn { "unknown outbox op_type=${entry.opType}, quarantining" }
            outboxDao.quarantine(entry.id, "unknown op_type=${entry.opType}")
            WriteReport(quarantined = 1)
        }
    }

    private fun inGrace(entry: OutboxEntity, now: Long): Boolean = entry.createdAt + GRACE_PERIOD_MS > now

    /**
     * The delete of a create that may have reached Proton: the contact holding its minted UID, if
     * any. The UID says whose create the copy is, not that nobody changed it since, and there is
     * no base to compare it with. It is deleted only while Proton lists it as never modified
     * ([ListedCopy.untouched]); one changed there stays, and the next pull brings it to the phone
     * (ADR-0029, rule 1; review 2026-12-27).
     */
    private suspend fun pushUnconfirmedDelete(entry: OutboxEntity, createdUids: Map<String, ListedCopy>?): WriteReport {
        createdUids ?: return handleFailure(entry, IOException("contact list unreadable"))
        val copy = entry.createUid?.let { createdUids[it] }
        val serverId = copy?.id?.takeIf { copy.untouched }
        return try {
            if (serverId != null) {
                val response = contactsApi.deleteContacts(BulkDeleteRequest(ids = listOf(serverId)))
                requireItemAccepted(response, serverId)
                logger.info { "push: deleted the copy an unconfirmed create left on Proton idTag=${serverId.hashCode()}" }
            } else if (copy != null) {
                logger.warn { "push: the copy an unconfirmed create left on Proton changed there; kept idTag=${copy.id.hashCode()}" }
            }
            contactMapDao.deleteByProtonId(entry.protonContactId)
            outboxDao.deleteById(entry.id)
            if (serverId != null) WriteReport(pushed = 1, deleted = 1) else WriteReport.EMPTY
        } catch (e: HumanVerificationRequiredException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFailure(entry, e)
        }
    }

    private suspend fun pushDelete(entry: OutboxEntity, account: Account?): WriteReport {
        if (inGrace(entry, clock())) {
            return WriteReport(skippedGrace = 1)
        }
        if (account != null && hasLiveRow(account, entry.protonContactId)) {
            // The deletion was undone on the phone (the row is live again): nothing to delete.
            logger.info { "push: row restored on the phone; delete dropped idTag=${entry.protonContactId.hashCode()}" }
            outboxDao.deleteById(entry.id)
            return WriteReport.EMPTY
        }
        return try {
            when (val check = checkBeforeDelete(entry)) {
                DeleteCheck.Gone -> {
                    logger.info { "push: already deleted on Proton idTag=${entry.protonContactId.hashCode()}" }
                    contactMapDao.deleteByProtonId(entry.protonContactId)
                    outboxDao.deleteById(entry.id)
                    WriteReport(pushed = 1, deleted = 1)
                }
                is DeleteCheck.Edited -> serverEditedConflict(entry, check.server)
                DeleteCheck.Unknown -> uncheckedDeleteConflict(entry)
                DeleteCheck.Unchanged -> {
                    val response = contactsApi.deleteContacts(BulkDeleteRequest(ids = listOf(entry.protonContactId)))
                    requireItemAccepted(response, entry.protonContactId)
                    contactMapDao.deleteByProtonId(entry.protonContactId)
                    outboxDao.deleteById(entry.id)
                    WriteReport(pushed = 1, deleted = 1)
                }
            }
        } catch (e: HumanVerificationRequiredException) {
            // Don't quarantine the outbox entry — the user just needs to
            // solve captcha and the next push will succeed. Surface to the
            // SyncAdapter which fires the HV notification.
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFailure(entry, e)
        }
    }

    private suspend fun pushUpdate(entry: OutboxEntity, account: Account?): WriteReport {
        val id = entry.protonContactId
        val unmapped = account != null && contactMapDao.findByProtonId(id) == null
        val unmappedRow = if (unmapped) liveRawId(account, id) else null
        if (unmappedRow != null && contactMapDao.findByRawContactId(unmappedRow) != null) {
            logger.info { "push: update for a row mapped under another id is stale; dropped idTag=${id.hashCode()}" }
            outboxDao.deleteById(entry.id)
            return WriteReport.EMPTY
        }
        if (unmappedRow != null) contactMapDao.upsert(rebuiltMapping(id, unmappedRow))
        val mapping = contactMapDao.findByProtonId(id)
        val row = mapping?.let { readContactRow(it.androidRawContactId, id) }
        if (mapping == null || row == null) {
            logger.warn { "pushUpdate: contact not found locally, quarantining id=${entry.id}" }
            outboxDao.quarantine(entry.id, "contact not found locally")
            return WriteReport(quarantined = 1)
        }
        val pushedHash = EmailSyncHash.compute(row)
        val local = RowToDecryptedContact.convert(row, id, mapping.protonUid)

        return try {
            val outcome = resolvePayload(entry, mapping, local)
            if (outcome == null) {
                WriteReport(conflicted = 1)
            } else {
                val (payload, cards, adjustments) = outcome
                if (cards == null) {
                    logger.info { "push: nothing left to change on the server idTag=${id.hashCode()}" }
                } else {
                    markPendingPush(id, MergeBaseCodec.stateHash(payload))
                    contactsApi.updateContact(id, UpdateContactRequest(cards = cards))
                    recordAdjustments(id, adjustments)
                }
                val base = GroupMembershipPusher.split(mapping.serverLabelIds)
                if (groups.push(id, base, phoneGroups(account, row)) == GroupMembershipPusher.Outcome.NEEDS_EMAIL) {
                    return refuseGroupsWithoutEmail(entry, payload, row)
                }
                // [A] Proton stores exactly the cards it accepted, so the payload is the
                // server state until the next pull re-captures it. Column updates only:
                // an upsert here would overwrite the sealed base.
                completeEntry(entry, mapping.androidRawContactId, pushedHash)
                // The baseline is the photo this update was built from, not the one the row holds
                // now: a photo changed during the request must still read as a change, and it is
                // queued by completeEntry (review 2026-11-17, F4).
                MergeBaseCodec.save(mergeBases, id, payload, localPhotoHash = row.photo?.data?.let(PhotoHash::of))
                recordPushed(id, pushedHash)
                contactMapDao.markClean(id, clock())
                WriteReport(pushed = 1, updated = 1)
            }
        } catch (e: HumanVerificationRequiredException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            if (isGoneOnProton(e)) serverDeletedConflict(entry) else handleFailure(entry, e)
        } catch (e: Exception) {
            logger.warn { "pushUpdate: failed ${e.javaClass.simpleName}" }
            handleFailure(entry, e)
        }
    }

    /**
     * The phone contact's groups as Proton labels, beside every label that has a group on the
     * phone; null when not known (no account, or the account's groups unreadable), and then no
     * group change is pushed. Groups created on the phone have no label and are left out
     * (ADR-0027).
     */
    private suspend fun phoneGroups(account: Account?, row: ContactRow): GroupMembershipPusher.PhoneGroups? {
        if (account == null) return null
        val labelOf = groupLabelIds(account)
        if (labelOf.isEmpty()) return null
        return GroupMembershipPusher.PhoneGroups(
            labels = row.groupRowIds.mapNotNullTo(HashSet()) { labelOf[it] },
            known = labelOf.values.toSet()
        )
    }

    /**
     * A contact without an email cannot be in a Proton group (ADR-0027). The card change, if
     * any, went through; the group change is listed as refused, and the contact is marked for
     * a refetch so that, once the user discards it, the next pull puts Proton's groups back.
     */
    private suspend fun refuseGroupsWithoutEmail(
        entry: OutboxEntity,
        payload: DecryptedContact,
        row: ContactRow
    ): WriteReport {
        val id = entry.protonContactId
        MergeBaseCodec.save(mergeBases, id, payload, localPhotoHash = row.photo?.data?.let(PhotoHash::of))
        contactMapDao.forceRefetch(id)
        logger.warn { "push refused ($GROUP_NEEDS_EMAIL), quarantined idTag=${id.hashCode()}" }
        outboxDao.quarantine(entry.id, GROUP_NEEDS_EMAIL)
        return WriteReport(quarantined = 1)
    }

    /**
     * A contact created on the phone already in a group: Proton has it in none, so the base is
     * empty, and an UPDATE carries the groups straight away (ADR-0027).
     */
    private suspend fun queueGroupsOfNewContact(server: ContactDto, rawContactId: Long, account: Account): WriteReport {
        if (contactMapDao.findByProtonId(server.id) == null) {
            contactMapDao.upsert(
                ContactMapEntity(
                    protonContactId = server.id,
                    protonUid = server.uid,
                    androidRawContactId = rawContactId,
                    modifyTime = 0L,
                    contentHash = "",
                    isVerified = true,
                    deleted = false,
                    syncStatus = ContactMapEntity.Status.CLEAN,
                    lastError = null,
                    lastSyncedAt = clock()
                )
            )
        }
        contactMapDao.setServerLabelIds(server.id, GroupMembershipPusher.joined(emptyList()))
        val hash = readContactRow(rawContactId, server.id)?.let(EmailSyncHash::compute) ?: return WriteReport.EMPTY
        outboxDao.enqueue(server.id, OutboxEntity.OpType.UPDATE, hash, clock())
        val entry = outboxDao.findLive(server.id) ?: return WriteReport.EMPTY
        return pushUpdate(entry, account)
    }

    /**
     * The Proton copy is gone while the phone has a change to it: the row stays, the change
     * leaves the outbox, and the mapping becomes a conflict the user settles (keep the phone's
     * version as a new Proton contact, or delete it here too).
     */
    private sealed interface DeleteCheck {
        object Gone : DeleteCheck
        object Unchanged : DeleteCheck

        /** Nothing to compare Proton's copy with, or no readable copy: not known to be unchanged. */
        object Unknown : DeleteCheck

        /** Changed on Proton since the merge base; [server] is what Proton holds now. */
        class Edited(val server: DecryptedContact) : DeleteCheck
    }

    /**
     * What Proton holds before a local deletion is pushed (ADR-0017, 2026-10-01): the contact
     * gone (see [isGoneOnProton]), changed since the merge base, or unchanged. Without a readable
     * server copy or a base, or with a card on Proton this build cannot read, there is nothing
     * to compare: that is [DeleteCheck.Unknown], and the delete waits for the user (ADR-0029)
     * unless the user already confirmed it when asked ([OutboxEntity.CONFIRMED_DELETE]). It used
     * to go ahead (review 2026-12-24).
     */
    private suspend fun checkBeforeDelete(entry: OutboxEntity): DeleteCheck {
        val id = entry.protonContactId
        val unknown = if (entry.payloadHash == OutboxEntity.CONFIRMED_DELETE) DeleteCheck.Unchanged else DeleteCheck.Unknown
        val server = try {
            fetchServerContact(id)
        } catch (e: HttpException) {
            if (isGoneOnProton(e)) return DeleteCheck.Gone
            throw e
        } ?: return unknown
        val base = MergeBaseCodec.load(mergeBases, id)
        val current = MergeBaseCodec.canonical(server)
        if (base == null || current == null) return unknown
        val photoNow = current.serverPhotoHash ?: current.photo?.let { PhotoHash.of(it.data) }
        val fieldsChanged = !ContactPatch.diff(base, current.copy(photo = null)).isEmpty
        if (fieldsChanged || photoNow != base.serverPhotoHash) return DeleteCheck.Edited(server)
        // The fields this build reads equal the base, but a card of a type it does not know may
        // be what changed on Proton: that cannot be told either (rule 6, review 2026-12-27).
        return if (server.unknownCardTypes.isEmpty()) DeleteCheck.Unchanged else unknown
    }

    /**
     * The delete is held back and the user decides. The new base, the conflict and the removal of
     * the queued delete are one transaction: a run stopped after the base alone was saved found,
     * on its next attempt, a Proton copy equal to its base and sent the delete unasked
     * (review 2026-12-24, ADR-0029).
     */
    private suspend fun serverEditedConflict(entry: OutboxEntity, server: DecryptedContact): WriteReport {
        logger.warn { "pushDelete: edited on Proton meanwhile; kept as a conflict idTag=${entry.protonContactId.hashCode()}" }
        inTransaction {
            ensureRunIsCurrent()
            // Proton's state becomes the base: "delete anyway" then passes the check unless it changes again.
            MergeBaseCodec.save(mergeBases, entry.protonContactId, server)
            contactMapDao.markConflict(entry.protonContactId, SERVER_EDITED_CONFLICT)
            outboxDao.deleteById(entry.id)
        }
        return WriteReport(conflicted = 1)
    }

    /** Whether Proton's copy changed cannot be told: the delete is held back and the user decides. */
    private suspend fun uncheckedDeleteConflict(entry: OutboxEntity): WriteReport {
        logger.warn { "pushDelete: nothing to compare Proton's copy with; held idTag=${entry.protonContactId.hashCode()}" }
        inTransaction {
            ensureRunIsCurrent()
            contactMapDao.markConflict(entry.protonContactId, UNCHECKED_DELETE_CONFLICT)
            outboxDao.deleteById(entry.id)
        }
        return WriteReport(conflicted = 1)
    }

    /** A run whose account is gone records nothing more: its records would land after the wipe. */
    private fun ensureRunIsCurrent() {
        if (!runIsCurrent()) throw CancellationException("the account this run belongs to was removed")
    }

    private suspend fun serverDeletedConflict(entry: OutboxEntity): WriteReport {
        logger.warn { "pushUpdate: deleted on Proton meanwhile; kept as a conflict idTag=${entry.protonContactId.hashCode()}" }
        contactMapDao.markConflict(entry.protonContactId, SERVER_DELETED_CONFLICT)
        outboxDao.deleteById(entry.id)
        return WriteReport(conflicted = 1)
    }

    /**
     * What to push: the merged contact and the cards to PUT — the
     * server's current cards with the change set applied (ADR-0017 §2,
     * Choice 2C), or null cards when the merge left nothing to change.
     * Null altogether when the contact became a conflict: the mapping
     * carries the reason and the outbox row is gone, so the user's
     * decision (ConflictResolver) is what happens next.
     */
    private suspend fun resolvePayload(
        entry: OutboxEntity,
        mapping: ContactMapEntity,
        local: DecryptedContact
    ): Payload? {
        val id = entry.protonContactId
        val server = fetchServerContact(id) ?: return markConflict(entry, "server state unavailable")
        // An update replaces the contact's cards with the ones this build can read and rewrite: a
        // card of a type it does not know would be dropped. The change is refused, "Use phone
        // version" included, and waits among the failed ones (ADR-0029, rule 6).
        if (server.unknownCardTypes.isNotEmpty()) throw UnknownCardTypeException(server.unknownCardTypes)
        if (signatureFailed(server)) {
            // Every card is signed again on the way out, so an unrelated edit would vouch for
            // content whose signature failed or that was never signed. Only a "Use phone version"
            // the user chose with the failure shown goes ahead (review 2026-11-17, F3).
            val chosen = entry.opType == OutboxEntity.OpType.FORCE_UPDATE && mapping.isSigned && !mapping.isVerified
            if (!chosen) {
                contactMapDao.markSignatureFailed(id)
                return markConflict(entry, UNVERIFIED_REASON)
            }
            logger.warn { "pushUpdate: re-signing a copy that failed verification, as chosen idTag=${id.hashCode()}" }
        }
        val serverCanonical = MergeBaseCodec.canonical(server) ?: return markConflict(entry, "server state unavailable")
        settlePendingPush(mapping, serverCanonical)
        val result = if (entry.opType == OutboxEntity.OpType.FORCE_UPDATE) {
            phoneVersion(id, serverCanonical, local)
        } else {
            mergeForPush(entry, serverCanonical, local) ?: return null
        }
        // Proton's photo stays as it is; only one the phone sends is fitted.
        val sameAsProton = result.photo?.let(::photoHash) == serverCanonical.photo?.let(::photoHash)
        val fitted = if (sameAsProton) result else withFittedPhoto(result)
        // What Proton's editor would not save is fitted to its rules; only values that differ from Proton's.
        val (merged, adjustments) = ProtonEditorRules.conform(fitted, serverCanonical)
        val patch = ContactPatch.diff(serverCanonical, merged)
        val cards = when {
            patch.isEmpty -> null
            // A server contact always has cards; a fixture without them gets the create layout.
            server.cards.isEmpty() -> serializer.serialize(merged)
            else -> {
                val uid = mapping.protonUid?.takeIf { it.isNotBlank() } ?: ContactSerializer.fallbackUid(id)
                // Types and property names only: what Proton is handed, for a refusal's post-mortem.
                logger.info { "push: cards ${serializer.shape(server.cards, patch, uid)} idTag=${id.hashCode()}" }
                serializer.serialize(server.cards, patch, uid)
            }
        }
        return Payload(merged, cards, adjustments)
    }

    /**
     * The phone's version, which the user chose over Proton's. Its photo counts only when the
     * phone changed it since the base: the provider re-encodes a photo, so one nobody touched
     * differs from Proton's in its bytes, and sending it replaced Proton's original with the
     * phone's smaller copy; a phone that never had the photo removed it (review 2026-12-24).
     * Without a base, or with one that does not know the phone's photo, the phone's side goes as
     * it is, as [ThreeWayMerger] reads those cases.
     */
    private suspend fun phoneVersion(id: String, server: DecryptedContact, local: DecryptedContact): DecryptedContact {
        val base = MergeBaseCodec.load(mergeBases, id) ?: return local
        val known = base.localPhotoHash != PhotoHash.UNKNOWN
        val unchanged = known && local.photo?.let(::photoHash) == base.localPhotoHash
        return if (unchanged) local.copy(photo = server.photo, serverPhotoHash = server.serverPhotoHash) else local
    }

    /** [contact] with its photo fitted as Proton's client fits one; the digest Proton will hold goes with it. */
    private fun withFittedPhoto(contact: DecryptedContact): DecryptedContact {
        val fitted = contact.photo?.let(fitPhoto)
        return contact.copy(photo = fitted, serverPhotoHash = fitted?.let(::photoHash))
    }

    private fun photoHash(photo: DecryptedPhoto): String = PhotoHash.of(photo.data)

    /**
     * An update sent by a run that stopped before recording it: when Proton's state is the one
     * that update was to leave, it landed, and that state is the merge base — otherwise what the
     * update put on Proton reads as a change made there, and a later removal on the phone is
     * undone (ADR-0017, 2026-10-15). Either way the record is settled.
     */
    private suspend fun settlePendingPush(mapping: ContactMapEntity, serverCanonical: DecryptedContact) {
        val pending = mapping.pendingPushHash ?: return
        val id = mapping.protonContactId
        if (MergeBaseCodec.stateHash(serverCanonical) == pending) {
            logger.info { "push: an earlier update landed; its result is the base idTag=${id.hashCode()}" }
            val previous = MergeBaseCodec.load(mergeBases, id)
            MergeBaseCodec.save(mergeBases, id, serverCanonical, localPhotoHash = previous?.localPhotoHash)
        }
        markPendingPush(id, null)
    }

    /** Re-reads the mapping first: an upsert of a stale copy would overwrite the sealed base. */
    private suspend fun markPendingPush(id: String, hash: String?) {
        contactMapDao.findByProtonId(id)?.let { contactMapDao.upsert(it.copy(pendingPushHash = hash)) }
    }

    /**
     * The update landed: nothing is pending, and the row as it was sent is what change detection
     * compares with from now on. The hash used to stay that of the last pull until the next one,
     * so a contact changed back to that state in between read as unchanged, was not sent, and
     * the pull then put the pushed value back on the phone (review 2026-12-24).
     */
    private suspend fun recordPushed(id: String, pushedHash: String) {
        contactMapDao.findByProtonId(id)?.let {
            contactMapDao.upsert(it.copy(pendingPushHash = null, contentHash = pushedHash))
        }
    }

    private suspend fun mergeForPush(
        entry: OutboxEntity,
        server: DecryptedContact,
        local: DecryptedContact
    ): DecryptedContact? {
        val base = MergeBaseCodec.load(mergeBases, entry.protonContactId) ?: return markConflict(entry, "no merge base")
        return when (val result = ThreeWayMerger.merge(ThreeWayMerger.MergeInput(base, server, local))) {
            is ThreeWayMerger.MergeResult.AutoMerged -> result.merged
            is ThreeWayMerger.MergeResult.Conflicted ->
                markConflict(entry, result.conflicts.joinToString { it.fieldName })
        }
    }

    /**
     * Proton's copy holds a card no verifying signature covers: one meant to be signed that did
     * not verify, or an unsigned one that says something beside signed ones (review 2026-12-24).
     */
    private fun signatureFailed(server: DecryptedContact): Boolean = server.unverifiedCardCount > 0

    private suspend fun markConflict(entry: OutboxEntity, reason: String): Nothing? {
        contactMapDao.markConflict(entry.protonContactId, "conflict: $reason")
        outboxDao.deleteIfUnchanged(entry.id, entry.opType, entry.payloadHash)
        logger.warn { "pushUpdate: conflict ($reason) idTag=${entry.protonContactId.hashCode()}" }
        return null
    }

    /**
     * ADR-0017 §5: the row is done only if it still describes what was
     * pushed; if the contact changed meanwhile, the new state is queued.
     */
    private suspend fun completeEntry(entry: OutboxEntity, rawContactId: Long, pushedHash: String) {
        outboxDao.deleteIfUnchanged(entry.id, entry.opType, entry.payloadHash)
        val now = readContactRow(rawContactId, entry.protonContactId)
        val nowHash = now?.let(EmailSyncHash::compute)
        if (nowHash != null && nowHash != pushedHash) {
            logger.info { "push: contact changed during push, re-queued idTag=${entry.protonContactId.hashCode()}" }
            outboxDao.enqueue(entry.protonContactId, OutboxEntity.OpType.UPDATE, nowHash, clock())
        }
    }

    /**
     * [createdUids] is Proton's `UID → ID` list read before this run's first POST, or null when it
     * could not be read: a create whose minted UID is already there was made by an earlier run whose
     * acknowledgement was cut short, and is acknowledged without a request (ADR-0017, 2026-10-14).
     * The row's SOURCE_ID is no evidence: "use phone version" for a contact deleted on Proton queues
     * a CREATE for a row that still carries the deleted contact's id.
     */
    private suspend fun pushCreate(
        entry: OutboxEntity,
        account: Account?,
        createdUids: Map<String, ListedCopy>?
    ): WriteReport {
        val localId = entry.protonContactId
        val rawContactId = resolveRawContactId(localId, contactMapDao)
        val row = rawContactId?.let { readContactRow(it, localId) }
        if (rawContactId == null || row == null) {
            outboxDao.quarantine(entry.id, "contact not found locally")
            return WriteReport(quarantined = 1)
        }
        val minted = entry.createUid
        if (minted != null && createdUids == null) {
            // The list that would show an earlier, unacknowledged create is unreadable: no blind POST.
            return handleFailure(entry, IOException("contact list unreadable"))
        }
        // Rows queued before schema v5 keep the UID derived from their local id.
        val uid = minted ?: ContactSerializer.fallbackUid(localId)
        val conformed = ProtonEditorRules.conform(withFittedPhoto(RowToDecryptedContact.convert(row, localId, uid)))
        val attempt = CreateAttempt(entry, rawContactId, conformed.contact, row.photo?.data?.let(PhotoHash::of))
        val pushedHash = EmailSyncHash.compute(row)
        return try {
            val earlier = minted?.let { createdUids?.get(it)?.id }
            val created = if (earlier != null) {
                logger.info { "push: create already on Proton, acknowledged without a request idTag=${earlier.hashCode()}" }
                Created(ContactDto(id = earlier, uid = uid), sentHere = false)
            } else {
                // Only a confirmed server identity lets the CREATE leave the outbox.
                createOnServer(serializer.serialize(attempt.contact), uid)
            }
            val serverContact = created.contact
            val base = baseOf(created, attempt)
            withContext(NonCancellable) { acknowledgeCreate(attempt, created, base, pushedHash, account) }
            if (created.sentHere) recordAdjustments(serverContact.id, conformed.adjustments)
            val groupReport = if (account != null && row.groupRowIds.isNotEmpty()) {
                queueGroupsOfNewContact(serverContact, rawContactId, account)
            } else {
                WriteReport.EMPTY
            }
            WriteReport(pushed = 1, created = 1) + groupReport
        } catch (e: HumanVerificationRequiredException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFailure(entry, e)
        }
    }

    /**
     * The merge base of a created contact: what this run sent, or — for a copy an earlier run made,
     * which may be older than the row — Proton's own state, onto which the row is then pushed as an
     * ordinary update (ADR-0017, 2026-10-15).
     */
    private suspend fun baseOf(created: Created, attempt: CreateAttempt): DecryptedContact =
        if (created.sentHere) {
            attempt.contact
        } else {
            fetchServerContact(created.contact.id) ?: throw IOException("created contact not readable")
        }

    /**
     * Records a create Proton holds: the mapping (so the merge base is kept and a later edit is
     * pushed, not quarantined), the merge base, the follow-up update, the SOURCE_ID and, last, the
     * outbox row. Called under [NonCancellable]: a stopped sync must not leave a committed create
     * unrecorded (ADR-0017, 2026-10-14). A process dying part-way leaves the CREATE queued, so the
     * next run records it again; nothing pending is dropped first (ADR-0017, 2026-10-15).
     */
    private suspend fun acknowledgeCreate(
        attempt: CreateAttempt,
        created: Created,
        base: DecryptedContact,
        pushedHash: String,
        account: Account?
    ) {
        // The one write that runs in a stopped run: not for an account that is no longer there.
        ensureRunIsCurrent()
        val serverContact = created.contact
        val serverHash = if (created.sentHere) pushedHash else ""
        val localId = attempt.entry.protonContactId
        val localMapping = contactMapDao.findByProtonId(localId)
        if (localMapping != null) contactMapDao.deleteByProtonId(localId)
        if (contactMapDao.findByProtonId(serverContact.id) == null) {
            contactMapDao.upsert(
                localMapping?.copy(
                    protonContactId = serverContact.id,
                    protonUid = serverContact.uid,
                    syncStatus = ContactMapEntity.Status.CLEAN,
                    lastSyncedAt = clock()
                ) ?: createdMapping(serverContact, attempt.rawContactId, serverHash)
            )
        }
        val nowRow = readContactRow(attempt.rawContactId, localId)
        // The photo this create was built from; for a copy an earlier run made it is not known, and
        // is recorded as such: the phone's photo then counts as a change rather than being taken as
        // synced (review 2026-11-17, F4), and a phone without one is not taken as "never had one"
        // (review 2026-11-18, R1).
        MergeBaseCodec.save(
            mergeBases,
            serverContact.id,
            base,
            localPhotoHash = if (created.sentHere) attempt.localPhotoHash else PhotoHash.UNKNOWN
        )
        val nowHash = nowRow?.let(EmailSyncHash::compute)
        if (nowHash != null && nowHash != serverHash) {
            outboxDao.enqueue(serverContact.id, OutboxEntity.OpType.UPDATE, nowHash, clock())
        }
        if (account != null) writeSourceId(account, attempt.rawContactId, serverContact.id)
        outboxDao.deleteByContact(localId)
    }

    /**
     * The mapping of a row the pull wrote and stopped before recording, rebuilt from the provider
     * row. It has no merge base, so the update ends as a conflict the user settles, never as a
     * silent rewrite from Proton (ADR-0017, 2026-10-15).
     */
    private fun rebuiltMapping(id: String, rawContactId: Long) = ContactMapEntity(
        protonContactId = id,
        protonUid = null,
        androidRawContactId = rawContactId,
        modifyTime = 0L,
        contentHash = "",
        isVerified = true,
        deleted = false,
        syncStatus = ContactMapEntity.Status.CLEAN,
        lastError = null,
        lastSyncedAt = clock()
    )

    /** ModifyTime 0: the next pull still fetches the contact and rewrites the row from Proton. */
    private fun createdMapping(serverContact: ContactDto, rawContactId: Long, pushedHash: String) = ContactMapEntity(
        protonContactId = serverContact.id,
        protonUid = serverContact.uid,
        androidRawContactId = rawContactId,
        modifyTime = 0L,
        contentHash = pushedHash,
        isVerified = true,
        deleted = false,
        syncStatus = ContactMapEntity.Status.CLEAN,
        lastError = null,
        lastSyncedAt = clock()
    )

    /** Proton's `UID → ID` list, read once per run before any POST when a create or its delete carries a minted UID. */
    private suspend fun createdUids(entries: List<OutboxEntity>): Map<String, ListedCopy>? =
        if (entries.any { it.createUid != null }) {
            serverIdsByUid()
        } else {
            emptyMap()
        }

    /**
     * `[A]` a UID minted for one create is found only on the contact that create made, so a
     * match is that create's own earlier, unacknowledged effect. Null when the list is unreadable.
     */
    private suspend fun serverIdsByUid(): Map<String, ListedCopy>? = try {
        ContactsMetadataPager(contactsApi).metadata().toList().associate {
            it.uid to ListedCopy(it.id, untouched = it.createTime != 0L && it.createTime == it.modifyTime)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        if (t.endsTheRun()) throw t
        logger.warn { "contact list before creates failed: ${t.javaClass.simpleName}" }
        null
    }

    /**
     * `[V]` the batch envelope is 1001 with one Code per item; anything but 1000 is a refusal.
     * `[U]` an envelope without our item says nothing about the deletion: it is retried, not
     * taken as done (a still-existing contact would otherwise be pulled back as new).
     */
    private fun requireItemAccepted(response: BulkDeleteResponse, id: String) {
        val itemCode = response.responses.firstOrNull { it.id == id }?.response?.code
            ?: throw IOException("delete not acknowledged by Proton")
        if (itemCode != ProtonCodeInterceptor.SUCCESS_CODE) throw ProtonApiException(itemCode, null)
    }

    /**
     * POSTs the cards and returns the created contact. A create is not
     * idempotent by request, but it is by UID: the card carries the UID
     * minted for its outbox row (or, for a row queued before schema v5,
     * one derived from the local id), so when the response is lost (an
     * [IOException] after Proton may have committed) or the item is
     * refused (observed live 2026-10-14: a second contact with the same
     * UID is refused with item Code 2500 and only the first is kept; the
     * code is not pinned, recovery is keyed on the UID), the contact is
     * looked up by that UID before the attempt counts as failed.
     */
    // One throw per outcome that must not count as created: lost response, refusal, no confirmation.
    @Suppress("ThrowsCount")
    private suspend fun createOnServer(cards: List<ContactCardDto>, uid: String): Created {
        val response = try {
            contactsApi.createContacts(CreateContactsRequest(contacts = listOf(ContactCardBundle(cards = cards))))
        } catch (e: IOException) {
            if (e.endsTheRun()) throw e
            return findByUid(uid) ?: throw e
        }
        val item = response.responses.firstOrNull()?.response
        val created = item?.contact
        if (item != null && item.code == ProtonCodeInterceptor.SUCCESS_CODE && created != null) {
            return Created(created, sentHere = true)
        }
        if (item != null && item.code != ProtonCodeInterceptor.SUCCESS_CODE) {
            logger.warn { "create refused with Code:${item.code}; looking the contact up by UID" }
            return findByUid(uid) ?: throw ProtonApiException(item.code, null)
        }
        // `[U]` An accepted envelope without our item, or an item without a contact, says nothing
        // about what Proton stored. Only the UID does; without it the CREATE stays queued and is
        // retried rather than counted as done.
        logger.warn { "create answered without a contact; looking the contact up by UID" }
        return findByUid(uid) ?: throw IOException("create not confirmed by Proton")
    }

    /**
     * The server contact carrying [uid], or null; a failed lookup is not a failure of the create.
     * Found this way, it is not known to hold what this run sent ([Created.sentHere] false).
     */
    private suspend fun findByUid(uid: String): Created? = try {
        ContactsMetadataPager(contactsApi).metadata().firstOrNull { it.uid == uid }
            ?.let { Created(ContactDto(id = it.id, uid = it.uid), sentHere = false) }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        if (t.endsTheRun()) throw t
        logger.warn { "UID lookup after a create failed: ${t.javaClass.simpleName}" }
        null
    }

    private suspend fun handleFailure(entry: OutboxEntity, e: Exception): WriteReport {
        if (e.endsTheRun()) throw e
        val httpCode = (e as? HttpException)?.code()
        // A ProtonApiException is an IOException only for OkHttp's sake: Proton answered and refused.
        val networkFailure = e is IOException && e !is ProtonApiException
        val isTransient = networkFailure || httpCode == 429 || (httpCode != null && httpCode >= 500)
        // A stable, non-sensitive reason. NOT e.javaClass.simpleName: R8
        // minifies it to a meaningless letter on release builds (the "p:
        // 400" users saw), and e.message can carry contact content. Proton's
        // own code from the error body says why a 4xx was refused; its text
        // may echo the input and stays out.
        val protonCode = (e as? HttpException)?.let(::protonCodeOf)
        val reason = when {
            httpCode != null && protonCode != null -> "HTTP $httpCode, Proton code $protonCode"
            httpCode != null -> "HTTP $httpCode"
            e is ProtonApiException -> "Proton code ${e.protonCode}"
            e is NoEncryptionKeyException -> "no encryption key"
            e is UnknownCardTypeException -> "Proton's copy has a card of type ${e.types.joinToString()} this version cannot read"
            e is IOException -> "network error"
            else -> "internal error"
        }

        if (isTransient) {
            val nextAttempts = entry.attempts + 1
            val backoffMs = min(nextAttempts.toLong() * nextAttempts * 30_000L, MAX_BACKOFF_MS)
            outboxDao.recordFailure(
                id = entry.id,
                attempts = nextAttempts,
                error = reason,
                nextAt = clock() + backoffMs
            )
            return WriteReport(failed = 1)
        }

        logger.warn { "push refused ($reason), quarantined idTag=${entry.protonContactId.hashCode()}" }
        outboxDao.quarantine(entry.id, reason)
        return WriteReport(quarantined = 1)
    }

    /** [localPhotoHash]: the digest of the phone's photo as the row held it when the create was built. */
    private class CreateAttempt(
        val entry: OutboxEntity,
        val rawContactId: Long,
        val contact: DecryptedContact,
        val localPhotoHash: String?
    )

    /** The contact a create made; [sentHere] when this run's own POST was answered with it. */
    private class Created(val contact: ContactDto, val sentHere: Boolean)

    companion object {
        const val MAX_CONCURRENT_PUSHES = 4
        const val GRACE_PERIOD_MS = 3_600_000L
        const val MAX_BACKOFF_MS = 3_600_000L
    }
}

/**
 * A contact as Proton lists it: its id, and whether nothing changed it since it was created.
 * `[A]` Proton lists a new contact with ModifyTime equal to CreateTime and moves ModifyTime on
 * an edit; observed live 2026-12-27 (`LiveProtonWriteTest.live_create_and_modify_time_probe`).
 * Where that does not hold, or no CreateTime is listed, the copy counts as changed.
 */
private class ListedCopy(val id: String, val untouched: Boolean)

/**
 * A fetch of a contact deleted on Proton. `[A]` HTTP 404; observed live 2026-10-01: HTTP 422
 * with Proton Code 2501 ("does not exist") — the answer Proton actually gives.
 */
internal fun isGoneOnProton(e: HttpException): Boolean =
    e.code() == HTTP_NOT_FOUND || (e.code() == HTTP_UNPROCESSABLE && protonCodeOf(e) == PROTON_NOT_EXISTS)

// Peeks, so a later reader (handleFailure's reason) still sees the body.
internal fun protonCodeOf(e: HttpException): Int? =
    runCatching { e.response()?.errorBody()?.source()?.peek()?.readUtf8() }
        .getOrNull()
        ?.let(ProtonCodeInterceptor::codeOf)

private const val HTTP_NOT_FOUND = 404
private const val HTTP_UNPROCESSABLE = 422
private const val PROTON_NOT_EXISTS = 2501

/** What an update sends: the contact (the next merge base), its cards (null: nothing to send), the adjustments. */
private data class Payload(
    val contact: DecryptedContact,
    val cards: List<ContactCardDto>?,
    val adjustments: Set<ProtonAdjustment>
)
