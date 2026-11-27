package ar.fausto.weil

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Account-tree state hoisted above the nav host next to the old [AccountsState]
 * style: the tree, per-node rollups and the mutations survive navigating away.
 * Journal/register paging lives in the screens themselves.
 */
@Stable
class LedgerState(
    val accounts: AccountsRepository,
    val ledger: TransactionsRepository,
    val settings: SettingsRepository,
    /** Commodities and prices for [displayTotals]; null prints raw balances. */
    private val brokers: BrokersRepository? = null,
    /** Keeps the official dollar current; null leaves the converted line to stored rates. */
    private val officialRates: OfficialRatesRepository? = null,
    /** Runs [loadLocal]'s reads as one turn of the database thread; see [DatabaseProvider.readBatch]. */
    private val db: DatabaseProvider? = null,
) {
    /**
     * What the net worth is restated in at the official rate (`USD`, `ARS`
     * or [NET_WORTH_CONVERSION_OFF]); see [NET_WORTH_CURRENCY_KEY].
     */
    var netWorthCurrency by mutableStateOf(DEFAULT_NET_WORTH_CURRENCY)
        private set

    fun chooseNetWorthCurrency(value: String) {
        netWorthCurrency = value
        scope.launch {
            runCatching { settings.set(NET_WORTH_CURRENCY_KEY, value.takeIf { it != DEFAULT_NET_WORTH_CURRENCY }) }
        }
    }

    /** How the investments tab states position values; see [INVESTMENTS_DISPLAY_KEY]. */
    var investmentsDisplay by mutableStateOf(InvestmentsDisplay.Original)
        private set

    fun chooseInvestmentsDisplay(value: InvestmentsDisplay) {
        investmentsDisplay = value
        scope.launch {
            runCatching { settings.set(INVESTMENTS_DISPLAY_KEY, value.key.takeIf { value != InvestmentsDisplay.Original }) }
        }
    }

    /**
     * Per-type default account ids as stored (not resolved): the account a
     * new transaction preselects for that type. Raw ids, because the account
     * may have been deleted on another device — [resolveDefault] validates
     * them against [tree] at the point of use.
     */
    var defaultAccounts by mutableStateOf<Map<AccountType, String>>(emptyMap())
        private set
    var tree by mutableStateOf<List<AccountNode>>(emptyList())
        private set
    /** Stored order of Home's account tiles; see [HOME_ACCOUNT_ORDER_KEY]. */
    var homeOrder by mutableStateOf<List<String>>(emptyList())
        private set

    /**
     * Root asset and income accounts in the user's Home order; Home shows the
     * first few. Assets go first by default, so an unordered Home still
     * summarizes the money the user holds; an income source («Sueldo») only
     * reaches a tile when the user drags it there.
     */
    val homeAccounts: List<AccountNode> by derivedStateOf {
        val assets = tree.filter { it.account.type == AccountType.Asset }
        val income = tree.filter { it.account.type == AccountType.Income }
        applyHomeOrder(assets + income, homeOrder)
    }
    /** Icon/color per account, subaccounts inheriting their parent's; see [accountLooks]. */
    val looks: Map<String, AccountLook> by derivedStateOf { tree.accountLooks() }

    /** Survives navigation because the state lives above the nav host. */
    var expandedIds by mutableStateOf<Set<String>>(emptySet())
        private set

    /**
     * Masks every amount on Home (hero, tiles and movements alike) behind
     * dots. Deliberately *not* persisted: it's a "someone is looking over my
     * shoulder" gesture, not a preference, and a hidden balance surviving a
     * restart would read as data that failed to load.
     */
    var amountsHidden by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    /**
     * Bound to the pull-to-refresh spinner: true only for a user-initiated
     * pull, never for the automatic first load or a silent background sync —
     * both of those already have data on screen a moment later and don't
     * need a top-of-screen animation to say so.
     */
    var pullRefreshing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** What the last database read returned; [recent] is this plus [pending]. */
    private var storedRecent by mutableStateOf<List<Transaction>>(emptyList())
    private var storedLeafTotals by mutableStateOf<Map<String, Map<String, Long>>>(emptyMap())

    /**
     * Rows written from this device that the database reads haven't returned
     * yet — see [record]. They are folded into [recent] and [leafTotals] so
     * the ledger on screen is the ledger the user just changed, without
     * waiting for the write (which queues behind whatever sync happens to be
     * holding the single database thread).
     *
     * A pending row drops out the moment a read brings it back, not when the
     * write returns: those are different instants, and dropping it on the
     * write would let the row blink out until the next read.
     */
    private var pending by mutableStateOf<List<Transaction>>(emptyList())

    /**
     * Pending ids whose insert has returned. A read that *starts* after that
     * sees the row (or its deletion), so [loadLocal] retires them from
     * [pending] — otherwise a row deleted later, or pushed out of the recent
     * page, would be resurrected (and double-counted) from memory forever.
     */
    private val written = mutableSetOf<String>()
    private val unseen: List<Transaction> by derivedStateOf {
        if (pending.isEmpty()) emptyList()
        else pending.filter { p -> storedRecent.none { it.id == p.id } }
    }

    /**
     * id → that account's own postings only, no descendants. Diffing this
     * against [totals] is how a row knows whether the number it shows is a
     * subtree rollup (someone should say so) or the account's own balance.
     */
    val leafTotals: Map<String, Map<String, Long>> by derivedStateOf {
        if (unseen.isEmpty()) return@derivedStateOf storedLeafTotals
        val merged = storedLeafTotals.mapValues { (_, v) -> v.toMutableMap() }.toMutableMap()
        for (tx in unseen) {
            for (posting in tx.postings) {
                val byCommodity = merged.getOrPut(posting.accountId) { mutableMapOf() }
                byCommodity[posting.commodity] =
                    (byCommodity[posting.commodity] ?: 0L) + posting.amountMinor
            }
        }
        merged
    }

    /**
     * id → subtree totals per commodity; the map includes leaf-only values
     * for every node, rolled up from the postings of the whole subtree.
     */
    val totals: Map<String, Map<String, Long>> by derivedStateOf {
        rollupSubtrees(tree, leafTotals)
    }

    /** Prices and commodity descriptions, reloaded with every [refresh]. */
    var valuation by mutableStateOf(Valuation())
        private set

    /**
     * [leafTotals] as money: instruments valued at their latest price into
     * their quote currency, zero lines dropped (see [Valuation.value]). What
     * every balance on screen prints; the raw per-commodity maps stay for the
     * positions view, which is the one place that wants quantities.
     */
    val displayLeafTotals: Map<String, Map<String, Long>> by derivedStateOf {
        val v = valuation
        leafTotals.mapValues { (_, byCommodity) -> v.value(byCommodity) }
    }

    /** Subtree rollups of [displayLeafTotals]; valuing is linear, so rollup-then-value is the same. */
    val displayTotals: Map<String, Map<String, Long>> by derivedStateOf {
        rollupSubtrees(tree, displayLeafTotals)
    }

    /**
     * The window Categorías sums over. Held here rather than in the screen so
     * switching tabs and back keeps the user's pick; not persisted, since
     * reopening the app on last month is the useful default.
     */
    var categoryPeriod by mutableStateOf<CategoryPeriod>(CategoryPeriod.LastMonth)
        private set

    /** Leaf sums of [categoryPeriod] as last read; null until the first read. */
    private var storedPeriodLeafTotals by mutableStateOf<Map<String, Map<String, Long>>?>(null)

    /** [categoryPeriod]'s bounds as of the last read, so pending rows are filtered by the same window. */
    private var periodBounds by mutableStateOf<Pair<Long?, Long?>>(null to null)

    /**
     * [displayTotals] restricted to [categoryPeriod]: what each account moved
     * in that window, subtree-rolled and valued. [CategoryPeriod.All] is
     * [displayTotals] itself. Empty while a period's first read is in flight:
     * falling back to all-time numbers would print them under an «Último mes»
     * label.
     */
    val periodDisplayTotals: Map<String, Map<String, Long>> by derivedStateOf {
        if (categoryPeriod == CategoryPeriod.All) return@derivedStateOf displayTotals
        val stored = storedPeriodLeafTotals ?: return@derivedStateOf emptyMap()
        val (from, to) = periodBounds
        val inWindow = unseen.filter { tx -> (from == null || tx.date >= from) && (to == null || tx.date <= to) }
        val leafs = if (inWindow.isEmpty()) {
            stored
        } else {
            val merged = stored.mapValues { (_, v) -> v.toMutableMap() }.toMutableMap()
            for (tx in inWindow) {
                for (posting in tx.postings) {
                    val byCommodity = merged.getOrPut(posting.accountId) { mutableMapOf() }
                    byCommodity[posting.commodity] = (byCommodity[posting.commodity] ?: 0L) + posting.amountMinor
                }
            }
            merged
        }
        val v = valuation
        rollupSubtrees(tree, leafs.mapValues { (_, byCommodity) -> v.value(byCommodity) })
    }

    fun chooseCategoryPeriod(period: CategoryPeriod) {
        if (period == categoryPeriod) return
        categoryPeriod = period
        storedPeriodLeafTotals = null
        scope.launch { runCatching { loadPeriod() } }
    }

    private suspend fun loadPeriod() {
        val period = categoryPeriod
        if (period == CategoryPeriod.All) return
        val bounds = period.bounds()
        val leafs = ledger.leafBalances(bounds.first, bounds.second)
        // A newer pick may have landed while this one was reading.
        if (period != categoryPeriod) return
        periodBounds = bounds
        storedPeriodLeafTotals = leafs
    }

    /**
     * Latest [RECENT_COUNT] transactions for Home's "recent" section. Lives
     * here, not in a screen-local `remember`, so it survives navigating away
     * and back: Home would otherwise dispose its composition and briefly
     * show nothing while it re-fetched.
     */
    val recent: List<Transaction> by derivedStateOf {
        if (unseen.isEmpty()) storedRecent
        else (unseen + storedRecent)
            .sortedWith(compareByDescending<Transaction> { it.date }.thenByDescending { it.id })
            .take(RECENT_COUNT)
    }

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    var loaded = false
        private set

    init {
        // Re-read the tree whenever any screen mutates the ledger, so Home
        // balances stay live across navigation.
        scope.launch {
            ledger.changes.collect { refresh() }
        }
        scope.launch {
            settings.changes.collect {
                defaultAccounts = settings.defaultAccounts()
                reloadHomeOrder()
                reloadNetWorthCurrency()
            }
        }
    }

    fun refresh(userInitiated: Boolean = false) {
        scope.launch {
            busy = true
            if (userInitiated) pullRefreshing = true
            error = null
            try {
                // Local-first: the replica already has the last known state, so
                // paint it immediately instead of waiting on a sync round trip.
                loadLocal()
                loaded = true
                // Then reconcile with the server in the background and repaint
                // if anything changed; a failed sync must not hide the local view.
                try {
                    ledger.syncNow()
                    loadLocal()
                    // After the sync, so a rate another device already
                    // fetched today is seen and not fetched again.
                    if (officialRates?.refresh() == true) {
                        brokers?.let { b -> runCatching { b.valuation() }.getOrNull()?.let { valuation = it } }
                    }
                } catch (e: Throwable) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                }
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = e.message ?: e.toString()
            } finally {
                busy = false
                pullRefreshing = false
            }
        }
    }

    private suspend fun loadLocal() {
        val settled = written.toSet()
        // Read everything first and publish it with no suspension in between:
        // each `await` is a frame, and assigning the balances before the
        // valuation painted raw instrument quantities ("BCBA:S13N6 19.230,76")
        // in the hero, unordered tiles and an empty movements list for a
        // moment on every cold start.
        val skipOrder = homeOrderWrites > 0
        val read = suspend {
            LocalRead(
                tree = accounts.tree(),
                leafs = ledger.leafBalances(),
                valuation = brokers?.let { b -> runCatching { b.valuation() }.getOrNull() },
                defaults = settings.defaultAccounts(),
                order = if (skipOrder) null else settings.homeAccountOrder(),
                rows = settings.all(),
                recent = ledger.page(limit = RECENT_COUNT),
            )
        }
        val (newTree, leafs, newValuation, newDefaults, newOrder, rows, newRecent) =
            db?.readBatch(read) ?: read()
        tree = newTree
        storedLeafTotals = leafs
        newValuation?.let { valuation = it }
        defaultAccounts = newDefaults
        if (newOrder != null && homeOrderWrites == 0) homeOrder = newOrder
        netWorthCurrency = rows[NET_WORTH_CURRENCY_KEY] ?: DEFAULT_NET_WORTH_CURRENCY
        investmentsDisplay = InvestmentsDisplay.parse(rows[INVESTMENTS_DISPLAY_KEY])
        storedRecent = newRecent
        runCatching { loadPeriod() }
        if (settled.isNotEmpty()) {
            pending = pending.filterNot { it.id in settled }
            written.removeAll(settled)
        }
    }

    /**
     * Records a transaction the way a local-first app should: the row is on
     * screen before the database is touched.
     *
     * The write itself is local and quick, but every database call shares one
     * thread (the Rust engine owns a single connection), so an insert issued
     * while a `sync()` is in flight waits for it — seconds, on a slow network,
     * with the form still open and spinning for a write that has nothing to
     * do with the network. Here the postings are resolved synchronously (so a
     * validation error is still immediate and the caller can keep the form
     * open), the row joins [pending], and the insert happens in the
     * background under the *same* id the UI is already showing.
     *
     * Throws [LedgerValidationException] for unbalanced or empty drafts.
     */
    @OptIn(ExperimentalUuidApi::class)
    fun record(
        date: Long,
        payee: String,
        note: String?,
        drafts: List<DraftPosting>,
        timeKnown: Boolean = true,
    ): String {
        val txId = Uuid.random().toString()
        val postings = resolvePostings(drafts).map { it.copy(transactionId = txId) }
        pending = pending + Transaction(
            id = txId,
            date = date,
            payee = payee,
            note = note,
            createdAt = epochMillis(),
            postings = postings,
            timeKnown = timeKnown,
        )
        scope.launch {
            error = null
            try {
                ledger.add(date, payee, note, drafts, timeKnown, id = txId)
                written += txId
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // The row never reached the database, so take it back off the
                // screen rather than leave a transaction that only exists in
                // this process.
                pending = pending.filterNot { it.id == txId }
                error = e.message ?: e.toString()
            }
        }
        return txId
    }

    fun mutate(action: suspend () -> Unit) {
        scope.launch {
            busy = true
            error = null
            try {
                action()
                tree = accounts.tree()
                storedLeafTotals = ledger.leafBalances()
                loadPeriod()
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                error = e.message ?: e.toString()
            } finally {
                busy = false
            }
        }
    }

    fun addAccount(
        name: String,
        type: AccountType,
        parentId: String?,
        icon: String? = null,
        color: String? = null,
    ) = mutate { accounts.add(name, type, parentId, icon, color) }

    fun rename(id: String, name: String) =
        mutate { accounts.rename(id, name) }

    /** Icon key from the [AccountIcons] catalog; null inherits the parent's (the type default for a root). */
    fun setIcon(id: String, icon: String?) =
        mutate { accounts.setIcon(id, icon) }

    /** Palette key from [AccountColor]; null inherits the parent's (neutral/derived for a root). */
    fun setColor(id: String, color: String?) =
        mutate { accounts.setColor(id, color) }

    /** [parentId] null moves the account to the root of its type. */
    fun reparent(id: String, parentId: String?) =
        mutate { accounts.reparent(id, parentId) }

    fun deleteAccount(id: String) =
        mutate { accounts.delete(id) }

    /**
     * Makes [id] the preselected account for its type, or clears the default
     * when it already is it (the row is a toggle).
     */
    fun toggleDefaultAccount(account: Account) = mutate {
        val current = defaultAccounts[account.type]
        settings.setDefaultAccount(account.type, account.id.takeIf { it != current })
        defaultAccounts = settings.defaultAccounts()
    }

    /** Only meaningful for Asset/Liability; see [excludedFromNetWorth]. */
    fun setInNetWorth(id: String, included: Boolean) =
        mutate { accounts.setInNetWorth(id, included) }

    /**
     * Saves the full order of Home's account tiles. Applied to the screen
     * first: the write syncs, and a drag that snaps back until the network
     * answers reads as a drag that failed.
     */
    fun saveHomeOrder(ids: List<String>) {
        homeOrder = ids
        homeOrderWrites++
        scope.launch {
            try {
                settings.setHomeAccountOrder(ids)
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            } finally {
                homeOrderWrites--
            }
            // The write is local and the sync after it is what usually fails
            // (offline), so show whatever the file actually holds rather than
            // assume the edit was lost.
            runCatching { reloadHomeOrder() }
        }
    }

    /**
     * Saves still queued behind the database thread. While any is, a read
     * would return the order from *before* the drop and snap the tiles back
     * until the write lands, so reads leave [homeOrder] alone.
     */
    private var homeOrderWrites = 0

    private suspend fun reloadHomeOrder() {
        if (homeOrderWrites > 0) return
        val stored = settings.homeAccountOrder()
        if (homeOrderWrites == 0) homeOrder = stored
    }

    private suspend fun reloadNetWorthCurrency() {
        val rows = settings.all()
        netWorthCurrency = rows[NET_WORTH_CURRENCY_KEY] ?: DEFAULT_NET_WORTH_CURRENCY
        investmentsDisplay = InvestmentsDisplay.parse(rows[INVESTMENTS_DISPLAY_KEY])
    }

    fun toggleAmountsHidden() {
        amountsHidden = !amountsHidden
    }

    fun toggleExpanded(id: String) {
        expandedIds = if (id in expandedIds) expandedIds - id else expandedIds + id
    }

    companion object {
        /** How many recent transactions Home shows. */
        const val RECENT_COUNT = 5

        /** Leaf sums merged bottom-up; children first so each node holds its subtree. */
        fun rollupSubtrees(
            tree: List<AccountNode>,
            leafTotals: Map<String, Map<String, Long>>,
        ): Map<String, Map<String, Long>> {
            val result = mutableMapOf<String, Map<String, Long>>()
            fun post(node: AccountNode): Map<String, Long> {
                val merged = mutableMapOf<String, Long>()
                for ((c, v) in leafTotals[node.account.id].orEmpty()) merged[c] = v
                for (child in node.children) {
                    for ((c, v) in post(child)) {
                        merged[c] = (merged[c] ?: 0L) + v
                    }
                }
                result[node.account.id] = merged
                return merged
            }
            tree.forEach { post(it) }
            return result
        }

        /**
         * Ids excluded from the Home net-worth sum: a node's own
         * [Account.inNetWorth] flag, or any ancestor's — excluding a parent
         * cascades to every descendant regardless of what they're
         * individually set to.
         */
        fun excludedFromNetWorth(tree: List<AccountNode>): Set<String> {
            val result = mutableSetOf<String>()
            fun walk(node: AccountNode, ancestorExcluded: Boolean) {
                val excluded = ancestorExcluded || !node.account.inNetWorth
                if (excluded) result += node.account.id
                node.children.forEach { walk(it, excluded) }
            }
            tree.forEach { walk(it, false) }
            return result
        }

        /**
         * Net worth per commodity: sums each Asset/Liability node's own
         * postings (not the subtree rollup, since an excluded child must
         * drop out even when its parent is counted), skipping any id in
         * [excludedFromNetWorth].
         */
        fun netWorth(
            tree: List<AccountNode>,
            leafTotals: Map<String, Map<String, Long>>,
        ): Map<String, Long> {
            val excluded = excludedFromNetWorth(tree)
            val acc = mutableMapOf<String, Long>()
            fun walk(node: AccountNode) {
                if (node.account.id in excluded) return
                if (node.account.type == AccountType.Asset || node.account.type == AccountType.Liability) {
                    for ((c, v) in leafTotals[node.account.id].orEmpty()) {
                        acc[c] = (acc[c] ?: 0L) + v
                    }
                }
                node.children.forEach { walk(it) }
            }
            tree.forEach { walk(it) }
            return acc
        }
    }
}

/**
 * "US$ 1.234,56 · $ -500,00"; empty map renders "$ 0,00". Signed, because a
 * bare total line is never colored by its caller.
 */
fun formatTotals(totals: Map<String, Long>): String =
    if (totals.isEmpty()) {
        formatMoney(0L, Money.DEFAULT_COMMODITY)
    } else {
        totals.entries.sortedByDescending { it.value }
            .joinToString(" · ") { (c, v) -> formatMoney(v, c, signed = true) }
    }

/** Everything [LedgerState.loadLocal] reads, gathered before any of it is published. */
private data class LocalRead(
    val tree: List<AccountNode>,
    val leafs: Map<String, Map<String, Long>>,
    val valuation: Valuation?,
    val defaults: Map<AccountType, String>,
    val order: List<String>?,
    val rows: Map<String, String>,
    val recent: List<Transaction>,
)
