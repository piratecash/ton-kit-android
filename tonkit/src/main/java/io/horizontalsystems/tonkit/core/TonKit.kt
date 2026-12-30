package io.horizontalsystems.tonkit.core

import co.touchlab.kermit.Logger
import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.wallet.data.core.entity.SendRequestEntity
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.PlatformContext
import io.horizontalsystems.tonkit.api.AnonymousRateLimitInterceptor
import io.horizontalsystems.tonkit.api.ApiKeyProvider
import io.horizontalsystems.tonkit.api.IApiListener
import io.horizontalsystems.tonkit.api.IApi
import io.horizontalsystems.tonkit.api.RateLimitInterceptor
import io.horizontalsystems.tonkit.api.RetryAfterParser
import io.horizontalsystems.tonkit.api.TonApi
import io.horizontalsystems.tonkit.api.TonApiListener
import io.horizontalsystems.tonkit.models.DnsExpiringItem
import io.horizontalsystems.tonkit.models.EncryptedComment
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.EventInfo
import io.horizontalsystems.tonkit.models.Jetton
import io.horizontalsystems.tonkit.models.Network
import io.horizontalsystems.tonkit.models.NftItem
import io.horizontalsystems.tonkit.models.RawMessageBroadcastMetadata
import io.horizontalsystems.tonkit.models.RawMessageBroadcastResult
import io.horizontalsystems.tonkit.models.RecipientCommentKey
import io.horizontalsystems.tonkit.models.RescannedEvent
import io.horizontalsystems.tonkit.models.SignedRawTonTransaction
import io.horizontalsystems.tonkit.models.SignedTonMessage
import io.horizontalsystems.tonkit.models.SyncState
import io.horizontalsystems.tonkit.models.TagQuery
import io.horizontalsystems.tonkit.models.TagToken
import io.horizontalsystems.tonkit.models.TonFeeEstimate
import io.horizontalsystems.tonkit.models.TransactionDetails
import io.horizontalsystems.databasenaming.DatabaseNameResolver
import io.horizontalsystems.sqlcipher.room.DatabaseKeyMismatchException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationConflictException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationInProgressException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationRequiredException
import io.horizontalsystems.sqlcipher.room.DatabaseMigrationResult
import io.horizontalsystems.sqlcipher.room.InsufficientDatabaseMigrationSpaceException
import io.horizontalsystems.tonkit.storage.KitDatabase
import io.horizontalsystems.tonkit.storage.databaseFile
import io.horizontalsystems.tonkit.storage.resolvedKitDatabaseName
import io.horizontalsystems.tonkit.storage.requireValidDatabaseKey
import io.horizontalsystems.tonkit.storage.requireValidKitDatabase
import io.horizontalsystems.tonkit.storage.tonKitNamespace
import io.tonapi.infrastructure.ClientException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.bytestring.ByteString
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import okhttp3.logging.HttpLoggingInterceptor.Level
import org.ton.kotlin.crypto.PrivateKeyEd25519
import org.ton.kotlin.crypto.PublicKeyEd25519
import java.math.BigInteger

