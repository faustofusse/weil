package ar.fausto.weil

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableSharedFlow

/** Keyset cursor for journal and register pages: strictly older rows begin here. */
data class LedgerCursor(val date: Long, val id: String)

/**
 * Double-entry store: transactions (the journal header) with balanced
 * postings (the movements). All multi-statement writes happen inside
 * begin/commit on the same connection+dispatcher, mirroring an SQL transaction.
 */
class TransactionsRepository(private val db: DatabaseProvider) {

    /** Emitted after every local mutation; screens collect it to refresh. */
    val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Ids of transactions whose vector a write just dropped (payee, note or
     * accounts changed, and those make up the embedded text). [AppGraph]
     * re-embeds them in the background, so a corrected row can be found
     * again as a precedent without waiting for the manual sweep.
     */
    val staleVectors = MutableSharedFlow<List<String>>(extraBufferCapacity = 64)

    suspend fun syncNow() {
        db.use { it.sync() }
    }

    suspend fun add(
        date: Long,
        payee: String,
        note: String?,
        drafts: List<DraftPosting>,
        timeKnown: Boolean = true,
        sourceDocumentId: String? = null,
        sources: List<TransactionSource> = emptyList(),
        /** Only the QR placeholder writes zero-amount postings; see [resolvePostings]. */
        allowZeroAmounts: Boolean = false,
        /**
         * Id to write under, when the caller already showed the row (the
         * optimistic path in `LedgerState.record`): the row on screen and
         * the row in the database must be the same one, or tapping it before
         * the write lands opens a detail screen for an id that isn't there.
         */
        id: String? = null,
    ): String {
        val txId = id ?: Uuid.random().toString()
        val postings = resolvePostings(drafts, allowZero = allowZeroAmounts)
            .map { it.copy(transactionId = txId) }
        writeAtomically {
            insertTransaction(txId, date, payee, note, timeKnown, sourceDocumentId)
            insertPostings(postings)
            insertSources(txId, sources)
        }
        emitChange()
        return txId
    }

    /**
     * Batch insert of reviewed import candidates: one SQL transaction for the
     * whole set, so a failure halfway leaves the ledger untouched. Returns the
     * new transaction ids in input order.
     */
    suspend fun addAll(entries: List<NewTransaction>): List<String> = replaceAll(emptyList(), entries)

    /**
     * [addAll], deleting [deleteIds] (postings and provenance with them) in
     * the same SQL transaction: a rebuilt broker import swaps its old rows
     * for new ones, and a failure halfway must leave the old ones in place.
     */
    suspend fun replaceAll(deleteIds: List<String>, entries: List<NewTransaction>): List<String> {
        val doomed = deleteIds.distinct()
        if (entries.isEmpty() && doomed.isEmpty()) return emptyList()
        val prepared = entries.map { entry ->
            val txId = Uuid.random().toString()
            txId to (entry to resolvePostings(entry.drafts).map { it.copy(transactionId = txId) })
        }
        writeAtomically {
            if (doomed.isNotEmpty()) {
                val idList = quoteList(doomed)
                execute("delete from postings where transaction_id in ($idList)", null)
                execute("delete from transaction_sources where transaction_id in ($idList)", null)
                execute("delete from transactions where id in ($idList)", null)
            }
            for ((txId, pair) in prepared) {
                val (entry, postings) = pair
                insertTransaction(
                    txId,
                    entry.date,
                    entry.payee,
                    entry.note,
                    entry.timeKnown,
                    entry.sourceDocumentId,
                    entry.accountGuessed,
                )
                insertPostings(postings)
                insertSources(txId, entry.sources)
            }
        }
        emitChange()
        return prepared.map { it.first }
    }

    suspend fun update(
        id: String,
        date: Long,
        payee: String,
        note: String?,
        drafts: List<DraftPosting>,
        timeKnown: Boolean = true,
    ) {
        val postings = resolvePostings(drafts).map { it.copy(transactionId = id) }
        writeAtomically {
            execute(
                // The embedding is dropped because payee/note/accounts are
                // exactly what it was computed from; the next sweep
                // recomputes it. Cheaper and safer than keeping a vector that
                // describes a transaction the user just rewrote.
                if (note.isNullOrBlank()) {
                    "update transactions set date = :date, payee = :payee, note = null," +
                        " time_known = :time_known, embedding = null, embedding_model = null," +
                        " account_guessed = 0 where id = :id"
                } else {
                    "update transactions set date = :date, payee = :payee, note = :note," +
                        " time_known = :time_known, embedding = null, embedding_model = null," +
                        " account_guessed = 0 where id = :id"
                },
                buildMap {
                    put(":date", date)
                    put(":payee", payee.trim())
                    put(":time_known", if (timeKnown) 1L else 0L)
                    put(":id", id)
                    if (!note.isNullOrBlank()) put(":note", note.trim())
                },
            )
            execute("delete from postings where transaction_id = :id", mapOf(":id" to id))
            insertPostings(postings)
        }
        emitChange()
        staleVectors.tryEmit(listOf(id))
    }

