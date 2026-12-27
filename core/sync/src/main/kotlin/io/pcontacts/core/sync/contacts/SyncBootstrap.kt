// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.Context
import android.os.RemoteException
import android.provider.ContactsContract
import androidx.room.withTransaction
import io.pcontacts.core.contactswriter.BatchApplier
import io.pcontacts.core.contactswriter.DirtyContactReader
import io.pcontacts.core.contactswriter.DirtyFlagClearer
import io.pcontacts.core.contactswriter.LocalGroupsWriter
import io.pcontacts.core.contactswriter.PhotoDownscaler
import io.pcontacts.core.contactswriter.RawContactDataReader
import io.pcontacts.core.contactswriter.RawContactOpIntent
import io.pcontacts.core.contactswriter.RawContactReader
import io.pcontacts.core.contactswriter.SourceIdWriter
import io.pcontacts.core.contactswriter.TombstoneRestorer
import io.pcontacts.core.crypto.openpgp.BouncyCastleOpenPgpService
import io.pcontacts.core.logging.Logger
import io.pcontacts.core.logging.NoOpSink
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.proton.api.ProtonApiConfig
import io.pcontacts.core.proton.api.contacts.ContactsMetadataPager
import io.pcontacts.core.proton.api.retrofit.ProtonApiFactory
import io.pcontacts.core.protoncontacts.ContactDecrypter
import io.pcontacts.core.protoncontacts.ContactProcessor
import io.pcontacts.core.protoncontacts.ContactSerializer
import io.pcontacts.core.protoncontacts.DecryptedPhoto
import io.pcontacts.core.protoncontacts.PhotoHash
import io.pcontacts.core.protoncontacts.ProtonAdjustment
import io.pcontacts.core.storage.EncryptedSecretStore
import io.pcontacts.core.storage.KeystoreMergeBaseStore
import io.pcontacts.core.storage.MergeBaseStore
import io.pcontacts.core.storage.SharedPreferencesUserPreferences
import io.pcontacts.core.storage.db.DatabaseFactory
import io.pcontacts.core.storage.db.PcontactsDatabase
import io.pcontacts.core.storage.db.dao.OutboxDao
import io.pcontacts.core.storage.db.entity.OutboxEntity
import io.pcontacts.core.storage.db.entity.ProtonAdjustmentEntity
import io.pcontacts.core.sync.auth.SecretStoreHumanVerificationSource
import io.pcontacts.core.sync.auth.storedRefreshConfig
import io.pcontacts.core.sync.auth.storedSession
import io.pcontacts.core.sync.contacts.decrypt.ContactDecryptBootstrap
import io.pcontacts.core.sync.contacts.decrypt.DecryptUnavailableException
import io.pcontacts.core.sync.contacts.decrypt.OpenPgpCardCryptoOp
import io.pcontacts.core.sync.contacts.encrypt.ContactEncryptBootstrap
import io.pcontacts.core.sync.contacts.merge.MergeBaseCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Single composition root for the sync path. The SyncAdapter in :app
 * provides a `ContentProviderClient` (its only privileged resource)
 * and gets back a fully wired engine. Mirrors `AuthBootstrap` for the
 * login flow.
 *
 * Session is hydrated from the persisted SecretStore tokens: post-login,
 * `secretStore.uid()` + `secretStore.accessToken()` are populated; the
 * OkHttp interceptor stack then attaches `x-pm-uid` + `Authorization`
 * to every contacts request automatically. If either is missing the
 * engine's sync() call will fail at the first network hop with a
 * non-sensitive error (401) — which is the desired outcome ("re-login
 * required") rather than a silent zero-contact sync.
 *
 * Two factory methods are exposed:
 *   - `createContactDetailSyncEngine` — full fetch + decrypt + merge
 *     (plan §17 task 17 wired end-to-end). The current read-only path.
 *     Throws `DecryptUnavailableException` if keyPassword / primary key
 *     are missing — re-login required.
 *   - `createBidirectionalEngines` — unlocks the PGP key ring once
 *     and returns both a [ContactWriteEngine] (push) and a
 *     [ContactDetailSyncEngine] (pull) sharing the same session and
 *     key material (ADR-0017 §7B).
 */
// The composition root wires every engine; each entry point is one screen's or one run's wiring.
@Suppress("TooManyFunctions")
object SyncBootstrap {

    suspend fun countVerificationStats(context: Context): Pair<Int, Int> {
        val db = DatabaseFactory.create(context.applicationContext)
        val dao = db.contactMapDao()
        return dao.countLive() to dao.countUnverified()
    }

    /**
     * Returns the live (non-deleted) contacts whose signature
     * verification failed during the last sync. Display name lookup
     * is intentionally left to the caller — it requires a
     * ContentResolver query against ContactsContract, which lives in
     * `:app`. Each ref carries the [androidRawContactId] the caller
     * can resolve and the [protonContactId] the caller can use to
     * cross-reference with Proton's web UI if needed.
     */
    suspend fun listUnverifiedContacts(context: Context): List<UnverifiedContactRef> {
        val db = DatabaseFactory.create(context.applicationContext)
        return db.contactMapDao().listUnverified().map {
            UnverifiedContactRef(
                protonContactId = it.protonContactId,
                androidRawContactId = it.androidRawContactId,
                lastError = it.lastError
            )
        }
    }

    /** Live contacts whose Proton copy carries no signed card: not signed, not failed (review 2026-11-17, F7). */
    suspend fun countUnsignedContacts(context: Context): Int =
        DatabaseFactory.create(context.applicationContext).contactMapDao().countUnsigned()

    /** The contacts counted by [countUnsignedContacts]; display names are the caller's, as for [listUnverifiedContacts]. */
    suspend fun listUnsignedContacts(context: Context): List<UnverifiedContactRef> =
        DatabaseFactory.create(context.applicationContext).contactMapDao().listUnsigned().map {
            UnverifiedContactRef(
                protonContactId = it.protonContactId,
                androidRawContactId = it.androidRawContactId,
                lastError = it.lastError
            )
        }

    /**
     * Returns the local edits that failed permanently and are parked in
     * the outbox quarantine. Display name lookup is left to the caller
     * for the same reason as [listUnverifiedContacts].
     */
    suspend fun listQuarantinedChanges(context: Context): List<QuarantinedChangeRef> {
        val db = DatabaseFactory.create(context.applicationContext)
        return buildQuarantinedChangeRefs(db.outboxDao(), db.contactMapDao())
    }

    /**
     * Returns one quarantined entry to the live queue. The next sync run
     * picks it up; if it fails permanently again it is re-quarantined
     * with a fresh reason.
     */
    suspend fun retryQuarantinedChange(context: Context, outboxId: Long) {
        DatabaseFactory.create(context.applicationContext).outboxDao().requeue(outboxId)
    }

    /**
     * Drops one quarantined entry for good. The local contact keeps
     * whatever state it has; only the pending push is abandoned.
     */
    /**
     * A discarded deletion restores its tombstone, which needs [account] and the Contacts
     * provider: without either it throws a [RemoteException] and the change stays where it was.
     */
    suspend fun discardQuarantinedChange(context: Context, outboxId: Long, account: Account? = null) {
        val appContext = context.applicationContext
        val db = DatabaseFactory.create(appContext)
        discardQuarantinedChange(db.contactMapDao(), db.outboxDao(), outboxId) { id ->
            restoreTombstone(appContext, account, id)
        }
    }

    /** Values conformed to Proton's editor rules before they were sent, newest first (ADR-0017, 2026-10-15). */
    suspend fun listProtonAdjustments(context: Context): List<ProtonAdjustmentRef> {
        val db = DatabaseFactory.create(context.applicationContext)
        return buildProtonAdjustmentRefs(db.protonAdjustmentDao(), db.contactMapDao())
    }

    /** The user has seen an adjustment; it is not listed again unless a later push makes it anew. */
    suspend fun dismissProtonAdjustment(context: Context, protonContactId: String, adjustment: ProtonAdjustment) {
        DatabaseFactory.create(context.applicationContext).protonAdjustmentDao().delete(protonContactId, adjustment.key)
    }

    suspend fun loadLauncherStatus(context: Context): LauncherStatus {
        val db = DatabaseFactory.create(context.applicationContext)
        val contactDao = db.contactMapDao()
        val outboxDao = db.outboxDao()
        val prefs = SharedPreferencesUserPreferences(context.applicationContext)
        // Prefer the recorded sync-success time; fall back to the derived
        // MAX(last_synced_at) so installs upgraded before the sync adapter
        // starts recording keep showing their existing timestamp.
        val effectiveLastSync =
            maxOf(prefs.lastSyncSuccessAtMillis, contactDao.maxLastSyncedAt() ?: 0L)
        return LauncherStatus(
            totalContacts = contactDao.countLive(),
            unverifiedContacts = contactDao.countUnverified(),
            lastSyncedAtMillis = effectiveLastSync.takeIf { it > 0L },
            lastRunAtMillis = maxOf(prefs.lastSyncRunAtMillis, effectiveLastSync).takeIf { it > 0L },
            pendingChanges = outboxDao.countPending(),
            quarantinedChanges = outboxDao.countQuarantined(),
            lastSyncFailed = prefs.lastSyncErrorCode != null,
            lastSyncErrorCode = prefs.lastSyncErrorCode,
            failedContacts = prefs.lastSyncFailedContacts
        )
    }

    /**
     * Suspend because `ContactDecryptBootstrap.createProcessor` makes a
     * blocking network call (`/users`) to fetch the primary armored key
     * before unlocking. The SyncAdapter wraps this in `runBlocking`.
     */
    suspend fun createContactDetailSyncEngine(
        context: Context,
        provider: ContentProviderClient
    ): ContactDetailSyncEngine {
        val appContext = context.applicationContext
        val secretStore = EncryptedSecretStore.create(appContext)
        val session = storedSession(secretStore)
        val refreshConfig = storedRefreshConfig(secretStore, session)
        val apis = ProtonApiFactory(
            config = ProtonApiConfig(),
            session = session,
            refreshConfig = refreshConfig,
            humanVerificationTokens = SecretStoreHumanVerificationSource(secretStore)
        )
        val openPgp = BouncyCastleOpenPgpService()
        val processor = ContactDecryptBootstrap.createProcessor(
            secretStore = secretStore,
            usersApi = apis.users,
            addressesApi = apis.addresses,
            openPgp = openPgp
        )

        val metadataPager = ContactsMetadataPager(api = apis.contacts)
        val db = DatabaseFactory.create(appContext)
        val reader = RawContactReader(provider)
        val dataReader = RawContactDataReader(provider)
        val applier = BatchApplier(provider)
        val groupsWriter = LocalGroupsWriter(provider)
        val mergeBases = KeystoreMergeBaseStore(db.contactMapDao())
        return ContactDetailSyncEngine(
            metadataPager = metadataPager,
            contactsApi = apis.contacts,
            labelsApi = apis.labels,
            processor = processor,
            contactMapDao = db.contactMapDao(),
            readExisting = { account -> withContext(Dispatchers.IO) { reader.readExistingState(account) } },
            hasPendingDelete = hasPendingOutboxDelete(db.outboxDao()),
            hasLocalMutation = { id -> db.outboxDao().findByContact(id).isNotEmpty() },
            hasLiveOutboxRow = { id -> db.outboxDao().findLive(id) != null },
            applyIntents = { account, intents -> withContext(Dispatchers.IO) { applier.apply(account, intents) } },
            reconcileGroups = { acct, labels -> withContext(Dispatchers.IO) { groupsWriter.reconcile(acct, labels) } },
            deletedGroupLabels = { account -> withContext(Dispatchers.IO) { groupsWriter.deletedLabelIds(account) } },
            purgeDeletedGroups = { account -> withContext(Dispatchers.IO) { groupsWriter.purgeDeleted(account) } },
            onProgress = progressSink(context),
            saveMergeBase = { id, contact -> MergeBaseCodec.save(mergeBases, id, contact) },
            readLocalPhotoHash = localPhotoHashReader(dataReader),
            readGroupRowIds = { rawId -> withContext(Dispatchers.IO) { dataReader.readGroupRowIds(rawId) } },
            readLocalRow = { rawId, sourceId -> withContext(Dispatchers.IO) { dataReader.read(rawId, sourceId) } },
            queueUpdate = queueUpdate(db.outboxDao()),
            dropQueuedDelete = dropQueuedDelete(db.outboxDao())
        )
    }

    /**
     * Unlocks the PGP key ring once and returns both a write engine
     * (push) and a read engine (pull) sharing the same session, key
     * material, and database instance. The SyncAdapter calls
     * `writeEngine.push()` **before** `readEngine.sync()` per
     * ADR-0017 §7B (push-before-pull).
     *
     * Throws [DecryptUnavailableException] for the same three failure
     * modes as [createContactDetailSyncEngine].
     *
     * [runIsCurrent] turns false when the account the run started under is
     * removed; the write engine then records nothing more (ADR-0029).
     */
    suspend fun createBidirectionalEngines(
        context: Context,
        provider: ContentProviderClient,
        logger: Logger = RedactingLogger(tag = "ContactWrite", sink = NoOpSink),
        runIsCurrent: () -> Boolean = { true }
    ): Pair<ContactWriteEngine, ContactDetailSyncEngine> {
        val appContext = context.applicationContext
        // The unlock below takes seconds; the card names it instead of a bare spinner.
        progressSink(appContext)(SyncPhase.CONNECTING, 0, 0)
        val secretStore = EncryptedSecretStore.create(appContext)
        val session = storedSession(secretStore)
        val refreshConfig = storedRefreshConfig(secretStore, session)
        val apis = ProtonApiFactory(
            config = ProtonApiConfig(),
            session = session,
            refreshConfig = refreshConfig,
            humanVerificationTokens = SecretStoreHumanVerificationSource(secretStore)
        )
        val openPgp = BouncyCastleOpenPgpService()
        val keySet = ContactDecryptBootstrap.unlockAllKeys(
            secretStore = secretStore,
            usersApi = apis.users,
            addressesApi = apis.addresses,
            openPgp = openPgp,
            logger = logger
        )

        val cardCryptoOp = OpenPgpCardCryptoOp.build(
            openPgp = openPgp,
            decryptionKeys = keySet.decryptionKeys,
            verificationKeys = keySet.verificationKeys
        )
        val processor = ContactProcessor(ContactDecrypter(cardCryptoOp))
        // Encrypt path uses the user primary only — contacts are self-
        // encrypted to the user primary (not address keys), and the
        // detached signature is by the user primary too.
        val serializer = ContactEncryptBootstrap.createSerializer(openPgp, keySet.primary)

        val metadataPager = ContactsMetadataPager(api = apis.contacts)
        val db = DatabaseFactory.create(appContext)
        val reader = RawContactReader(provider)
        val applier = BatchApplier(provider)
        val groupsWriter = LocalGroupsWriter(provider)
        val mergeBases = KeystoreMergeBaseStore(db.contactMapDao(), logger = logger)
        val readDataReader = RawContactDataReader(provider)

        val readEngine = ContactDetailSyncEngine(
            metadataPager = metadataPager,
            contactsApi = apis.contacts,
            labelsApi = apis.labels,
            processor = processor,
            contactMapDao = db.contactMapDao(),
            readExisting = { account -> withContext(Dispatchers.IO) { reader.readExistingState(account) } },
            hasPendingDelete = hasPendingOutboxDelete(db.outboxDao()),
            hasLocalMutation = { id -> db.outboxDao().findByContact(id).isNotEmpty() },
            hasLiveOutboxRow = { id -> db.outboxDao().findLive(id) != null },
            applyIntents = { account, intents -> withContext(Dispatchers.IO) { applier.apply(account, intents) } },
            reconcileGroups = { acct, labels -> withContext(Dispatchers.IO) { groupsWriter.reconcile(acct, labels) } },
            deletedGroupLabels = { account -> withContext(Dispatchers.IO) { groupsWriter.deletedLabelIds(account) } },
            purgeDeletedGroups = { account -> withContext(Dispatchers.IO) { groupsWriter.purgeDeleted(account) } },
            onProgress = progressSink(context),
            saveMergeBase = { id, contact -> MergeBaseCodec.save(mergeBases, id, contact) },
            readLocalPhotoHash = localPhotoHashReader(readDataReader),
            readGroupRowIds = { rawId -> withContext(Dispatchers.IO) { readDataReader.readGroupRowIds(rawId) } },
            readLocalRow = { rawId, sourceId -> withContext(Dispatchers.IO) { readDataReader.read(rawId, sourceId) } },
            readDirtyRawIds = dirtyRawIds(provider),
            queuedCreates = queuedCreates(db.outboxDao()),
            queueUpdate = queueUpdate(db.outboxDao()),
            dropQueuedDelete = dropQueuedDelete(db.outboxDao()),
            // Same production logger as the write engine — the pull path was
            // previously wired to NoOpSink, so read-path failures (fetch /
            // decrypt / parse) were invisible in production logs.
            logger = logger
        )

        val writeEngine = buildWriteEngine(
            apis,
            db,
            provider,
            processor,
            serializer,
            mergeBases,
            logger,
            context,
            runIsCurrent
        )
        return writeEngine to readEngine
    }

    // The pieces of the one session both engines share; the count is structural.
    @Suppress("LongParameterList")
    private fun buildWriteEngine(
        apis: ProtonApiFactory,
        db: PcontactsDatabase,
        provider: ContentProviderClient,
        processor: ContactProcessor,
        serializer: ContactSerializer,
        mergeBases: MergeBaseStore,
        logger: Logger,
        context: Context,
        runIsCurrent: () -> Boolean
    ): ContactWriteEngine {
        val prefs = SharedPreferencesUserPreferences(context.applicationContext)
        val dirtyReader = DirtyContactReader(provider)
        val dataReader = RawContactDataReader(provider)
        val dirtyClearer = DirtyFlagClearer(provider)
        val sourceIdWriter = SourceIdWriter(provider)
        return ContactWriteEngine(
            contactsApi = apis.contacts,
            serializer = serializer,
            outboxDao = db.outboxDao(),
            contactMapDao = db.contactMapDao(),
            logger = logger,
            mergeBases = mergeBases,
            bulkDeleteApprovedAt = { prefs.bulkDeleteApprovedAtMillis },
            inTransaction = { block -> db.withTransaction { block() } },
            runIsCurrent = runIsCurrent,
            readDirtyContacts = { account ->
                withContext(Dispatchers.IO) { dirtyReader.readDirty(account) }
            },
            hasLiveRow = { account, protonContactId ->
                withContext(Dispatchers.IO) {
                    RawContactReader(provider).readExistingState(account).rowsBySourceId[protonContactId]
                        .orEmpty().any { !it.deleted }
                }
            },
            liveRawId = { account, protonContactId ->
                withContext(Dispatchers.IO) {
                    RawContactReader(provider).readExistingState(account).rowsBySourceId[protonContactId]
                        .orEmpty().filter { !it.deleted }.minOfOrNull { it.rawContactId }
                }
            },
            readContactRow = { rawContactId, sourceId ->
                withContext(Dispatchers.IO) { dataReader.read(rawContactId, sourceId) }
            },
            clearDirtyFlag = { account, rawContactId ->
                withContext(Dispatchers.IO) { dirtyClearer.clearDirty(account, rawContactId) }
            },
            purgeRow = { account, rawContactId ->
                withContext(Dispatchers.IO) {
                    BatchApplier(provider).apply(account, listOf(RawContactOpIntent.DeleteRawContact(rawContactId)))
                }
            },
            writeSourceId = { account, rawContactId, sourceId ->
                withContext(Dispatchers.IO) { sourceIdWriter.writeSourceId(account, rawContactId, sourceId) }
            },
            // Failures propagate: the engine backs off or quarantines, never local-wins.
            fetchServerContact = { protonContactId ->
                processor.process(apis.contacts.getContact(protonContactId).contact)
            },
            fitPhoto = { photo -> PhotoDownscaler.fitForProton(photo.data)?.let { DecryptedPhoto(it, "image/jpeg") } },
            groupLabelIds = { account ->
                withContext(Dispatchers.IO) { LocalGroupsWriter(provider).labelIdsByRowId(account) }
            },
            recordAdjustments = { protonContactId, adjustments ->
                val now = System.currentTimeMillis()
                val rows = adjustments.map { ProtonAdjustmentEntity(protonContactId, it.key, now) }
                if (rows.isNotEmpty()) db.protonAdjustmentDao().upsert(rows)
            },
            onProgress = progressSink(context)
        )
    }

    /**
     * The user cancelled a deletion still in its grace period (Settings).
     * Restores the tombstoned row through the sync-adapter URI when the
     * provider still has it; without the row, the next pull recreates
     * the contact. Returns true when restored. Throws a [RemoteException],
     * with the deletion still queued, when the provider cannot be reached.
     */
    suspend fun cancelPendingDelete(context: Context, account: Account, protonContactId: String): Boolean {
        val appContext = context.applicationContext
        val db = DatabaseFactory.create(appContext)
        return cancelPendingDelete(db.contactMapDao(), db.outboxDao(), protonContactId) { id ->
            restoreTombstone(appContext, account, id)
        }
    }

    /**
     * How many deleted rows of the contact were made live again. Zero means the provider holds
     * none. Without an account or a provider there is no answer, and "none" would let the caller
     * go on while the tombstone stays to be queued as a deletion again (review 2026-12-27).
     */
    private suspend fun restoreTombstone(appContext: Context, account: Account?, protonContactId: String): Int =
        withContext(Dispatchers.IO) {
            account ?: throw RemoteException("no account to restore the deleted row under")
            val provider = appContext.contentResolver.acquireContentProviderClient(ContactsContract.AUTHORITY)
                ?: throw RemoteException("no Contacts provider to restore the deleted row")
            try {
                val mapped = DatabaseFactory.create(appContext).contactMapDao().findByProtonId(protonContactId)
                TombstoneRestorer(provider).restore(account, protonContactId, mapped?.androidRawContactId)
            } finally {
                @Suppress("DEPRECATION")
                provider.release()
            }
        }

    /**
     * The user's answer to a conflict row (Settings): phone version or Proton version. Keeping
     * Proton's version of a contact deleted here restores its tombstone first, which needs
     * [account] and the Contacts provider: without either it throws a [RemoteException] and the
     * question stays open ([answerConflict]).
     */
    suspend fun resolveConflict(
        context: Context,
        protonContactId: String,
        useLocal: Boolean,
        account: Account? = null
    ) {
        val appContext = context.applicationContext
        val db = DatabaseFactory.create(appContext)
        answerConflict(
            db.contactMapDao(),
            db.outboxDao(),
            protonContactId,
            useLocal,
            System.currentTimeMillis(),
            restoreTombstones = { id -> restoreTombstone(appContext, account, id) }
        ) {
            db.withTransaction { it() }
        }
    }
}

/**
 * A non-quarantined outbox DELETE means the user's local deletion is
 * still propagating to Proton — the pull engine must not resurrect
 * the contact meanwhile (ADR-0022).
 */
private fun hasPendingOutboxDelete(outboxDao: OutboxDao): suspend (String) -> Boolean =
    { protonContactId ->
        outboxDao.findByContact(protonContactId).any {
            !it.quarantined && it.opType == OutboxEntity.OpType.DELETE
        }
    }

/** Drops the contact's queued DELETE, once Proton has deleted it too (ADR-0017, 2026-10-01). */
private fun dropQueuedDelete(outboxDao: OutboxDao): suspend (String) -> Unit = { protonContactId ->
    val live = outboxDao.findLive(protonContactId)
    if (live?.opType == OutboxEntity.OpType.DELETE) outboxDao.deleteById(live.id)
}

/** The creates queued or failed, ready or backing off (ADR-0017, 2026-10-15). */
private fun queuedCreates(outboxDao: OutboxDao): suspend () -> List<OutboxEntity> = {
    (outboxDao.listReady(Long.MAX_VALUE) + outboxDao.listQuarantined()).filter { it.opType == OutboxEntity.OpType.CREATE }
}

/** The rows the user edited or deleted that the push has not picked up yet (ADR-0017, 2026-10-15). */
private fun dirtyRawIds(provider: ContentProviderClient): suspend (Account) -> Set<Long> = { account ->
    withContext(Dispatchers.IO) { DirtyContactReader(provider).readDirty(account).map { it.rawContactId }.toSet() }
}

/** An ordinary UPDATE for the contact; the push merges and sends what only the phone holds (ADR-0023). */
private fun queueUpdate(outboxDao: OutboxDao): suspend (String) -> Unit = { protonContactId ->
    outboxDao.enqueue(protonContactId, OutboxEntity.OpType.UPDATE, "", System.currentTimeMillis())
}

/** Persists the run's phase and its "N of total" so the Settings card can show them while it is in flight. */
private fun progressSink(context: Context): (SyncPhase, Int, Int) -> Unit {
    val prefs = SharedPreferencesUserPreferences(context.applicationContext)
    return { phase, done, total ->
        prefs.syncProgressPhase = phase.code
        prefs.syncProgressDone = done
        prefs.syncProgressTotal = total
    }
}

/** The digest of the photo the provider holds for a RawContact, or null when it has none. */
private fun localPhotoHashReader(dataReader: RawContactDataReader): suspend (Long) -> String? = { rawContactId ->
    withContext(Dispatchers.IO) { dataReader.read(rawContactId, "")?.photo?.data?.let(PhotoHash::of) }
}