class TonKit internal constructor(
    private val address: Address,
    private val apiListener: IApiListener,
    private val accountManager: AccountManager,
    private val jettonManager: JettonManager,
    private val eventManager: EventManager,
    private val transactionSender: TransactionSender?,
    private val rawMessageBroadcaster: RawMessageBroadcaster,
    val network: Network,
    private val transactionSigner: TransactionSigner,
    private val api: IApi,
    private val commentPrivateKey: PrivateKeyEd25519? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val receiveAddress get() = address

    val canUseEncryptedComments get() = commentPrivateKey != null

    val syncStateFlow by accountManager::syncStateFlow
    val accountFlow by accountManager::accountFlow
    val jettonSyncStateFlow by jettonManager::syncStateFlow
    val jettonBalanceMapFlow by jettonManager::jettonBalanceMapFlow
    val eventSyncStateFlow by eventManager::syncStateFlow

    /**
     * Emits after a rescan that stored something, a failed one included; [eventFlow] stays silent about it.
     * Also emits when [sync] finished or dropped an event stored in progress.
     */
    val rescannedFlow: Flow<Unit> by eventManager::rescannedFlow

    val account get() = accountFlow.value
    val jettonBalanceMap get() = jettonBalanceMapFlow.value

    private val coroutineScope = CoroutineScope(dispatcher)
    private val listenerMutex = Mutex()
    private var eventCollector: Job? = null

    suspend fun refresh() {
        sync()
    }

    suspend fun start() = coroutineScope {
        listOf(
            async {
                sync()
            },
            async {
                startListener()
            }
        ).awaitAll()
    }

    /** Stops the listener and waits for the event handling it started, so no database access follows. */
    suspend fun stop() = listenerMutex.withLock {
        stopListener()
        // Released only once completed: a stop cancelled mid-join must leave the collector to the next stop/start.
        eventCollector?.cancelAndJoin()
        eventCollector = null
    }

    private suspend fun handleEvent(eventId: String) {
        repeat(3) {
            delay(5000)
            if (eventManager.isEventCompleted(eventId)) {
                return
            }

            sync()
        }
    }

    suspend fun events(
        tagQuery: TagQuery,
        beforeLt: Long? = null,
        limit: Int? = null,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null,
    ): List<Event> {
        return eventManager.events(tagQuery, beforeLt, limit, sinceTimestamp, untilTimestamp)
    }

    /** Stored events started by one of these messages, see [SignedTonMessage.messageHash]; nothing is requested. */
    suspend fun eventsByMessageHash(hashes: List<String>): List<Event> = eventManager.eventsByMessageHash(hashes)

    suspend fun oldestEventTimestamp(tagQuery: TagQuery): Long? {
        return eventManager.oldestEventTimestamp(tagQuery)
    }

    fun eventFlow(tagQuery: TagQuery): Flow<EventInfo> {
        return eventManager.eventFlow(tagQuery)
    }

    /**
     * Re-reads the stored part of the history from the network and replaces it page by page; nothing is deleted.
     * Events outside of that part are left to [sync]. Throws when a page fails, keeping the pages already replaced,
     * and when the network returns no events at all while some are stored.
     */
    suspend fun rescanHistory() {
        val rescan = eventManager.rescanHistory()
        // The event is no longer pending for the ordinary sync, so nothing else refreshes the balances it changed.
        if (rescan.completedStuckEvent) sync()
        rescan.error?.let { throw it }
    }

    /**
     * Re-reads one stored event from the network; null when [eventId] is not stored. Throws, keeping the stored
     * event, when it is still in progress, unknown to the network or returned with less data than stored.
     */
    suspend fun rescanEvent(eventId: String): RescannedEvent? = eventManager.rescanEvent(eventId)

    suspend fun nftItems(limit: Int = 1000): List<NftItem> = api.getAccountNftItems(address, limit)

    suspend fun nftItem(address: Address): NftItem = api.getNftItem(address)

    suspend fun dnsExpiring(period: Int): List<DnsExpiringItem> = api.getDnsExpiring(address, period)

    /** Blocking network call: run off the main thread. */
    fun resolveDomain(domain: String): FriendlyAddress? = api.resolveDomain(domain)

    suspend fun tagTokens(): List<TagToken> {
        return eventManager.tagTokens()
    }

    suspend fun estimateFee(
        recipient: FriendlyAddress,
        amount: SendAmount,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): TonFeeEstimate {
        return transactionSender?.estimateFee(recipient, amount, comment, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    suspend fun estimateFee(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): TonFeeEstimate {
        return transactionSender?.estimateFee(jettonWallet, recipient, amount, comment, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    suspend fun estimateNftTransferFee(
        nft: Address,
        recipient: FriendlyAddress,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): TonFeeEstimate {
        return transactionSender?.estimateFee(nft, recipient, comment, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    suspend fun estimateFee(request: SendRequestEntity): TonFeeEstimate {
        return transactionSender?.estimateFee(request) ?: throw WalletError.WatchOnly
    }

    suspend fun send(
        recipient: FriendlyAddress,
        amount: SendAmount,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
    ) {
        transactionSender?.send(recipient, amount, comment, encryptCommentFor) ?: throw WalletError.WatchOnly
    }

    suspend fun send(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
    ) {
        transactionSender?.send(jettonWallet, recipient, amount, comment, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    suspend fun sendNftTransfer(
        nft: Address,
        recipient: FriendlyAddress,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
    ) {
        transactionSender?.send(nft, recipient, comment, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    suspend fun send(boc: String) {
        transactionSender?.send(boc) ?: throw WalletError.WatchOnly
    }

    /** Signs without sending: pass the result to [send]. Without a [seqno] the current one is requested. */
    suspend fun signTonTransfer(
        recipient: FriendlyAddress,
        amount: SendAmount,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
        seqno: Int? = null,
    ): SignedTonMessage {
        return transactionSender?.sign(recipient, amount, comment, encryptCommentFor, seqno)
            ?: throw WalletError.WatchOnly
    }

    suspend fun signJettonTransfer(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
        seqno: Int? = null,
    ): SignedTonMessage {
        return transactionSender?.sign(jettonWallet, recipient, amount, comment, encryptCommentFor, seqno)
            ?: throw WalletError.WatchOnly
    }

    suspend fun signedTonTransaction(
        recipient: FriendlyAddress,
        amount: SendAmount,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): SignedRawTonTransaction {
        return transactionSender?.signedTonTransaction(recipient, amount, comment, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    suspend fun signedJettonTransaction(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): SignedRawTonTransaction {
        return transactionSender?.signedJettonTransaction(jettonWallet, recipient, amount, comment, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    /** Offline overload — see [TransactionSender.signedTonTransaction]. */
    suspend fun signedTonTransaction(
        recipient: FriendlyAddress,
        amount: SendAmount,
        comment: String?,
        seqno: Int,
        validUntil: Long,
        fee: BigInteger,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): SignedRawTonTransaction {
        return transactionSender
            ?.signedTonTransaction(recipient, amount, comment, seqno, validUntil, fee, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    /** Offline overload — see [TransactionSender.signedJettonTransaction]. */
    suspend fun signedJettonTransaction(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
        seqno: Int,
        validUntil: Long,
        fee: BigInteger,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): SignedRawTonTransaction {
        return transactionSender
            ?.signedJettonTransaction(jettonWallet, recipient, amount, comment, seqno, validUntil, fee, encryptCommentFor)
            ?: throw WalletError.WatchOnly
    }

    /** Throws on any failure: missing key, unsupported type, malformed or forged cipher text. */
    fun decryptComment(comment: EncryptedComment, senderAddress: Address): String {
        val key = commentPrivateKey ?: throw WalletError.CommentEncryptionUnavailable
        return CommentEncryption.decrypt(comment, key, senderAddress)
    }

    /** Transport and server errors are thrown. */
    suspend fun recipientCommentKey(recipient: FriendlyAddress): RecipientCommentKey =
        recipientCommentKey(api, Address(recipient.addrStd), commentPrivateKey)

    suspend fun getAccountSeqno(): Int =
        transactionSender?.getAccountSeqno() ?: throw WalletError.WatchOnly

    suspend fun getRawTime(): Int =
        transactionSender?.getRawTime() ?: throw WalletError.WatchOnly

    suspend fun broadcastRawTransaction(
        rawMessage: ByteArray,
        metadata: RawMessageBroadcastMetadata? = null,
    ): RawMessageBroadcastResult {
        return rawMessageBroadcaster.broadcast(rawMessage, metadata)
    }

    suspend fun transactionExistsByMessageHash(messageHash: String): Boolean {
        return rawMessageBroadcaster.transactionExists(messageHash)
    }

    suspend fun startListener() = listenerMutex.withLock {
        // A collector left by a cancelled stop may still be handling an event; never run two at once.
        eventCollector?.takeIf { it.isCancelled }?.join()
        if (eventCollector?.isActive != true) {
            eventCollector = coroutineScope.launch {
                apiListener.transactionFlow.collect {
                    handleEvent(it)
                }
            }
        }
        apiListener.start(address = address)
    }

    fun stopListener() {
        apiListener.stop()
    }

    suspend fun sync() = coroutineScope {
        val eventFinished = async { eventManager.sync() }
        syncBalances()
        if (eventFinished.await()) {
            // Balances requested in parallel, here or by another sync, may be older than the finished event.
            listOf(accountManager.syncStateFlow, jettonManager.syncStateFlow).forEach { state ->
                state.first { it !is SyncState.Syncing }
            }
            syncBalances()
        }
        rawMessageBroadcaster.retryQueued()
    }

    private suspend fun syncBalances() = coroutineScope {
        listOf(
            async { accountManager.sync() },
            async { jettonManager.sync() },
        ).awaitAll()
    }

    /** A caller sending several transactions in a row passes the [seqno] it read, so it knows which seqno each carries. */
    suspend fun sign(request: SendRequestEntity, tonWallet: TonWallet, seqno: Int? = null): String = when (tonWallet) {
        is TonWallet.FullAccess -> transactionSigner.sign(request, tonWallet, seqno)
        is TonWallet.ExternalSigner -> transactionSigner.sign(request, tonWallet, seqno)
        is TonWallet.WatchOnly -> error("Check failed.")
    }

    /** [sign] together with the hash of the signed message. */
    suspend fun signMessage(request: SendRequestEntity, tonWallet: TonWallet, seqno: Int? = null): SignedTonMessage {
        val boc = sign(request, tonWallet, seqno)
        return SignedTonMessage(boc, RawMessageUtils.decode(boc.base64()).messageHash)
    }

    suspend fun getDetails(request: SendRequestEntity, tonWallet: TonWallet): TransactionDetails = when (tonWallet) {
        is TonWallet.FullAccess -> transactionSigner.getDetails(request, tonWallet)
        is TonWallet.ExternalSigner -> transactionSigner.getDetails(request, tonWallet)
        is TonWallet.WatchOnly -> error("Check failed.")
    }

//    enum WalletVersion {
//        case v3
//        case v4
//        case v5
//    }

    sealed class SyncError : Error() {
        data object NotStarted : SyncError() {
            override val message = "Not Started"
        }
    }

    sealed class WalletError : Error() {
        data object WatchOnly : WalletError()
        data object CommentEncryptionUnavailable : WalletError()
        data object InvalidComment : WalletError()

        /** The broadcast failed and the message was not found on chain afterwards: it may still land. */
        class BroadcastUnconfirmed(
            val messageHash: String,
            override val cause: Throwable,
        ) : WalletError() {
            override val message: String get() = "Broadcast of $messageHash unconfirmed"
        }
    }

//    enum SendAmount {
//        case amount(value: BigUInt)
//        case max
//    }

    companion object {
        /** UTF-8 bytes of a comment, plain or encrypted. */
        const val MAX_COMMENT_BYTES = 960
        private const val HTTP_NOT_FOUND = 404

        private fun kitLogger(network: Network) = Logger.withTag("TonKit:${network.name}")

        internal suspend fun recipientCommentKey(
            api: IApi,
            recipient: Address,
            privateKey: PrivateKeyEd25519?,
        ): RecipientCommentKey {
            privateKey ?: return RecipientCommentKey.Unsupported
            val hexKey = try {
                api.getAccountPublicKey(recipient)
            } catch (error: ClientException) {
                return when (error.statusCode) {
                    HTTP_NOT_FOUND -> RecipientCommentKey.NotActivated
                    // A rate limit is transient: the caller retries instead of ruling the recipient out.
                    RetryAfterParser.HTTP_TOO_MANY_REQUESTS -> throw error
                    else -> RecipientCommentKey.Unsupported
                }
            }
            return try {
                val key = PublicKeyEd25519(ByteString(hexKey.hexToByteArray()))
                CommentEncryption.sharedSecret(privateKey, key)
                RecipientCommentKey.Available(key)
            } catch (error: Exception) {
                RecipientCommentKey.Unsupported
            }
        }

        internal fun buildOkHttpClient(
            logger: Logger,
            apiKeys: List<String>,
            eventListenerFactory: EventListener.Factory? = null,
        ): OkHttpClient {
            val builder = OkHttpClient.Builder()
            if (apiKeys.isNotEmpty()) {
                builder.addInterceptor(RateLimitInterceptor(ApiKeyProvider(apiKeys), logger))
            } else {
                builder.addInterceptor(AnonymousRateLimitInterceptor(logger))
            }
            val logging = HttpLoggingInterceptor()
            logging.level = Level.NONE
            // Passive per-call network observer (default null -> behavior unchanged). Covers all
            // tonapi.io REST calls (TonApi). The SSE stream (TonApiListener) is NOT observed: okhttp-sse
            // rebuilds the client with eventListener(EventListener.NONE) at connect time.
            eventListenerFactory?.let { builder.eventListenerFactory(it) }
            return builder
                .addInterceptor(logging)
                .build()
        }

        /** Pass the client to every [getInstance] of an account so its kits share one API key rotation state. */
        fun createHttpClient(
            apiKeys: List<String> = emptyList(),
            eventListenerFactory: EventListener.Factory? = null,
        ): TonHttpClient = TonHttpClient(buildOkHttpClient(Logger.withTag("TonKit"), apiKeys, eventListenerFactory))

        /**
         * Opens the wallet's database, which [migrateDatabase] must have encrypted with the same
         * [databaseKey] first, and loads the stored account and jetton balances before any network call.
         * Each kit opens its own transaction stream over [httpClient]. [databaseKey] must be exactly 32
         * bytes and [walletId] non-blank, without a path separator or a reserved migration name, otherwise
         * [IllegalArgumentException] is thrown before any I/O.
         *
         * Recovery: [DatabaseMigrationRequiredException] or [DatabaseMigrationInProgressException] mean
         * [migrateDatabase] has to run; [DatabaseKeyMismatchException] keeps the database and is only
         * recoverable through [clear] plus a new key, which loses the stored wallet data.
         */
        suspend fun getInstance(
            tonWallet: TonWallet,
            network: Network,
            context: PlatformContext,
            walletId: String,
            databaseKey: ByteArray,
            httpClient: TonHttpClient,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): TonKit {
            requireValidKitDatabase(walletId, network)
            requireValidDatabaseKey(databaseKey)
            val address = tonWallet.address(network)
            val databaseName = resolvedKitDatabaseName(walletId, network, nameResolver)

            val database = tonKitNamespace.open {
                KitDatabase.getInstance(context, databaseName, databaseKey, nameResolver)
            }
            val accountDao = database.accountDao()
            val jettonDao = database.jettonDao()
            val account = accountDao.getAccount(address)
            val jettonBalances = jettonDao.getJettonBalances()

            val logger = kitLogger(network)
            val api = TonApi(network, httpClient.okHttpClient)
            val transactionSigner = getTransactionSigner(api)

            val accountManager = AccountManager(address, api, accountDao, account, logger)
            val jettonManager = JettonManager(address, api, jettonDao, jettonBalances, logger)
            val eventManager = EventManager(address, api, database.eventDao(), logger)
            val rawMessageBroadcaster = RawMessageBroadcaster(api, database.rawMessageBroadcastDao())

            val transactionSender = when (tonWallet) {
                is TonWallet.FullAccess -> TransactionSender(api, tonWallet, network)
                is TonWallet.ExternalSigner -> TransactionSender(api, tonWallet, network)
                is TonWallet.WatchOnly -> null
            }

            val apiListener = TonApiListener(network, httpClient.okHttpClient, logger)

            return TonKit(
                address,
                apiListener,
                accountManager,
                jettonManager,
                eventManager,
                transactionSender,
                rawMessageBroadcaster,
                network,
                transactionSigner,
                api,
                (tonWallet as? TonWallet.FullAccess)?.commentPrivateKey,
            )
        }

        /**
         * Encrypts the wallet's existing plaintext database with [databaseKey] (exactly 32 bytes), keeping
         * its data, and recovers an interrupted migration. Call it before [getInstance] for this [walletId]
         * and [network], with the same key; it is idempotent and checks its arguments like [getInstance],
         * before any I/O.
         *
         * Failures:
         * - [DatabaseKeyMismatchException]: the database was encrypted with another key and is kept
         *   unchanged; only [clear] plus a new key recovers, losing the stored wallet data;
         * - [DatabaseMigrationConflictException]: another process migrates or clears it, so retry later;
         * - [InsufficientDatabaseMigrationSpaceException]: free some space and retry, the plaintext
         *   database is kept unchanged.
         */
        suspend fun migrateDatabase(
            context: PlatformContext,
            network: Network,
            walletId: String,
            databaseKey: ByteArray,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): DatabaseMigrationResult {
            requireValidKitDatabase(walletId, network)
            requireValidDatabaseKey(databaseKey)
            val file = databaseFile(context, resolvedKitDatabaseName(walletId, network, nameResolver))
            return tonKitNamespace.migrate(file, databaseKey, nameResolver)
        }

        /**
         * Deletes the database of [walletId] on [network] together with any leftovers of an interrupted
         * migration. Throws [IllegalArgumentException] for an invalid [walletId], before any I/O, and
         * [DatabaseMigrationConflictException] while another process migrates or clears it; retry later.
         * Stop the kit first.
         */
        suspend fun clear(
            context: PlatformContext,
            network: Network,
            walletId: String,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ) {
            requireValidKitDatabase(walletId, network)
            val file = databaseFile(context, resolvedKitDatabaseName(walletId, network, nameResolver))
            tonKitNamespace.clear(file, nameResolver)
        }

        fun getTonApi(network: Network, apiKeys: List<String> = emptyList()) =
            TonApi(network, buildOkHttpClient(kitLogger(network), apiKeys))

        fun getTransactionSigner(api: TonApi) = TransactionSigner(api)

        suspend fun getJetton(
            network: Network,
            address: Address,
            apiKeys: List<String> = emptyList()
        ): Jetton {
            return getTonApi(network, apiKeys).getJettonInfo(address)
        }

        fun validateAddress(address: String) {
            Address.parse(address)
        }
    }

    sealed class SendAmount {
        data class Amount(val value: BigInteger) : SendAmount()
        data object Max : SendAmount()
    }

}
