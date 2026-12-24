// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.accounts.Account
import io.pcontacts.core.contactswriter.ApplyResult
import io.pcontacts.core.contactswriter.ContactRow
import io.pcontacts.core.contactswriter.ExistingRawContact
import io.pcontacts.core.contactswriter.ExistingRawContacts
import io.pcontacts.core.contactswriter.ProtonLabel
import io.pcontacts.core.contactswriter.RawContactOpIntent
import io.pcontacts.core.proton.api.contacts.BulkDeleteRequest
import io.pcontacts.core.proton.api.contacts.BulkDeleteResponse
import io.pcontacts.core.proton.api.contacts.ContactCardDto
import io.pcontacts.core.proton.api.contacts.ContactDto
import io.pcontacts.core.proton.api.contacts.ContactEmailsPageResponse
import io.pcontacts.core.proton.api.contacts.ContactMetadataDto
import io.pcontacts.core.proton.api.contacts.ContactsMetadataPager
import io.pcontacts.core.proton.api.contacts.ContactsPageResponse
import io.pcontacts.core.proton.api.contacts.CreateContactsRequest
import io.pcontacts.core.proton.api.contacts.CreateContactsResponse
import io.pcontacts.core.proton.api.contacts.GetContactResponse
import io.pcontacts.core.proton.api.contacts.LabelContactEmailsRequest
import io.pcontacts.core.proton.api.contacts.LabelContactEmailsResponse
import io.pcontacts.core.proton.api.contacts.ProtonContactsApi
import io.pcontacts.core.proton.api.contacts.UpdateContactRequest
import io.pcontacts.core.proton.api.contacts.UpdateContactResponse
import io.pcontacts.core.proton.api.labels.GetLabelsResponse
import io.pcontacts.core.proton.api.labels.ProtonLabelsApi
import io.pcontacts.core.protoncontacts.ContactDecrypter
import io.pcontacts.core.protoncontacts.ContactProcessor
import io.pcontacts.core.protoncontacts.DecryptedContact
import io.pcontacts.core.protoncontacts.DecryptedContactJson
import io.pcontacts.core.storage.db.dao.ContactMapDao
import io.pcontacts.core.storage.db.entity.ContactMapEntity
import io.pcontacts.core.storage.db.entity.OutboxEntity
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response

/**
 * Shared fixtures for the ContactDetailSyncEngine test suites
 * (ContactDetailSyncEngineTest, ContactDetailSyncEngineSelfHealingTest).
 * Uses CLEAR_TEXT cards so the real ContactProcessor exercises actual
 * ez-vcard parsing without needing real PGP keys.
 */
internal val aliceVCard = """
    BEGIN:VCARD
    VERSION:4.0
    FN:Alice
    EMAIL:alice@proton.me
    END:VCARD
""".trimIndent()

internal fun meta(id: String, modifyTime: Long) = ContactMetadataDto(id = id, modifyTime = modifyTime)

internal fun metaPage(vararg rows: ContactMetadataDto) =
    ContactsPageResponse(code = 1000, contacts = rows.toList(), total = rows.size)

internal fun contact(id: String, modifyTime: Long, clearTextVCard: String) = ContactDto(
    id = id,
    modifyTime = modifyTime,
    cards = listOf(ContactCardDto(type = 0, data = clearTextVCard))
)