    /**
     * Repoints one leg of a transaction at another account, leaving every
     * other field alone. Deliberately narrower than [update]: the category
     * guess for a QR payment lands while the wallet's push may be completing
     * the same row, and a full rewrite from a stale snapshot would erase the
     * amount that arrived in between. It also sidesteps [resolvePostings],
     * which rejects the zero amounts a QR placeholder is made of.
     *
     * Matching on [fromAccountId] is what makes it idempotent and safe: if
     * the user already recategorized the row by hand, nothing matches and
     * nothing is written.
     *
     * Returns true when a posting actually moved.
     */
    suspend fun recategorize(
        transactionId: String,
        fromAccountId: String,
        toAccountId: String,
    ): Boolean {
        if (fromAccountId == toAccountId) return false
        val postingIds = db.useForRead { d ->
            d.query(
                "select id from postings where transaction_id = :tx and account_id = :from",
                mapOf(":tx" to transactionId, ":from" to fromAccountId),
            ) { rows -> rows.mapNotNull { it.firstOrNull()?.toString() }.toList() }
        }
        if (postingIds.isEmpty()) return false
        writeAtomically {
            execute(
                "update postings set account_id = :to where id in (${quoteList(postingIds)})",
                mapOf(":to" to toAccountId),
            )
            // The accounts are part of the canonical text the vector was
            // built from, so it no longer describes this row; the next sweep
            // recomputes it. Same reasoning as [update].
            execute(
                "update transactions set embedding = null, embedding_model = null where id = :id",
                mapOf(":id" to transactionId),
            )
        }
        emitChange()
        staleVectors.tryEmit(listOf(transactionId))
        return true
    }

    /** Current payee of each of [ids] that still exists. */
    suspend fun payees(ids: List<String>): Map<String, String> {
        val unique = ids.distinct()
        if (unique.isEmpty()) return emptyMap()
        return db.useForRead { d ->
            d.query("select id, payee from transactions where id in (${quoteList(unique)})", null) { rows ->
                rows.filter { it.size >= 2 }.mapNotNull { row ->
                    val id = row[0]?.toString() ?: return@mapNotNull null
                    id to (row[1]?.toString() ?: "")
                }.toMap()
            }
        }
    }

    /**
     * Batch rename: sets the payee of every one of [ids] to [payee] in one SQL
     * transaction and returns the previous payees, so the caller's Deshacer
     * can hand them to [restorePayees]. Only the payee changes — date,
     * postings and provenance stay as they are.
     */
    suspend fun renamePayees(ids: List<String>, payee: String): Map<String, String> {
        val previous = payees(ids)
        if (previous.isEmpty()) return emptyMap()
        writeAtomically {
            execute(
                // The payee is part of the canonical text the vector was
                // built from; same reasoning as [update].
                "update transactions set payee = :payee, embedding = null, embedding_model = null" +
                    " where id in (${quoteList(previous.keys.toList())})",
                mapOf(":payee" to payee.trim()),
            )
        }
        emitChange()
        staleVectors.tryEmit(previous.keys.toList())
        return previous
    }

    /** The Deshacer half of [renamePayees]. */
    suspend fun restorePayees(previous: Map<String, String>) {
        if (previous.isEmpty()) return
        writeAtomically {
            for ((id, payee) in previous) {
                execute(
                    "update transactions set payee = :payee, embedding = null, embedding_model = null where id = :id",
                    mapOf(":payee" to payee, ":id" to id),
                )
            }
        }
        emitChange()
        staleVectors.tryEmit(previous.keys.toList())
    }

    suspend fun delete(id: String) {
        writeAtomically {
            // postings first: cross-connection FK cascades are not enforced
            execute("delete from postings where transaction_id = :id", mapOf(":id" to id))
            execute("delete from transaction_sources where transaction_id = :id", mapOf(":id" to id))
            execute("delete from transactions where id = :id", mapOf(":id" to id))
        }
        emitChange()
    }

    /**
     * Hard-deletes a set of transactions (postings and provenance with them)
     * in one SQL transaction, so a failure halfway leaves the ledger
     * untouched. Returns the number of rows actually removed. Irreversible
     * here — undo is the caller's job, same shape as [delete]'s callers: read
     * the rows back *before* calling this and re-create them on Deshacer.
     */
    suspend fun deleteAll(ids: List<String>): Int {
        val unique = ids.distinct()
        if (unique.isEmpty()) return 0
        val idList = quoteList(unique)
        writeAtomically {
            execute("delete from postings where transaction_id in ($idList)", null)
            execute("delete from transaction_sources where transaction_id in ($idList)", null)
            execute("delete from transactions where id in ($idList)", null)
        }
        emitChange()
        return unique.size
    }

