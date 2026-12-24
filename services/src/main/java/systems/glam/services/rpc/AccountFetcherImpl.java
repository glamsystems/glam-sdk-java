package systems.glam.services.rpc;

import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.core.encoding.ByteUtil;
import software.sava.rpc.json.http.client.SolanaRpcClient;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.services.solana.remote.call.RpcCaller;
import systems.glam.services.LoopHeartbeat;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;

final class AccountFetcherImpl implements AccountFetcher {

  private static final System.Logger logger = System.getLogger(AccountFetcher.class.getName());
  /// An idle reactive fetcher re-arms its poll delay as the heartbeat period; below this
  /// floor the delay is a batching hint (reactive fetchers accept zero), not a pacing
  /// interval, and re-arming it would spin the idle park.
  static final long IDLE_TICK_FLOOR_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

  private final Duration pollDelay;
  private final long pollDelayNanos;
  /// Package-private so a test can pin the floor the public constructor applies.
  final long idleTickNanos;
  private final boolean reactive;
  private final RpcCaller rpcCaller;
  private final Set<PublicKey> alwaysFetch;
  private final LinkedHashSet<PublicKey> batch;
  /// Package-private so tests can assert the lock is released; a leaked lock
  /// blocks every other caller and no result assertion can see it.
  final ReentrantLock lock;
  private final Condition newBatch;
  private final Set<AccountConsumer> pendingUniqueConsumers;
  private final ConcurrentLinkedDeque<AccountBatch> queue;
  private final ConcurrentLinkedDeque<AccountBatch> currentBatch;
  private final Set<AccountConsumer> alwaysCall;
  private final LoopHeartbeat heartbeat;

  /// Null while no cycle is in flight: a request put into `currentBatch` then would wait for an
  /// unrelated one to start the next cycle. An empty set would still admit a request whose
  /// caller has cleared its collection.
  private volatile Set<PublicKey> currentBatchKeys;
  private volatile StampedSlot recentSlot;

  AccountFetcherImpl(final Duration fetchDelay,
                     final boolean reactive,
                     final RpcCaller rpcCaller,
                     final Set<PublicKey> alwaysFetch,
                     final LoopHeartbeat heartbeat) {
    this(
        fetchDelay, reactive, rpcCaller, alwaysFetch,
        Math.max(fetchDelay.toNanos(), IDLE_TICK_FLOOR_NANOS),
        heartbeat
    );
  }

  // package-private for tests: the reactive idle window is otherwise the fetch delay floored
  // at IDLE_TICK_FLOOR_NANOS, and a test of the idle heartbeat should not wait out real windows
  AccountFetcherImpl(final Duration fetchDelay,
                     final boolean reactive,
                     final RpcCaller rpcCaller,
                     final Set<PublicKey> alwaysFetch,
                     final long idleTickNanos,
                     final LoopHeartbeat heartbeat) {
    // The polling path sleeps for this delay between passes; below a
    // millisecond that sleep rounds to nothing and the loop spins a core.
    // Reactive fetchers wait on a condition instead, so any delay works there.
    if (!reactive && fetchDelay.toMillis() < 1) {
      throw new IllegalArgumentException(
          "A polling account fetcher needs a fetch delay of at least one millisecond, not " + fetchDelay
      );
    }
    this.pollDelay = fetchDelay;
    this.pollDelayNanos = fetchDelay.toNanos();
    this.idleTickNanos = idleTickNanos;
    this.reactive = reactive;
    this.rpcCaller = rpcCaller;
    this.alwaysFetch = Set.copyOf(alwaysFetch);
    this.batch = new LinkedHashSet<>((int) Math.ceil((SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS << 1) / (double) 0.75f));
    this.batch.addAll(alwaysFetch);
    this.lock = new ReentrantLock();
    this.newBatch = lock.newCondition();
    this.pendingUniqueConsumers = ConcurrentHashMap.newKeySet(128);
    this.queue = new ConcurrentLinkedDeque<>();
    this.currentBatch = new ConcurrentLinkedDeque<>();
    this.alwaysCall = ConcurrentHashMap.newKeySet(32);
    this.heartbeat = heartbeat;
  }

  @Override
  public StampedSlot recentSlot() {
    return recentSlot;
  }

  /// Synchronous test oracle for the failure-reset invariant. A stale in-flight
  /// entry otherwise remains invisible until a later callback is delivered twice.
  int currentBatchSize() {
    return currentBatch.size();
  }