// Test factory: every engine seam optional, so the parameter count is by design.
@Suppress("LongParameterList")
internal fun newEngine(
    api: DetailFakeApi,
    dao: DetailFakeContactMapDao,
    applier: DetailFakeApplier,
    hasPendingDelete: suspend (String) -> Boolean = { false },
    hasLiveOutboxRow: suspend (String) -> Boolean = { false },
    hasLocalMutation: suspend (String) -> Boolean = { false },
    /** Like production, the base lands in the mapping row's column (unsealed here). */
    saveMergeBase: suspend (String, DecryptedContact) -> Unit = { id, c ->
        dao.setMergeBase(id, DecryptedContactJson.encode(c))
    },
    readLocalPhotoHash: suspend (Long) -> String? = { null },
    labelsApi: ProtonLabelsApi = NoLabelsApi,
    reconcileGroups: suspend (Account, List<ProtonLabel>) -> Map<String, Long> = { _, _ -> emptyMap() },
    deletedGroupLabels: suspend (Account) -> Set<String> = { emptySet() },
    purgeDeletedGroups: suspend (Account) -> Unit = {},
    readGroupRowIds: suspend (Long) -> List<Long> = { emptyList() },
    readLocalRow: suspend (Long, String) -> ContactRow? = { _, _ -> null },
    queueUpdate: suspend (String) -> Unit = {},
    dropQueuedDelete: suspend (String) -> Unit = {},
    readDirtyRawIds: suspend () -> Set<Long> = { emptySet() },
    queuedCreates: List<OutboxEntity> = emptyList(),
    onProgress: (SyncPhase, Int, Int) -> Unit = { _, _, _ -> }
): ContactDetailSyncEngine {
    val processor = ContactProcessor(
        ContactDecrypter(cryptoOp = { _ ->
            error("CLEAR_TEXT-only cards must not invoke crypto op")
        })
    )
    return ContactDetailSyncEngine(
        metadataPager = ContactsMetadataPager(api = api, pageSize = 1000),
        contactsApi = api,
        labelsApi = labelsApi,
        processor = processor,
        contactMapDao = dao,
        readExisting = { _ -> applier.knownState() },
        hasPendingDelete = hasPendingDelete,
        hasLiveOutboxRow = hasLiveOutboxRow,
        hasLocalMutation = hasLocalMutation,
        applyIntents = { acct, intents -> applier.apply(acct, intents) },
        reconcileGroups = reconcileGroups,
        deletedGroupLabels = deletedGroupLabels,
        purgeDeletedGroups = purgeDeletedGroups,
        readGroupRowIds = readGroupRowIds,
        onProgress = onProgress,
        readLocalRow = readLocalRow,
        queueUpdate = queueUpdate,
        dropQueuedDelete = dropQueuedDelete,
        readDirtyRawIds = { readDirtyRawIds() },
        queuedCreates = { queuedCreates },
        saveMergeBase = saveMergeBase,
        readLocalPhotoHash = readLocalPhotoHash,
        clock = { 1_700_000_000L }
    )
}

/** Returns an empty label set for engine tests that don't care about groups. */
internal object NoLabelsApi : ProtonLabelsApi {
    override suspend fun listLabels(type: Int): GetLabelsResponse =
        GetLabelsResponse(code = 1000, labels = emptyList())
}

/**
 * Serves the two endpoints the detail engine uses: listContacts and getContact.
 * `secondRoundContacts` swaps the contact map after the first round; the
 * "round" boundary fires when every contact in the initial map has been
 * fetched at least once.
 */
internal class DetailFakeApi(
    metadataPages: List<ContactsPageResponse>,
    private val contacts: Map<String, ContactDto>,
    private val secondRoundContacts: Map<String, ContactDto>? = null,
    private val repeatContacts: Boolean = false
) : ProtonContactsApi {
    private val metadataQueue = ArrayDeque(metadataPages)
    private var firstRoundDone = false
    private val firstRoundFetched = HashSet<String>()
    var getContactCallCount = 0
        private set

    override suspend fun listContacts(
        page: Int,
        pageSize: Int,
        labelIdFilter: String?
    ): ContactsPageResponse =
        if (metadataQueue.isEmpty()) ContactsPageResponse(code = 1000) else metadataQueue.removeFirst()

    override suspend fun listContactEmails(
        page: Int,
        pageSize: Int,
        emailFilter: String?,
        labelIdFilter: String?
    ): ContactEmailsPageResponse =
        error("ContactDetailSyncEngine does not use /emails")

    /** Contacts deleted on Proton: a fetch answers "does not exist", as Proton does (422, Code 2501). */
    val goneIds = mutableSetOf<String>()

    /** The system stopping the run: fetches past this count end it with a cancellation (issue #70). */
    var stopAfterFetches: Int? = null

    /** Every fetch ends with this: a revoked session, a refused client version. */
    var fetchFailure: Exception? = null

    override suspend fun getContact(id: String): GetContactResponse {
        getContactCallCount += 1
        fetchFailure?.let { throw it }
        stopAfterFetches?.let { limit ->
            if (getContactCallCount > limit) throw kotlinx.coroutines.CancellationException("stopped by the system")
        }
        val source = when {
            firstRoundDone && secondRoundContacts != null -> secondRoundContacts
            else -> contacts
        }
        // What Proton answers for a contact it does not hold (seen live 2026-10-01).
        val contact = source[id]?.takeIf { id !in goneIds } ?: throw HttpException(
            Response.error<Unit>(422, """{"Code":2501}""".toResponseBody(null))
        )

        if (!firstRoundDone) {
            firstRoundFetched += id
            if (firstRoundFetched.size == contacts.size) {
                firstRoundDone = true
                if (repeatContacts) firstRoundFetched.clear()
            }
        }
        return GetContactResponse(code = 1000, contact = contact)
    }

    override suspend fun createContacts(request: CreateContactsRequest): CreateContactsResponse =
        error("not used in read-engine tests")

    override suspend fun updateContact(id: String, request: UpdateContactRequest): UpdateContactResponse =
        error("not used in read-engine tests")

    override suspend fun deleteContacts(request: BulkDeleteRequest): BulkDeleteResponse =
        error("not used in read-engine tests")

    override suspend fun labelContactEmails(request: LabelContactEmailsRequest): LabelContactEmailsResponse =
        error("not used in read-engine tests")

    override suspend fun unlabelContactEmails(request: LabelContactEmailsRequest): LabelContactEmailsResponse =
        error("not used in read-engine tests")
}