    /**
     * Attaches incoming events to transactions that already record them: adds
     * the provenance rows and, for a half-recorded transfer, repoints the
     * dangling category leg at the event's own account. One SQL transaction for
     * the whole batch; the returned undos restore the previous state
     * ([revertAssociations]).
     */
    suspend fun associate(ops: List<AssociateOp>): List<AssociationUndo> {
        if (ops.isEmpty()) return emptyList()
        // Read the accounts being repointed before the write, so undo can put
        // them back exactly as they were.
        val previous = ops.mapNotNull { it.retargetPostingId }.let { postingIds ->
            if (postingIds.isEmpty()) {
                emptyMap()
            } else {
                db.useForRead { d ->
                    d.query(
                        "select id, account_id from postings where id in (${quoteList(postingIds)})",
                        null,
                    ) { rows ->
                        rows.filter { it.size >= 2 }.mapNotNull { row ->
                            val id = row[0]?.toString() ?: return@mapNotNull null
                            val accountId = row[1]?.toString() ?: return@mapNotNull null
                            id to accountId
                        }.toMap()
                    }
                }
            }
        }
        val flagged = ops.filter { it.accountGuessed != null }.map { it.transactionId }
        val previousGuessed = if (flagged.isEmpty()) {
            emptyMap()
        } else {
            db.useForRead { d ->
                d.query(
                    "select id, account_guessed from transactions where id in (${quoteList(flagged)})",
                    null,
                ) { rows ->
                    rows.filter { it.size >= 2 }.mapNotNull { row ->
                        val id = row[0]?.toString() ?: return@mapNotNull null
                        id to ((row[1] as? Number)?.toLong() == 1L)
                    }.toMap()
                }
            }
        }
        writeAtomically {
            for (op in ops) {
                insertSources(op.transactionId, op.sources)
                if (op.retargetPostingId != null && op.retargetAccountId != null) {
                    execute(
                        "update postings set account_id = :account where id = :id",
                        mapOf(":account" to op.retargetAccountId, ":id" to op.retargetPostingId),
                    )
                    dropVector(op.transactionId)
                    op.accountGuessed?.let { setGuessed(op.transactionId, it) }
                }
            }
        }
        emitChange()
        ops.filter { it.retargetPostingId != null && it.retargetAccountId != null }
            .map { it.transactionId }
            .takeIf { it.isNotEmpty() }
            ?.let { staleVectors.tryEmit(it) }
        return ops.map { op ->
            AssociationUndo(
                transactionId = op.transactionId,
                sources = op.sources,
                postingId = op.retargetPostingId?.takeIf { op.retargetAccountId != null },
                previousAccountId = op.retargetPostingId?.let { previous[it] },
                previousGuessed = previousGuessed[op.transactionId]
                    ?.takeIf { op.accountGuessed != null && op.retargetPostingId != null && op.retargetAccountId != null },
            )
        }
    }

    /** Undo for [associate]: drops the added sources and restores repointed legs. */
    suspend fun revertAssociations(undos: List<AssociationUndo>) {
        if (undos.isEmpty()) return
        writeAtomically {
            for (undo in undos) {
                for (source in undo.sources) {
                    execute(
                        "delete from transaction_sources where transaction_id = :tx" +
                            " and kind = :kind and ref = :ref",
                        mapOf(
                            ":tx" to undo.transactionId,
                            ":kind" to source.kind.db,
                            ":ref" to source.ref,
                        ),
                    )
                }
                if (undo.postingId != null && undo.previousAccountId != null) {
                    execute(
                        "update postings set account_id = :account where id = :id",
                        mapOf(":account" to undo.previousAccountId, ":id" to undo.postingId),
                    )
                    dropVector(undo.transactionId)
                }
                undo.previousGuessed?.let { setGuessed(undo.transactionId, it) }
            }
        }
        emitChange()
        undos.filter { it.postingId != null && it.previousAccountId != null }
            .map { it.transactionId }
            .takeIf { it.isNotEmpty() }
            ?.let { staleVectors.tryEmit(it) }
    }

    /**
     * Blocking step of reconciliation: every transaction dated in
     * [from]..[to] (epoch ms, inclusive) with its legs, each leg's account
     * type, and the origins already attached. Deliberately one window query
     * instead of a lookup per candidate — a statement asks about forty rows at
     * once and they all share the same window.
     */
    suspend fun reconcileFacts(from: Long, to: Long): List<LedgerFact> = db.useForRead { d ->
        val clocked = HashSet<String>()
        val guessed = HashSet<String>()
        val legs = d.query(
            "select t.id, t.date, t.payee, p.id, p.account_id, a.type, p.amount_minor, p.commodity," +
                " t.time_known, t.account_guessed" +
                " from transactions t" +
                " join postings p on p.transaction_id = t.id" +
                " left join accounts a on a.id = p.account_id" +
                " where t.date >= :from and t.date <= :to",
            mapOf(":from" to from, ":to" to to),
        ) { rows ->
            val acc = LinkedHashMap<String, Triple<Long, String, MutableList<FactLeg>>>()
            for (row in rows) {
                if (row.size < 10) continue
                if ((row[8] as? Number)?.toLong() == 1L) clocked += row[0].toString()
                if ((row[9] as? Number)?.toLong() == 1L) guessed += row[0].toString()
                val txId = row[0]?.toString() ?: continue
                val date = (row[1] as? Number)?.toLong() ?: continue
                val payee = row[2]?.toString() ?: ""
                val postingId = row[3]?.toString() ?: continue
                val accountId = row[4]?.toString() ?: continue
                val amount = (row[6] as? Number)?.toLong() ?: continue
                val commodity = row[7]?.toString() ?: continue
                acc.getOrPut(txId) { Triple(date, payee, mutableListOf()) }.third += FactLeg(
                    postingId = postingId,
                    accountId = accountId,
                    type = AccountType.fromDb(row[5]?.toString()),
                    amountMinor = amount,
                    commodity = commodity,
                )
            }
            acc
        }
        if (legs.isEmpty()) return@useForRead emptyList()
        val sources = d.query(
            "select transaction_id, kind, ref, event_key from transaction_sources" +
                " where transaction_id in (${quoteList(legs.keys.toList())})",
            null,
        ) { rows ->
            val keys = mutableMapOf<String, MutableSet<String>>()
            val refs = mutableMapOf<String, MutableSet<String>>()
            for (row in rows) {
                if (row.size < 4) continue
                val txId = row[0]?.toString() ?: continue
                row[2]?.toString()?.let { refs.getOrPut(txId) { mutableSetOf() } += it }
                row[3]?.toString()?.let { keys.getOrPut(txId) { mutableSetOf() } += it }
            }
            keys to refs
        }
        legs.map { (txId, value) ->
            val (date, payee, factLegs) = value
            LedgerFact(
                transactionId = txId,
                date = date,
                payee = payee,
                legs = factLegs,
                eventKeys = sources.first[txId].orEmpty(),
                sourceRefs = sources.second[txId].orEmpty(),
                ownAccountGuessed = txId in guessed,
                timeKnown = txId in clocked,
            )
        }
    }