  @Override
  public void listenToAll(final AccountConsumer accountConsumer) {
    this.alwaysCall.add(accountConsumer);
  }

  @Override
  public void stopListening(final AccountConsumer accountConsumer) {
    this.alwaysCall.remove(accountConsumer);
  }

  private void lockedQueue(final boolean priority, final AccountBatch accountBatch) {
    if (currentBatchKeys != null && currentBatchKeys.containsAll(accountBatch.keys())) {
      currentBatch.addLast(accountBatch);
    } else {
      if (priority) {
        queue.addFirst(accountBatch);
      } else {
        queue.addLast(accountBatch);
      }
      if (reactive) {
        newBatch.signal();
      }
    }
  }

  private void queueUnique(final boolean priority,
                           final Collection<PublicKey> accounts,
                           final AccountConsumer callback) {
    if (validBatch(accounts)) {
      lock.lock();
      try {
        if (pendingUniqueConsumers.add(callback)) {
          lockedQueue(priority, new UniqueAccountBatchRecord(accounts, callback));
        }
      } finally {
        lock.unlock();
      }
    }
  }

  private void queue(final boolean priority, final AccountBatch accountBatch) {
    lock.lock();
    try {
      lockedQueue(priority, accountBatch);
    } finally {
      lock.unlock();
    }
  }

  private static boolean validBatch(final Collection<PublicKey> accounts) {
    final int numAccounts = accounts.size();
    if (numAccounts == 0) {
      return false;
    } else if (numAccounts > SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS) {
      throw new IllegalStateException("Unable to fetch more than " + SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS + " accounts in a single request.");
    } else {
      accounts.forEach(Objects::requireNonNull);
      return true;
    }
  }

  private void queue(final boolean priority, final Collection<PublicKey> accounts, final AccountConsumer callback) {
    if (validBatch(accounts)) {
      final var accountBatch = new AccountBatchRecord(accounts, callback);
      queue(priority, accountBatch);
    }
  }

  private void queueBatchable(final boolean priority, final List<PublicKey> accounts, final AccountConsumer callback) {
    final int numAccounts = accounts.size();
    if (numAccounts > SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS) {
      for (int from = 0, to = SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ; ) {
        final var batch = accounts.subList(from, to);
        queue(priority, batch, callback);
        if (to >= numAccounts) {
          return;
        }
        from = to;
        to = Math.min(to + SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS, numAccounts);
      }
    } else {
      queue(priority, accounts, callback);
    }
  }

  @Override
  public void priorityQueueBatchable(final List<PublicKey> accounts, final AccountConsumer callback) {
    queueBatchable(true, accounts, callback);
  }

  @Override
  public void queueBatchable(final List<PublicKey> accounts, final AccountConsumer callback) {
    queueBatchable(false, accounts, callback);
  }

  @Override
  public void priorityQueue(final Collection<PublicKey> accounts, final AccountConsumer callback) {
    queue(true, accounts, callback);
  }

  @Override
  public void priorityQueueUnique(final Collection<PublicKey> accounts, final AccountConsumer callback) {
    queueUnique(true, accounts, callback);
  }

  @Override
  public void queue(final Collection<PublicKey> accounts, final AccountConsumer callback) {
    queue(false, accounts, callback);
  }

  @Override
  public void queueUnique(final Collection<PublicKey> accounts, final AccountConsumer callback) {
    queueUnique(false, accounts, callback);
  }

  private static final CompletableFuture<AccountResult> EMPTY = CompletableFuture.completedFuture(new AccountResult(List.of(), Map.of()));

  private CompletableFuture<AccountResult> queue(final boolean priority, final Collection<PublicKey> accounts) {
    if (validBatch(accounts)) {
      final var future = new CompletableFuture<AccountResult>();
      final var accountBatch = new CompletableAccountBatch(accounts, future);
      queue(priority, accountBatch);
      return future;
    } else {
      return EMPTY;
    }
  }

  @Override
  public CompletableFuture<AccountResult> priorityQueue(final Collection<PublicKey> accounts) {
    return queue(true, accounts);
  }

  @Override
  public CompletableFuture<AccountResult> queue(final Collection<PublicKey> accounts) {
    return queue(false, accounts);
  }