internal class DetailFakeContactMapDao : ContactMapDao {
    private val rows = HashMap<String, ContactMapEntity>()
    fun snapshot(): Map<String, ContactMapEntity> = rows.toMap()

    /** Back to a [snapshot]: a transaction that did not commit. */
    fun restore(snapshot: Map<String, ContactMapEntity>) {
        rows.clear()
        rows.putAll(snapshot)
    }
    override suspend fun upsert(entry: ContactMapEntity) { rows[entry.protonContactId] = entry }
    override suspend fun upsertAll(entries: List<ContactMapEntity>) {
        entries.forEach { rows[it.protonContactId] = it }
    }
    override suspend fun findByProtonId(id: String) = rows[id]
    override suspend fun findByRawContactId(rawId: Long) =
        rows.values.firstOrNull { it.androidRawContactId == rawId }
    override suspend fun findByProtonUid(uid: String) =
        rows.values.firstOrNull { it.protonUid == uid }
    override suspend fun listLiveProtonIds(): List<String> =
        rows.values.filter { !it.deleted }.map { it.protonContactId }
    override suspend fun listLive(): List<ContactMapEntity> =
        rows.values.filter { !it.deleted }
    override suspend fun countLive(): Int =
        rows.values.count { !it.deleted }
    override suspend fun countUnverified(): Int =
        rows.values.count { !it.deleted && it.isSigned && !it.isVerified }
    override suspend fun listUnverified(): List<ContactMapEntity> =
        rows.values.filter { !it.deleted && it.isSigned && !it.isVerified }
    override suspend fun markSignatureFailed(id: String) {
        rows[id]?.let { rows[id] = it.copy(isSigned = true, isVerified = false) }
    }
    override suspend fun countUnsigned(): Int =
        rows.values.count { !it.deleted && !it.isSigned }
    override suspend fun listUnsigned(): List<ContactMapEntity> =
        rows.values.filter { !it.deleted && !it.isSigned }
    override suspend fun markDeleted(id: String) {
        rows[id]?.let { rows[id] = it.copy(deleted = true) }
    }
    override suspend fun listConflicts(): List<ContactMapEntity> =
        rows.values.filter { it.syncStatus == ContactMapEntity.Status.CONFLICT && !it.deleted }
    override suspend fun resolveConflict(id: String) {
        rows[id]?.let { rows[id] = it.copy(syncStatus = ContactMapEntity.Status.CLEAN, lastError = null) }
    }
    override suspend fun maxLastSyncedAt(): Long? =
        rows.values.filter { !it.deleted }.maxOfOrNull { it.lastSyncedAt }
    override suspend fun deleteByProtonId(id: String) { rows.remove(id) }
    override suspend fun deleteUpToOneStatementOfProtonIds(ids: List<String>) { ids.forEach { rows.remove(it) } }
    override suspend fun setMergeBase(id: String, sealed: ByteArray?) {
        rows[id]?.let { rows[id] = it.copy(lastKnownServerPayload = sealed) }
    }
    override suspend fun mergeBase(id: String): ByteArray? = rows[id]?.lastKnownServerPayload
    override suspend fun setServerLabelIds(id: String, labelIds: String?) {
        rows[id]?.let { rows[id] = it.copy(serverLabelIds = labelIds) }
    }
    override suspend fun markClean(id: String, now: Long) {
        rows[id]?.let {
            rows[id] = it.copy(syncStatus = ContactMapEntity.Status.CLEAN, lastError = null, lastSyncedAt = now)
        }
    }
    override suspend fun markConflict(id: String, error: String) {
        rows[id]?.let { rows[id] = it.copy(syncStatus = ContactMapEntity.Status.CONFLICT, lastError = error) }
    }
    override suspend fun forceRefetch(id: String) {
        rows[id]?.let { rows[id] = it.copy(modifyTime = 0L, contentHash = "") }
    }
    override suspend fun deleteAll() { rows.clear() }
}