    /**
     * Which of [refs] already belong to some transaction. The inbox asks this
     * to stop re-offering a notification it has already turned into (or
     * attached to) a transaction; passing the refs in keeps it one bounded
     * query instead of loading the whole provenance table.
     */
    suspend fun knownSourceRefs(refs: List<String>): Set<String> {
        if (refs.isEmpty()) return emptySet()
        return db.useForRead { d ->
            d.query(
                "select ref from transaction_sources where ref in (${quoteList(refs)})",
                null,
            ) { rows -> rows.mapNotNull { it.firstOrNull()?.toString() }.toSet() }
        }
    }

    /** Every origin recorded for one transaction, oldest first. */
    /**
     * The other direction of [sources]: which transactions already record this
     * origin. Used by the message detail screens to show a neighbour as
     * already linked instead of offering the link again.
     */
    suspend fun transactionsForSource(kind: EventSource, ref: String): Set<String> =
        db.useForRead { d ->
            d.query(
                "select transaction_id from transaction_sources where kind = :kind and ref = :ref",
                mapOf(":kind" to kind.db, ":ref" to ref),
            ) { rows -> rows.mapNotNull { it.firstOrNull()?.toString() }.toSet() }
        }

    /**
     * Same question for many refs at once. One query instead of one per
     * neighbour: the suggestion path asks this about every similar
     * notification it found, and a round trip through the DB dispatcher per
     * row is most of that step's time.
     */
    suspend fun transactionsForSources(
        kind: EventSource,
        refs: List<String>,
    ): Map<String, List<String>> {
        if (refs.isEmpty()) return emptyMap()
        val inList = refs.joinToString(",") { "'" + it.replace("'", "''") + "'" }
        return db.useForRead { d ->
            d.query(
                "select ref, transaction_id from transaction_sources" +
                    " where kind = :kind and ref in ($inList)",
                mapOf(":kind" to kind.db),
            ) { rows ->
                rows.filter { it.size >= 2 }.mapNotNull { row ->
                    val ref = row[0]?.toString() ?: return@mapNotNull null
                    val id = row[1]?.toString() ?: return@mapNotNull null
                    ref to id
                }.toList()
            }.groupBy({ it.first }, { it.second })
        }
    }

    suspend fun sources(transactionId: String): List<StoredSource> = db.useForRead { d ->
        d.query(
            "select kind, ref, event_key, created_at from transaction_sources" +
                " where transaction_id = :id order by created_at",
            mapOf(":id" to transactionId),
        ) { rows ->
            rows.filter { it.size >= 4 }.mapNotNull { row ->
                val kind = EventSource.fromDb(row[0]?.toString()) ?: return@mapNotNull null
                StoredSource(
                    kind = kind,
                    ref = row[1]?.toString() ?: "",
                    eventKey = row[2]?.toString(),
                    createdAt = (row[3] as? Number)?.toLong() ?: 0L,
                )
            }.toList()
        }
    }

    /**
     * Batch read of [sources]: one query for every id in [ids], grouped by
     * transaction. Ids with no provenance simply map to nothing.
     */
    suspend fun sourcesFor(ids: List<String>): Map<String, List<StoredSource>> {
        val unique = ids.distinct()
        if (unique.isEmpty()) return emptyMap()
        return db.useForRead { d ->
            d.query(
                "select transaction_id, kind, ref, event_key, created_at from transaction_sources" +
                    " where transaction_id in (${quoteList(unique)}) order by created_at",
                null,
            ) { rows ->
                val grouped = mutableMapOf<String, MutableList<StoredSource>>()
                for (row in rows) {
                    if (row.size < 5) continue
                    val txId = row[0]?.toString() ?: continue
                    val kind = EventSource.fromDb(row[1]?.toString()) ?: continue
                    grouped.getOrPut(txId) { mutableListOf() } += StoredSource(
                        kind = kind,
                        ref = row[2]?.toString() ?: "",
                        eventKey = row[3]?.toString(),
                        createdAt = (row[4] as? Number)?.toLong() ?: 0L,
                    )
                }
                grouped
            }
        }
    }

    /**
     * Drops one origin row ([source], as returned by [sources]) from a
     * transaction — the undo side of an accidental "Vincular" tap.
     * [source]'s `eventKey` is carried along so the caller can re-attach it
     * exactly (via [associate]) if the user hits undo.
     */
    suspend fun unlink(transactionId: String, source: StoredSource) {
        writeAtomically {
            execute(
                "delete from transaction_sources where transaction_id = :tx" +
                    " and kind = :kind and ref = :ref",
                mapOf(
                    ":tx" to transactionId,
                    ":kind" to source.kind.db,
                    ":ref" to source.ref,
                ),
            )
        }
        emitChange()
    }

    /**
     * Dev utility: hard-deletes every transaction (and its postings) whose
     * date falls within [from, to] (both inclusive, epoch ms). Returns the
     * number of transactions removed. Irreversible — no undo, unlike
     * [delete].
     */
    suspend fun deleteRange(from: Long, to: Long): Int {
        val ids = db.useForRead { d ->
            d.query(
                "select id from transactions where date >= :from and date <= :to",
                mapOf(":from" to from, ":to" to to),
            ) { rows -> rows.mapNotNull { it.firstOrNull()?.toString() }.toList() }
        }
        if (ids.isEmpty()) return 0
        writeAtomically {
            val idList = quoteList(ids)
            execute("delete from postings where transaction_id in ($idList)", null)
            execute("delete from transaction_sources where transaction_id in ($idList)", null)
            execute("delete from transactions where id in ($idList)", null)
        }
        emitChange()
        return ids.size
    }