  private List<PublicKey> createBatchKeys(final int size) {
    final var batchKeys = new PublicKey[size];
    final var iterator = batch.iterator();
    for (int i = 0; i < size; ++i) {
      batchKeys[i] = iterator.next();
    }
    this.currentBatchKeys = Set.of(batchKeys);
    return Arrays.asList(batchKeys);
  }

  private void removeTrailing(final int count) {
    for (int i = count; i > 0; --i) {
      batch.removeLast();
    }
  }

  /// Package-private so finite batch assembly and reset invariants can be tested
  /// synchronously, without using the deliberately long-running polling loop.
  void clearBatch() {
    removeTrailing(batch.size() - alwaysFetch.size());
  }

  List<PublicKey> createBatch() {
    lock.lock();
    try {
      int size = batch.size();
      AccountBatch accountBatch;
      final var iterator = queue.iterator();
      for (int numCallbacks = 0, nextSize; ; ) {
        accountBatch = iterator.next();
        final var keys = accountBatch.keys();
        batch.addAll(keys);
        nextSize = batch.size();
        if (nextSize > SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS) {
          if (numCallbacks == 0) {
            final int numAccounts = keys.size();
            if (numAccounts > SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS) {
              // Should never happen because an exception is thrown on any attempt to add a batch that exceeds this limit.
              logger.log(WARNING, "Ignoring batch because it exceeds the RPC limit of " + SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
              iterator.remove();
              if (accountBatch instanceof UniqueAccountBatchRecord(_, final AccountConsumer accountConsumer)) {
                // Dropping the batch must also release the unique-pending claim, or every
                // later queueUnique for this consumer is a silent no-op and the consumer
                // never hears from the fetcher again.
                pendingUniqueConsumers.remove(accountConsumer);
              }
              try {
                accountBatch.mutableKeysExceededMaxSize();
              } catch (final RuntimeException ex) {
                logger.log(ERROR, "Account consumer failed handling an oversized batch; continuing to poll.", ex);
              }
              clearBatch();
              if (iterator.hasNext()) {
                continue;
              }
              // the dropped batch was the only queued work: fall back to the
              // always-fetch base instead of running the iterator dry
              break;
            } else {
              // This batch and the full always-fetch set cannot share one
              // request. Serve the batch's own keys and top up with as many
              // always-fetch keys as fit -- without rebasing the shared batch
              // set, whose always-fetch prefix the cycle-end clearBatch trims by.
              // insertion order is irrelevant here: the request list and
              // currentBatchKeys both come from one toArray snapshot
              final var batchKeys = HashSet.<PublicKey>newHashSet(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
              batchKeys.addAll(keys);
              int spaceAvailable = SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS - batchKeys.size();
              for (final var alwaysFetchIterator = alwaysFetch.iterator(); spaceAvailable > 0; ) {
                if (batchKeys.add(alwaysFetchIterator.next())) {
                  --spaceAvailable;
                }
              }
              // the batch is being served this cycle: hand it to the dispatch
              // loop, or its future never completes and it is refetched forever
              iterator.remove();
              currentBatch.addLast(accountBatch);
              // batchKeys never escapes or changes after this point, so no
              // immutable snapshot is needed -- unlike createBatchKeys, whose
              // array is drawn from the constantly-mutated shared batch set
              this.currentBatchKeys = batchKeys;
              return Arrays.asList(batchKeys.toArray(new PublicKey[SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS]));
            }
          }
          if (iterator.hasNext()) {
            removeTrailing(nextSize - size);
          } else {
            break;
          }
        } else {
          size = nextSize;
          iterator.remove();
          currentBatch.addLast(accountBatch);
          ++numCallbacks;
          if (!iterator.hasNext()) {
            break;
          } else if (size == SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS) {
            do { // Check for 100% overlap with the existing batch.
              accountBatch = iterator.next();
              if (batch.containsAll(accountBatch.keys())) {
                iterator.remove();
                currentBatch.addLast(accountBatch);
              }
            } while (iterator.hasNext());
            break;
          }
        }
      }
      return createBatchKeys(size);
    } finally {
      lock.unlock();
    }
  }

  /// A cycle is one batch assembled, fetched and dispatched (or failed over to its owners),
  /// followed by this delay; the heartbeat ticks inside the delay so that a fetcher stuck in
  /// the RPC call or a consumer callback never reaches it. Polling: one tick per sleep, which
  /// is once per cycle while work flows and once per `pollDelay` while the queue is empty.
  /// Reactive: one tick once the minimum delay has elapsed, then, while nothing is queued,
  /// one more each time an `idleTickNanos` park lapses with the queue still empty -- so an
  /// idle reactive fetcher is visibly alive at the cost of one timed wake-up per window,
  /// and a wake-up that finds work is not an idle window and does not tick.
  private void delay(final Duration pollDelay, final long pollDelayNanos) throws InterruptedException {
    if (reactive) {
      // Break out on the first batch received after the minimum delay has been met.
      lock.lock();
      try {
        for (long remainingAwaitNanos = pollDelayNanos; ; ) {
          remainingAwaitNanos = newBatch.awaitNanos(remainingAwaitNanos);
          if (remainingAwaitNanos <= 0) {
            break;
          }
        }
        heartbeat.tick();
        while (queue.isEmpty()) {
          newBatch.awaitNanos(idleTickNanos);
          // lockedQueue adds before it signals, so a wake-up that still finds the queue
          // empty is a lapsed idle window (or a spurious wake-up), not work arriving.
          if (queue.isEmpty()) {
            heartbeat.tick();
          }
        }
      } finally {
        lock.unlock();
      }
    } else {
      do { // Amortize (pollDelay / 2) after an initial batch is added.
        Thread.sleep(pollDelay);
        heartbeat.tick();
      } while (queue.isEmpty());
    }
  }

  @Override
  public void run() {
    try {
      if (queue.isEmpty()) {
        delay(pollDelay, pollDelayNanos);
      }
      for (; ; ) {
        try {
          final var keys = createBatch();

          final long requestedAt = System.currentTimeMillis();
          // no keys: every batch of this cycle was emptied by its owner after it was queued
          final var accounts = keys.isEmpty() ? List.<AccountInfo<byte[]>>of() : rpcCaller.courteousGet(
              rpcClient -> rpcClient.getAccounts(keys),
              "rpcClient#getAccountsBatch"
          );
          final long receivedAt = System.currentTimeMillis();

          final var accountsMap = toMap(keys, accounts);
          final var clockSysVar = accountsMap.get(SolanaAccounts.MAIN_NET.clockSysVar());
          if (clockSysVar == null) {
            for (final var accountInfo : accounts) {
              if (accountInfo != null) {
                final var context = accountInfo.context();
                if (context != null) {
                  final long slot = context.slot();
                  if (slot != 0) {
                    final long estimatedSlotTime = requestedAt + ((receivedAt - requestedAt) / 2);
                    this.recentSlot = new StampedSlot(slot, Instant.ofEpochMilli(estimatedSlotTime));
                  }
                }
              }
            }
          } else {
            final long epochSeconds = ByteUtil.getInt64LE(clockSysVar.data(), 32);
            this.recentSlot = new StampedSlot(clockSysVar.context().slot(), Instant.ofEpochSecond(epochSeconds));
          }

          for (final var accountConsumer : alwaysCall) {
            dispatch(accountConsumer, accounts, accountsMap);
          }

          for (; ; ) {
            final var accountBatch = currentBatch.pollFirst();
            if (accountBatch == null) {
              lock.lock();
              try {
                if (currentBatch.isEmpty()) { // Reset Batch
                  this.currentBatchKeys = null;
                  break;
                }
              } finally {
                lock.unlock();
              }
            } else if (accountBatch instanceof UniqueAccountBatchRecord(_, final AccountConsumer accountConsumer)) {
              pendingUniqueConsumers.remove(accountConsumer);
              dispatch(accountConsumer, accounts, accountsMap);
            } else {
              dispatch(accountBatch, accounts, accountsMap);
            }
          }

          clearBatch();
        } catch (final RuntimeException ex) {
          // This catch used to sit outside the loop: the first unexpected throw ended
          // fetching for every service sharing this fetcher, and -- worse -- every
          // future queued afterward parked its caller silently and forever. Fail this
          // cycle's batches over to their owners and keep polling.
          failCurrentBatches(ex);
          if (causedByInterrupt(ex)) {
            // A shutdown interrupt surfacing through the blocking fetch must stop the
            // loop like the direct InterruptedException below does, not be logged away.
            Thread.currentThread().interrupt();
            return;
          }
          logger.log(ERROR, "Unexpected error fetching accounts; continuing to poll.", ex);
        }

        delay(pollDelay, pollDelayNanos);
      }
    } catch (final InterruptedException e) {
      // exit
    }
  }

  static boolean causedByInterrupt(final RuntimeException ex) {
    return causedByInterrupt(
        ex,
        Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>())
    );
  }

  private static boolean causedByInterrupt(final Throwable cause,
                                           final Set<Throwable> seen) {
    if (cause == null || !seen.add(cause)) {
      return false;
    }
    return cause instanceof InterruptedException || causedByInterrupt(cause.getCause(), seen);
  }

  /// Drains the in-flight batches after a failed cycle so no caller is left waiting on
  /// a future this thread will never complete: a completable batch fails exceptionally
  /// -- its caller has an error channel -- while callback batches, which have none, are
  /// re-queued for the next cycle rather than silently dropped (a unique consumer keeps
  /// its pending claim: it is still pending). The failure was the cycle's, never a
  /// batch's -- per-batch dispatch is guarded -- so a re-queued batch cannot re-poison.
  void failCurrentBatches(final RuntimeException cause) {
    final List<AccountBatch> failedBatches;
    lock.lock();
    try {
      failedBatches = List.copyOf(currentBatch);
      currentBatch.clear();
      this.currentBatchKeys = null;
      clearBatch();
    } finally {
      lock.unlock();
    }

    final var requeue = new ArrayList<AccountBatch>();
    for (final var accountBatch : failedBatches) {
      if (accountBatch instanceof CompletableAccountBatch(_, final CompletableFuture<AccountResult> future)) {
        future.completeExceptionally(cause);
      } else {
        requeue.add(accountBatch);
      }
    }
    // After the reset, so a re-queued batch cannot land back in the drained
    // currentBatch through the containsAll fast path.
    for (final var accountBatch : requeue) {
      queue(false, accountBatch);
    }
  }


  /// Consumer callbacks run on the polling thread inside run()'s try, so an
  /// unguarded throw would exit the loop and silently stop account fetching
  /// for every service sharing this fetcher. A consumer's failure is its own:
  /// log it and keep polling.
  private static void dispatch(final AccountConsumer accountConsumer,
                               final List<AccountInfo<byte[]>> accounts,
                               final Map<PublicKey, AccountInfo<byte[]>> accountsMap) {
    try {
      accountConsumer.accept(accounts, accountsMap);
    } catch (final RuntimeException ex) {
      logger.log(ERROR, "Account consumer failed; continuing to poll.", ex);
    }
  }

  private static Map<PublicKey, AccountInfo<byte[]>> toMap(final List<PublicKey> keys,
                                                           final List<AccountInfo<byte[]>> accounts) {
    final var accountsMap = HashMap.<PublicKey, AccountInfo<byte[]>>newHashMap(accounts.size());
    int i = 0;
    for (final var accountInfo : accounts) {
      if (accountInfo != null) {
        accountsMap.put(accountInfo.pubKey(), accountInfo);
      } else {
        accountsMap.put(keys.get(i), AccountFetcher.NULL_ACCOUNT_INFO);
      }
      ++i;
    }
    return Collections.unmodifiableMap(accountsMap);
  }

  private interface AccountBatch extends AccountConsumer {

    Collection<PublicKey> keys();
  }

  private record UniqueAccountBatchRecord(Collection<PublicKey> keys,
                                          AccountConsumer accountConsumer) implements AccountBatch {

    @Override
    public void accept(final List<AccountInfo<byte[]>> accounts, final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
      accountConsumer.accept(accounts, accountMap);
    }

    @Override
    public void mutableKeysExceededMaxSize() {
      accountConsumer.mutableKeysExceededMaxSize();
    }
  }

  private record AccountBatchRecord(Collection<PublicKey> keys,
                                    AccountConsumer accountConsumer) implements AccountBatch {

    @Override
    public void accept(final List<AccountInfo<byte[]>> accounts, final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
      accountConsumer.accept(accounts, accountMap);
    }

    @Override
    public void mutableKeysExceededMaxSize() {
      accountConsumer.mutableKeysExceededMaxSize();
    }
  }

  private record CompletableAccountBatch(Collection<PublicKey> keys,
                                         CompletableFuture<AccountResult> future) implements AccountBatch {

    @Override
    public void accept(final List<AccountInfo<byte[]>> accounts, final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
      final var result = new AccountResult(accounts, accountMap);
      future.complete(result);
    }

    @Override
    public void mutableKeysExceededMaxSize() {
      future.completeExceptionally(new IllegalStateException("Mutable Keys Exceeded Max Size"));
    }
  }
}