internal class DetailFakeApplier(base: Long) {
    private val rows = HashMap<String, MutableList<ExistingRawContact>>()
    private var nextId = base
    var applyCallCount = 0
        private set
    var lastIntents: List<RawContactOpIntent> = emptyList()
        private set

    /** Thrown after the intents were applied: a later chunk failing while earlier ones are committed. */
    var throwAfterApply: Throwable? = null

    /**
     * Runs once, before the next apply, as the user's edit between the pull's check and its batch;
     * that apply then fails as the batch's assert does, with nothing applied (ADR-0010, 2026-11-17).
     */
    var editBeforeNextApply: (() -> Unit)? = null

    /** A provider that hides deleted rows in a recycle bin (Samsung) instead of leaving tombstones. */
    var hasRecycleBin = false

    /**
     * Rows the user edited and the sync has not looked at since (DIRTY). Like the provider, a
     * delete leaves them, unless they are tombstones (ADR-0010, 2026-11-18).
     */
    val editedRawIds = mutableSetOf<Long>()

    /** Contacts the provider cannot be handed at all: left out of the write and named in the result. */
    val tooLargeSourceIds = mutableSetOf<String>()

    private fun deletable(row: ExistingRawContact) = row.deleted || row.rawContactId !in editedRawIds

    fun knownState(): ExistingRawContacts =
        ExistingRawContacts(rows.mapValues { (_, list) -> list.toList() }, hasRecycleBin)

    fun rawIdsFor(sourceId: String): List<Long> =
        rows[sourceId].orEmpty().map { it.rawContactId }

    /** Simulates an external app purging our row outright (no tombstone). */
    fun removeRawContact(sourceId: String) {
        rows.remove(sourceId)
    }

    /** Seeds provider state directly — duplicates, tombstones, foreign recreations. */
    fun seedRow(sourceId: String, rawId: Long, deleted: Boolean = false) {
        rows.getOrPut(sourceId) { ArrayList() } += ExistingRawContact(rawId, deleted)
    }

    // Signature mirrors the applyIntents seam; the fake ignores the account.
    @Suppress("UnusedParameter")
    suspend fun apply(account: Account, intents: List<RawContactOpIntent>): ApplyResult {
        applyCallCount += 1
        editBeforeNextApply?.let { edit ->
            editBeforeNextApply = null
            edit()
            throw android.content.OperationApplicationException("assert failed: row edited")
        }
        lastIntents = intents
        val tooLarge = intents.filter { it is RawContactOpIntent.CreateContact && it.row.sourceId in tooLargeSourceIds }
        for (intent in intents - tooLarge.toSet()) when (intent) {
            is RawContactOpIntent.CreateContact -> seedRow(intent.row.sourceId, nextId++)
            is RawContactOpIntent.DeleteContact -> {
                rows[intent.sourceId]?.removeAll(::deletable)
                rows.entries.removeAll { it.value.isEmpty() }
            }
            is RawContactOpIntent.UpdateContact -> { /* id unchanged */ }
            is RawContactOpIntent.DeleteRawContact -> {
                rows.values.forEach { list -> list.removeAll { it.rawContactId == intent.rawContactId && deletable(it) } }
                rows.entries.removeAll { it.value.isEmpty() }
            }
        }
        throwAfterApply?.let { throw it }
        return ApplyResult(
            insertedContacts = intents.count { it is RawContactOpIntent.CreateContact } - tooLarge.size,
            updatedContacts = intents.count { it is RawContactOpIntent.UpdateContact },
            deletedContacts = intents.count { it is RawContactOpIntent.DeleteContact },
            tooLargeSourceIds = tooLarge.map { (it as RawContactOpIntent.CreateContact).row.sourceId }
        )
    }
}