    /**
     * Page of the journal, newest first; postings grouped in memory.
     *
     * [accountIds] restricts it to transactions with a leg on one of those
     * accounts (a category and its children, say). Whole transactions, not
     * postings: the row shows origin → destination, so the other leg has to
     * come along even though it isn't in the filter.
     *
     * [query] is the journal's search field, and it is a **predicate on the
     * query, not a filter on the page**: matching in memory over the pages
     * already fetched means "Coto" finds nothing older than what the user
     * happened to scroll, which reads as "the app forgot that purchase".
     * Keyset pagination composes with it unchanged — the cursor still walks
     * `date desc, id desc`, only over a smaller set.
     */
    suspend fun page(
        limit: Int = LIST_PAGE_SIZE,
        before: LedgerCursor? = null,
        accountIds: List<String>? = null,
        query: String? = null,
        fromDate: Long? = null,
        toDate: Long? = null,
    ): List<Transaction> =
        db.useForRead { d ->
            if (accountIds != null && accountIds.isEmpty()) return@useForRead emptyList()
            val scope = accountIds?.let {
                " t.id in (select transaction_id from postings where account_id in (${quoteList(it)}))"
            }
            val text = query?.trim()?.takeIf { it.isNotEmpty() }
            val search = if (text == null) null else TX_SEARCH_FILTER
            val where = listOfNotNull(
                if (before == null) null else TX_CURSOR_FILTER,
                scope,
                search,
                if (fromDate == null) null else "t.date >= :fromDate",
                if (toDate == null) null else "t.date <= :toDate",
            )
            val txs = d.query(
                "select t.id, t.date, t.payee, t.note, t.created_at, t.time_known" +
                    " from transactions t" +
                    (if (where.isEmpty()) "" else where.joinToString(" and ", prefix = " where ")) +
                    " order by t.date desc, t.id desc limit $limit",
                pageParams(before, text, fromDate, toDate),
            ) { rows ->
                rows.filter { it.size >= 6 }.map { row ->
                    Transaction(
                        id = row[0]?.toString() ?: "",
                        date = (row[1] as? Number)?.toLong() ?: 0L,
                        payee = row[2]?.toString() ?: "",
                        note = row[3]?.toString(),
                        createdAt = (row[4] as? Number)?.toLong() ?: 0L,
                        postings = emptyList(),
                        timeKnown = isTimeKnown(row[5]),
                    )
                }.toList()
            }
            if (txs.isEmpty()) {
                txs
            } else {
                val byTx = d.query(
                    "select $POSTING_COLUMNS from postings" +
                        " where transaction_id in (${quoteList(txs.map { it.id })})",
                    null,
                ) { rows ->
                    val grouped = mutableMapOf<String, MutableList<Posting>>()
                    for (row in rows) {
                        val posting = postingOf(row) ?: continue
                        grouped.getOrPut(posting.transactionId) { mutableListOf() } += posting
                    }
                    grouped
                }
                txs.map { tx -> tx.copy(postings = byTx[tx.id].orEmpty()) }
            }
        }

    /** One transaction with its postings, or null when unknown. */
    suspend fun get(id: String): Transaction? = db.useForRead { d ->
        val safe = quoteList(listOf(id))
        val tx = d.query(
            "select id, date, payee, note, created_at, time_known from transactions" +
                " where id in ($safe)",
            null,
        ) { rows ->
            rows.filter { it.size >= 6 }.map { row ->
                Transaction(
                    id = row[0]?.toString() ?: "",
                    date = (row[1] as? Number)?.toLong() ?: 0L,
                    payee = row[2]?.toString() ?: "",
                    note = row[3]?.toString(),
                    createdAt = (row[4] as? Number)?.toLong() ?: 0L,
                    postings = emptyList(),
                    timeKnown = isTimeKnown(row[5]),
                )
            }.firstOrNull()
        } ?: return@useForRead null
        tx.copy(
            postings = d.query(
                "select $POSTING_COLUMNS from postings" +
                    " where transaction_id in ($safe)",
                null,
            ) { rows ->
                rows.mapNotNull { row -> postingOf(row) }.toList()
            },
        )
    }

    /**
     * Full transactions (every posting, not just the one on the account whose
     * register is being shown) for a batch of ids, keyed by id. Used to feed
     * the same [TransactionRow] the journal and Home render, so a register
     * row reads identically instead of reimplementing its own amount/route
     * logic from a single posting.
     */
    suspend fun getAll(ids: List<String>): Map<String, Transaction> {
        if (ids.isEmpty()) return emptyMap()
        val idList = quoteList(ids)
        return db.useForRead { d ->
            val txs = d.query(
                "select id, date, payee, note, created_at, time_known from transactions" +
                    " where id in ($idList)",
                null,
            ) { rows ->
                rows.filter { it.size >= 6 }.map { row ->
                    Transaction(
                        id = row[0]?.toString() ?: "",
                        date = (row[1] as? Number)?.toLong() ?: 0L,
                        payee = row[2]?.toString() ?: "",
                        note = row[3]?.toString(),
                        createdAt = (row[4] as? Number)?.toLong() ?: 0L,
                        postings = emptyList(),
                        timeKnown = isTimeKnown(row[5]),
                    )
                }.toList()
            }
            if (txs.isEmpty()) return@useForRead emptyMap()
            val byTx = d.query(
                "select $POSTING_COLUMNS from postings" +
                    " where transaction_id in ($idList)",
                null,
            ) { rows ->
                val grouped = mutableMapOf<String, MutableList<Posting>>()
                for (row in rows) {
                    val posting = postingOf(row) ?: continue
                    grouped.getOrPut(posting.transactionId) { mutableListOf() } += posting
                }
                grouped
            }
            txs.associate { tx -> tx.id to tx.copy(postings = byTx[tx.id].orEmpty()) }
        }
    }

    /**
     * Register for an account (optionally a whole subtree via the account
     * tree): postings newest first with running balances computed by walking
     * the page oldest→newest on top of the opening sum.
     *
     * Balances are tracked per commodity: an account holding two currencies
     * (or a subtree mixing a pesos and a dollars account) has one running
     * balance each, and every entry reports the one for its own commodity.
     * A single accumulator would add dollars to pesos.
     */
    suspend fun register(
        subtreeIds: List<String>,
        limit: Int = LIST_PAGE_SIZE,
        before: LedgerCursor? = null,
        commodities: Collection<String>? = null,
    ): List<RegisterEntry> {
        if (subtreeIds.isEmpty()) return emptyList()
        val idList = quoteList(subtreeIds)
        // One instrument's register (the positions view; a security's
        // trading lines together): its running balance is already per
        // commodity, so only the rows narrow.
        val commodityFilter = if (commodities.isNullOrEmpty()) "" else " and p.commodity in (${quoteList(commodities.toList())})"
        fun params(cursor: LedgerCursor?): Map<String, Any>? = cursorParams(cursor)
        return db.useForRead { d ->
            val entries = d.query(
                "select p.id, p.transaction_id, p.account_id, p.amount_minor, p.commodity," +
                    " p.cost_minor, p.cost_commodity, t.date, t.payee, t.time_known, p.fee_minor" +
                    " from postings p join transactions t on p.transaction_id = t.id" +
                    " where p.account_id in ($idList)$commodityFilter" +
                    (if (before == null) "" else " and ($TX_CURSOR_FILTER)") +
                    " order by t.date desc, t.id desc limit $limit",
                params(before),
            ) { rows ->
                rows.filter { it.size >= 10 }.mapNotNull { row ->
                    val posting = postingOf(row, feeColumn = 10) ?: return@mapNotNull null
                    val date = (row[7] as? Number)?.toLong() ?: 0L
                    val payee = row[8]?.toString() ?: ""
                    posting to Triple(date, payee, isTimeKnown(row[9]))
                }.toList()
            }

            // The balance the page starts from: everything strictly OLDER
            // than its last row. Summing the whole account instead (what the
            // cursor-less path used to do) counted the page twice and showed
            // doubled balances on the first screen of every register.
            val oldest = entries.lastOrNull()?.let { (posting, meta) ->
                LedgerCursor(meta.first, posting.transactionId)
            }

            val opening = if (oldest == null) {
                emptyMap()
            } else {
                d.query(
                    "select p.commodity, sum(p.amount_minor) from postings p" +
                        " join transactions t on p.transaction_id = t.id" +
                        " where p.account_id in ($idList)$commodityFilter and ($TX_CURSOR_FILTER)" +
                        " group by p.commodity",
                    params(oldest),
                ) { rows ->
                    rows.mapNotNull { row ->
                        val commodity = row.getOrNull(0)?.toString() ?: return@mapNotNull null
                        val sum = (row.getOrNull(1) as? Number)?.toLong() ?: 0L
                        commodity to sum
                    }.toMap()
                }
            }

            val running = HashMap(opening)
            val balanceAfter = HashMap<String, Long>(entries.size)
            for ((posting, _) in entries.asReversed()) {
                val next = (running[posting.commodity] ?: 0L) + posting.amountMinor
                running[posting.commodity] = next
                balanceAfter[posting.id] = next
            }
            entries.map { (posting, meta) ->
                RegisterEntry(
                    posting = posting,
                    date = meta.first,
                    payee = meta.second,
                    balanceAfter = Money(balanceAfter.getValue(posting.id), posting.commodity),
                    timeKnown = meta.third,
                )
            }
        }
    }

    /**
     * What a holdings account has, per commodity: the quantity and its total
     * cost (the sum of the `@@` costs booked into it, see [Posting.weight]).
     * The broker planner's average cost comes from here. A split's postings
     * carry no cost, so they change the quantity and leave the cost alone,
     * which is what a split does.
     */
    suspend fun holdings(accountId: String): Map<String, HeldPosition> = db.useForRead { d ->
        d.query(
            "select commodity, sum(amount_minor), sum(coalesce(cost_minor, 0)), max(cost_commodity)" +
                " from postings where account_id = :account group by commodity",
            mapOf(":account" to accountId),
        ) { rows ->
            rows.mapNotNull { row ->
                val commodity = row.getOrNull(0)?.toString() ?: return@mapNotNull null
                val quantity = (row.getOrNull(1) as? Number)?.toLong() ?: 0L
                val cost = (row.getOrNull(2) as? Number)?.toLong() ?: 0L
                commodity to HeldPosition(quantity, cost, row.getOrNull(3)?.toString())
            }.toList().toMap()
        }
    }

    /**
     * Every posting into [accountIds] with its date, oldest first: the
     * purchases [Valuation.datedCosts] converts at their day's MEP rate.
     */
    suspend fun holdingMovements(accountIds: List<String>): List<HoldingMovement> {
        if (accountIds.isEmpty()) return emptyList()
        return db.useForRead { d ->
            d.query(
                "select p.account_id, t.date, p.commodity, p.amount_minor, p.cost_minor, p.cost_commodity, p.fee_minor" +
                    " from postings p join transactions t on t.id = p.transaction_id" +
                    " where p.account_id in (${quoteList(accountIds)}) order by t.date, t.id",
                null,
            ) { rows ->
                rows.mapNotNull { row ->
                    HoldingMovement(
                        accountId = row.getOrNull(0)?.toString() ?: return@mapNotNull null,
                        at = (row.getOrNull(1) as? Number)?.toLong() ?: return@mapNotNull null,
                        commodity = row.getOrNull(2)?.toString() ?: return@mapNotNull null,
                        quantityMinor = (row.getOrNull(3) as? Number)?.toLong() ?: return@mapNotNull null,
                        costMinor = (row.getOrNull(4) as? Number)?.toLong(),
                        costCommodity = row.getOrNull(5)?.toString(),
                        feeMinor = (row.getOrNull(6) as? Number)?.toLong(),
                    )
                }.toList()
            }
        }
    }

    /** Date of the oldest transaction touching any of [accountIds], or null when none does. */
    suspend fun earliestDate(accountIds: List<String>): Long? {
        if (accountIds.isEmpty()) return null
        return db.useForRead { d ->
            d.query(
                "select min(t.date) from postings p join transactions t on t.id = p.transaction_id" +
                    " where p.account_id in (${quoteList(accountIds)})",
                null,
            ) { rows -> (rows.firstOrNull()?.firstOrNull() as? Number)?.toLong() }
        }
    }

    /** Leaf-level totals per commodity, straight from postings. */
    suspend fun leafBalances(): Map<String, Map<String, Long>> = leafBalances(null, null)

    /**
     * Per-account sums of the postings whose transaction falls in the
     * inclusive [from]..[to] range (epoch ms; null leaves that end open) —
     * what an account *moved* in a period rather than its balance.
     */
    suspend fun leafBalances(from: Long?, to: Long?): Map<String, Map<String, Long>> = db.useForRead { d ->
        val where = listOfNotNull(
            if (from == null) null else "t.date >= :from",
            if (to == null) null else "t.date <= :to",
        )
        val params = buildMap<String, Any> {
            from?.let { put(":from", it) }
            to?.let { put(":to", it) }
        }
        val sql = if (where.isEmpty()) {
            "select account_id, commodity, sum(amount_minor) from postings" +
                " group by account_id, commodity"
        } else {
            "select p.account_id, p.commodity, sum(p.amount_minor)" +
                " from postings p join transactions t on p.transaction_id = t.id" +
                where.joinToString(" and ", prefix = " where ") +
                " group by p.account_id, p.commodity"
        }
        d.query(sql, params.ifEmpty { null }) { rows ->
            val result = mutableMapOf<String, MutableMap<String, Long>>()
            for (row in rows) {
                if (row.size < 3) continue
                val accountId = row[0]?.toString() ?: continue
                val commodity = row[1]?.toString() ?: continue
                val total = (row[2] as? Number)?.toLong() ?: continue
                result.getOrPut(accountId) { mutableMapOf() }[commodity] = total
            }
            result
        }
    }

    private suspend fun writeAtomically(block: Database.() -> Unit) {
        db.use { d ->
            d.execute("begin immediate")
            try {
                d.block()
                d.execute("commit")
            } catch (t: Throwable) {
                try {
                    d.execute("rollback")
                } catch (_: Throwable) {
                }
                throw t
            }
        }
    }

    private suspend fun emitChange() {
        changes.tryEmit(Unit)
    }

    /**
     * Unbound named placeholders silently bind nothing, so the optional
     * columns are composed into the statement instead of always listed.
     */
    private fun Database.insertTransaction(
        txId: String,
        date: Long,
        payee: String,
        note: String?,
        timeKnown: Boolean,
        sourceDocumentId: String?,
        accountGuessed: Boolean = false,
    ) {
        val columns = mutableListOf("id", "date", "payee", "created_at", "time_known")
        val values = mutableListOf(":id", ":date", ":payee", ":created_at", ":time_known")
        val params = mutableMapOf<String, Any>(
            ":id" to txId,
            ":date" to date,
            ":payee" to payee.trim(),
            ":created_at" to epochMillis(),
            ":time_known" to if (timeKnown) 1L else 0L,
        )
        if (!note.isNullOrBlank()) {
            columns += "note"
            values += ":note"
            params[":note"] = note.trim()
        }
        if (!sourceDocumentId.isNullOrBlank()) {
            columns += "source_document_id"
            values += ":source_document"
            params[":source_document"] = sourceDocumentId
        }
        if (accountGuessed) {
            columns += "account_guessed"
            values += ":account_guessed"
            params[":account_guessed"] = 1L
        }
        execute(
            "insert into transactions(${columns.joinToString(", ")})" +
                " values(${values.joinToString(", ")})",
            params,
        )
    }

    /**
     * Provenance rows. `insert or ignore`: re-recording the same origin for the
     * same transaction is a no-op, which keeps association idempotent.
     */
    private fun Database.setGuessed(txId: String, guessed: Boolean) {
        execute(
            "update transactions set account_guessed = :g where id = :id",
            mapOf(":g" to if (guessed) 1L else 0L, ":id" to txId),
        )
    }

    /** Repointing a leg changes the accounts in the embedded text; see [update]. */
    private fun Database.dropVector(txId: String) {
        execute(
            "update transactions set embedding = null, embedding_model = null where id = :id",
            mapOf(":id" to txId),
        )
    }

    private fun Database.insertSources(txId: String, sources: List<TransactionSource>) {
        if (sources.isEmpty()) return
        val now = epochMillis()
        for (source in sources) {
            val columns = mutableListOf("transaction_id", "kind", "ref", "created_at")
            val values = mutableListOf(":tx", ":kind", ":ref", ":created_at")
            val params = mutableMapOf<String, Any>(
                ":tx" to txId,
                ":kind" to source.kind.db,
                ":ref" to source.ref,
                ":created_at" to now,
            )
            source.eventKey?.takeIf { it.isNotBlank() }?.let {
                columns += "event_key"
                values += ":event_key"
                params[":event_key"] = it
            }
            execute(
                "insert or ignore into transaction_sources(${columns.joinToString(", ")})" +
                    " values(${values.joinToString(", ")})",
                params,
            )
        }
    }

    private fun Database.insertPostings(postings: List<Posting>) {
        for (p in postings) {
            // The cost columns are composed in only when present: an unbound
            // named placeholder binds nothing rather than null (see
            // insertTransaction), and most postings have no cost.
            val cost = p.costMinor != null && p.costCommodity != null
            val fee = cost && p.feeMinor != null
            execute(
                "insert into postings(id, transaction_id, account_id, amount_minor, commodity" +
                    (if (cost) ", cost_minor, cost_commodity" else "") +
                    (if (fee) ", fee_minor" else "") +
                    ") values(:id, :tx, :account, :amount, :commodity" +
                    (if (cost) ", :cost, :cost_commodity" else "") +
                    (if (fee) ", :fee" else "") + ")",
                buildMap {
                    put(":id", p.id)
                    put(":tx", p.transactionId)
                    put(":account", p.accountId)
                    put(":amount", p.amountMinor)
                    put(":commodity", p.commodity)
                    if (cost) {
                        put(":cost", p.costMinor!!)
                        put(":cost_commodity", p.costCommodity!!)
                    }
                    if (fee) put(":fee", p.feeMinor!!)
                },
            )
        }
    }

    private companion object {
        /** Every posting read selects these, in this order; see [postingOf]. */
        const val POSTING_COLUMNS =
            "id, transaction_id, account_id, amount_minor, commodity, cost_minor, cost_commodity, fee_minor"

        /**
         * A posting from the first seven columns of a row ([POSTING_COLUMNS]
         * order), or null when a required one is missing. A half-written
         * cost (one of the two columns null) reads as no cost.
         */
        fun postingOf(row: List<Any?>, feeColumn: Int = 7): Posting? {
            if (row.size < 7) return null
            val costMinor = (row[5] as? Number)?.toLong()
            val costCommodity = row[6]?.toString()
            val hasCost = costMinor != null && costCommodity != null
            return Posting(
                id = row[0]?.toString() ?: return null,
                transactionId = row[1]?.toString() ?: return null,
                accountId = row[2]?.toString() ?: return null,
                amountMinor = (row[3] as? Number)?.toLong() ?: return null,
                commodity = row[4]?.toString() ?: return null,
                costMinor = if (hasCost) costMinor else null,
                costCommodity = if (hasCost) costCommodity else null,
                feeMinor = if (hasCost) (row.getOrNull(feeColumn) as? Number)?.toLong() else null,
            )
        }

        const val TX_CURSOR_FILTER = "(t.date < :date or (t.date = :date and t.id < :tid))"

        /**
         * Payee, note and the name of any posted account — the same three
         * fields the row on screen shows, so a hit is always visible in the
         * result rather than hiding in data the card doesn't render.
         *
         * `like` is case-insensitive for ASCII only in SQLite, which is why
         * the caller lowercases and why "PANADERÍA" won't fold onto
         * "panadería" (the accented char is outside that rule). Matching
         * accents properly needs a normalized shadow column; it isn't worth
         * one until someone hits it.
         */
        const val TX_SEARCH_FILTER =
            "(lower(t.payee) like :q escape '\\'" +
                " or lower(coalesce(t.note, '')) like :q escape '\\'" +
                " or t.id in (select p.transaction_id from postings p" +
                " join accounts a on a.id = p.account_id" +
                " where lower(a.name) like :q escape '\\'))"

        /** Cursor params plus the search term and date range, when present. */
        fun pageParams(before: LedgerCursor?, query: String?, fromDate: Long? = null, toDate: Long? = null): Map<String, Any>? {
            val params = buildMap<String, Any> {
                cursorParams(before)?.let { putAll(it) }
                if (query != null) put(":q", "%" + likeEscape(query.lowercase()) + "%")
                if (fromDate != null) put(":fromDate", fromDate)
                if (toDate != null) put(":toDate", toDate)
            }
            return params.ifEmpty { null }
        }

        /** `%`, `_` and the escape char itself are literals in a user's query. */
        private fun likeEscape(text: String): String = buildString {
            for (c in text) {
                if (c == '%' || c == '_' || c == '\\') append('\\')
                append(c)
            }
        }

        /** Null (a row written before the column existed) means a real time. */
        fun isTimeKnown(value: Any?): Boolean = ((value as? Number)?.toLong() ?: 1L) != 0L

        fun cursorParams(before: LedgerCursor?): Map<String, Any>? =
            if (before == null) {
                null
            } else {
                mapOf(":date" to before.date, ":tid" to before.id)
            }
    }
}

/** Single-quoted SQL literal list, used for small in-clauses of row ids. */
internal fun quoteList(ids: List<String>): String =
    ids.joinToString(",") { "'" + it.replace("'", "''") + "'" }
