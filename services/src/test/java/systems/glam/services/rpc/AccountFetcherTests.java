package systems.glam.services.rpc;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.core.encoding.ByteUtil;
import software.sava.rpc.json.http.client.SolanaRpcClient;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.rpc.json.http.response.Context;
import software.sava.services.core.NanoClock;
import software.sava.services.core.remote.call.Backoff;
import software.sava.services.core.remote.load_balance.BalancedItem;
import software.sava.services.core.remote.load_balance.LoadBalancer;
import software.sava.services.core.request_capacity.CapacityConfig;
import software.sava.services.core.request_capacity.CapacityState;
import software.sava.services.core.request_capacity.trackers.RootErrorTracker;
import software.sava.services.solana.remote.call.CallWeights;
import software.sava.services.solana.remote.call.RpcCaller;
import systems.glam.services.LoopHeartbeat;
import systems.glam.services.tests.LogCapture;
import systems.glam.services.tests.RecordingHeartbeat;
import systems.glam.services.tests.Workers;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.*;

/// Drives AccountFetcherImpl.run() deterministically on the test thread: a
/// Proxy-backed SolanaRpcClient serves canned batches (no request leaves the
/// JVM), the fetch delay sits at its one millisecond floor, and the fake
/// interrupts the thread on its final batch so run() exits through its
/// InterruptedException path -- the pending interrupt makes that sleep throw
/// immediately rather than wait. The `direct*` tests assemble batches through
/// createBatch() without running the loop at all. What only a second thread can
/// show -- the heartbeat's idle ticks, a reactive park and the signal that ends it,
/// a poller idling between cycles, the reactive minimum delay -- runs the loop on a
/// worker observed through ticks, latches, the lock and the worker's thread state:
/// every wait there is bounded by [Workers#FIXTURE_DEADLINE_MILLIS], inside the
/// mutation watchdog's budget, and every worker is interrupted and joined on the
/// way out.
final class AccountFetcherTests {

  /// An idle window that cannot lapse inside any fixture deadline: with it, the only
  /// way out of a reactive park is the queue signal (or a tick's interrupt), so a lost
  /// signal or a missing tick fails the join instead of being masked by the next window.
  private static final long NEVER_LAPSES_NANOS = TimeUnit.HOURS.toNanos(1);

  /// The idle polling passes the quiet-poller test counts before it checks that none
  /// of them fetched: a free-running loop fetches (or fails) on the first pass after
  /// its sleep, so a few passes show it, and counting them leaves nothing to wait out.
  private static final int QUIET_POLLING_PASSES = 3;

  private static final class TestClock implements NanoClock {

    private long nanos = 2_718_281_828L;

    @Override
    public long nanoTime() {
      return nanos;
    }

    @Override
    public void sleep(final long millis) {
      nanos += millis * 1_000_000L;
    }
  }

  private static final class NoopTracker extends RootErrorTracker<SolanaRpcClient, byte[]> {

    NoopTracker(final CapacityState capacityState) {
      super(capacityState);
    }

    @Override
    protected boolean isServerError(final SolanaRpcClient response) {
      return false;
    }

    @Override
    protected boolean isRequestError(final SolanaRpcClient response) {
      return false;
    }

    @Override
    protected boolean isRateLimited(final SolanaRpcClient response) {
      return false;
    }

    @Override
    protected boolean updateGroupedErrorResponseCount(final long now,
                                                      final SolanaRpcClient response,
                                                      final byte[] body) {
      return false;
    }

    @Override
    protected void logResponse(final SolanaRpcClient response, final byte[] body) {
    }
  }

  /// Records each getAccounts key list, serves accounts from a fixed universe,
  /// and interrupts the running thread on batch number `interruptOnCall`.
  private static final class RecordingRpc {

    final List<List<PublicKey>> calls = new ArrayList<>();
    final Map<PublicKey, AccountInfo<byte[]>> universe = new HashMap<>();
    int interruptOnCall = 1;
    long respondDelayMillis;
    boolean returnNull;
    /// Answers the first N calls with a null body — a poisoned cycle — then recovers.
    int returnNullForFirstCalls;
    RuntimeException accountsReadFailure;
    int accountsReadFailureForFirstCalls;

    SolanaRpcClient client() {
      return (SolanaRpcClient) Proxy.newProxyInstance(
          SolanaRpcClient.class.getClassLoader(),
          new Class<?>[]{SolanaRpcClient.class},
          (proxy, method, args) -> {
            if (method.getName().equals("getAccounts")) {
              @SuppressWarnings("unchecked") final var keys = (List<PublicKey>) args[0];
              calls.add(List.copyOf(keys));
              if (keys.isEmpty()) { // as sava-rpc's client does
                throw new IllegalArgumentException("keys must not be empty");
              }
              if (respondDelayMillis > 0) {
                Thread.sleep(respondDelayMillis);
              }
              if (returnNull || calls.size() <= returnNullForFirstCalls) {
                return java.util.concurrent.CompletableFuture.completedFuture(null);
              }
              if (accountsReadFailure != null && calls.size() <= accountsReadFailureForFirstCalls) {
                final var failure = accountsReadFailure;
                return java.util.concurrent.CompletableFuture.completedFuture(new AbstractList<AccountInfo<byte[]>>() {
                  @Override
                  public AccountInfo<byte[]> get(final int index) {
                    throw failure;
                  }

                  @Override
                  public int size() {
                    throw failure;
                  }
                });
              }
              if (calls.size() >= interruptOnCall) {
                Thread.currentThread().interrupt();
              }
              final var accounts = new ArrayList<AccountInfo<byte[]>>(keys.size());
              for (final var key : keys) {
                accounts.add(universe.get(key));
              }
              return java.util.concurrent.CompletableFuture.completedFuture(accounts);
            }
            throw new UnsupportedOperationException(method.getName());
          }
      );
    }
  }

  private final ExecutorService executor = Executors.newSingleThreadExecutor();

  /// More records than any test's loop logs.
  private static final int LOG_BUDGET = 16;

  /// Fails a loop that logs past the budget, on the thread that logs. Two mutants leave the
  /// loop spinning through nothing else a test could count: a drain that takes the empty
  /// poll's null for a batch logs its consumer failure on every pass, and a loop that lost
  /// its delay logs a failed cycle on every pass. Neither ticks, sleeps or fetches, so
  /// neither reads an interrupt, and the throw is the one thing that ends it. The count is
  /// each thread's own: a loop that an earlier test left running spends its own budget here
  /// and not the one of the test that now runs.
  private final Handler logBudget = new Handler() {

    private final ThreadLocal<int[]> records = ThreadLocal.withInitial(() -> new int[1]);

    @Override
    public void publish(final LogRecord record) {
      final int count = ++records.get()[0];
      if (count > LOG_BUDGET) {
        throw new AssertionError("the fetcher is failing without an end: log record " + count);
      }
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }
  };

  /// Held here for the test's lifetime: the log manager keeps a logger only weakly, and one
  /// collected before the fetcher's class asks for it would come back without the handler.
  private final Logger fetcherLogger = Logger.getLogger(AccountFetcher.class.getName());

  @BeforeEach
  void boundTheLog() {
    fetcherLogger.addHandler(logBudget);
  }

  @AfterEach
  void tearDown() {
    fetcherLogger.removeHandler(logBudget);
    executor.shutdownNow();
    // clear the flag a test may have left set so later tests are unaffected
    Thread.interrupted();
  }

  private RpcCaller createCaller(final RecordingRpc rpc) {
    final var resetDuration = Duration.ofSeconds(1);
    final var config = new CapacityConfig(
        0, 1_000, resetDuration, 8, resetDuration, resetDuration, resetDuration, resetDuration);
    final var monitor = config.createMonitor("test", NoopTracker::new, new TestClock());
    final var item = BalancedItem.createItem(rpc.client(), monitor, Backoff.single(MILLISECONDS, 0));
    return new RpcCaller(executor, LoadBalancer.createBalancer(item), CallWeights.createDefault());
  }

  private static PublicKey key(final int id) {
    final byte[] bytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    bytes[0] = (byte) (id >> 8);
    bytes[1] = (byte) id;
    return PublicKey.createPubKey(bytes);
  }

  private static AccountInfo<byte[]> account(final PublicKey pubKey, final long slot, final byte[] data) {
    return new AccountInfo<>(
        pubKey, new Context(slot, null), false, 0, SolanaAccounts.MAIN_NET.systemProgram(),
        BigInteger.ZERO, 0, data
    );
  }

  private static class RecordingConsumer implements AccountConsumer {

    final List<Map<PublicKey, AccountInfo<byte[]>>> received = new ArrayList<>();
    boolean exceeded;

    @Override
    public void accept(final List<AccountInfo<byte[]>> accounts, final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
      received.add(accountMap);
    }

    @Override
    public void mutableKeysExceededMaxSize() {
      exceeded = true;
    }
  }

  /// More ticks than any run on the test thread takes.
  private static final int TICK_BUDGET = 16;

  /// The heartbeat of a fetcher whose loop runs on the test thread, where the fake's
  /// interrupt is the only end of run(). A mutant takes that end away when it leaves the
  /// queue empty or fails every cycle ahead of its fetch: the loop then polls on, and no
  /// one is left to stop it. Each polling pass ticks, so the tick past the budget fails
  /// the run where it stands -- and a pass that lost its sleep with it, which no interrupt
  /// would reach. A polling loop on a worker takes it too where its tick count is fixed:
  /// there the throw ends a thread that a bounded join could only leave spinning.
  private static LoopHeartbeat withinTickBudget(final LoopHeartbeat heartbeat) {
    final var ticks = new AtomicInteger();
    return () -> {
      final int tick = ticks.incrementAndGet();
      if (tick > TICK_BUDGET) {
        throw new AssertionError("the fetcher is polling without an end: tick " + tick);
      }
      heartbeat.tick();
    };
  }

  /// Runs the loop on the test thread and interrupts it at the fixture deadline, failing the
  /// test if it came to that. For a run whose next batch is queued from a tick: a mutant that
  /// drops the tick leaves the loop sleeping on an empty queue, which no tick budget counts
  /// and whose sleep reads the interrupt. The loop stays on this thread so that one no
  /// interrupt reaches still ends with the mutation watchdog, not in a thread left spinning.
  private static void runWithinTheFixtureDeadline(final AccountFetcher fetcher) throws InterruptedException {
    final var testThread = Thread.currentThread();
    final var ended = new CountDownLatch(1);
    final var overdue = new AtomicBoolean();
    final var deadline = new Thread(() -> {
      try {
        if (!ended.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS)) {
          overdue.set(true);
          testThread.interrupt();
        }
      } catch (final InterruptedException e) {
        // nothing interrupts this thread
      }
    }, "account-fetcher-deadline"
    );
    deadline.start();
    try {
      fetcher.run();
    } finally {
      ended.countDown();
      deadline.join();
    }
    assertFalse(overdue.get(), "the loop was still running at the fixture deadline");
  }

  /// For a test that never runs the loop: nothing there needs a tick budget, so its fetcher
  /// comes from the default factory, which no other test hands a set of always-fetch keys.
  private AccountFetcherImpl createDirectFetcher(final RecordingRpc rpc, final Set<PublicKey> alwaysFetch) {
    return (AccountFetcherImpl) AccountFetcher.createFetcher(Duration.ofMillis(1), false, createCaller(rpc), alwaysFetch);
  }

  private AccountFetcher createFetcher(final RecordingRpc rpc, final Set<PublicKey> alwaysFetch) {
    // one millisecond is the floor a polling fetcher accepts; the fake
    // interrupts the thread on its last batch, so the sleep throws at once
    // rather than actually waiting
    return createFetcher(rpc, alwaysFetch, withinTickBudget(LoopHeartbeat.NONE));
  }

  private AccountFetcher createFetcher(final RecordingRpc rpc,
                                       final Set<PublicKey> alwaysFetch,
                                       final LoopHeartbeat heartbeat) {
    return AccountFetcher.createFetcher(Duration.ofMillis(1), false, createCaller(rpc), alwaysFetch, heartbeat);
  }

  @Test
  void aPollingCycleTicksOnceAfterItsSleep() {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = 2;
    final var heartbeat = new RecordingHeartbeat();
    final var fetcher = createFetcher(rpc, Set.of(), withinTickBudget(heartbeat));
    // a full batch and a one-key batch cannot share one request: two cycles,
    // and the fake's interrupt on the second makes its trailing sleep throw
    // before any tick could land there
    final var full = new ArrayList<PublicKey>(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    for (int i = 1; i <= SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      full.add(key(i));
    }
    final var first = new RecordingConsumer();
    final var second = new RecordingConsumer();
    fetcher.queue(full, first);
    fetcher.queue(List.of(key(1_000)), second);

    fetcher.run();

    assertEquals(2, rpc.calls.size());
    assertEquals(1, first.received.size());
    assertEquals(1, second.received.size());
    // exactly one completed cycle sat between the two fetches
    assertEquals(1, heartbeat.ticks());
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
  }

  @Test
  void aFailedCycleContainedByTheLoopStillTicks() {
    final var rpc = new RecordingRpc();
    rpc.returnNullForFirstCalls = 1; // cycle one: a null RPC body poisons the dispatch
    rpc.interruptOnCall = 2;
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    final var heartbeat = new RecordingHeartbeat();
    final var fetcher = createFetcher(rpc, Set.of(), withinTickBudget(heartbeat));
    final var consumer = new RecordingConsumer();
    fetcher.queue(List.of(present), consumer);

    try (final var log = LogCapture.attach(AccountFetcher.class.getName())) {
      fetcher.run();
      log.assertLogged("Unexpected error fetching accounts; continuing to poll.");
    }

    // the callback batch was re-queued and served by the second cycle
    assertEquals(2, rpc.calls.size());
    assertEquals(1, consumer.received.size());
    assertArrayEquals(new byte[]{1}, consumer.received.getFirst().get(present).data());
    // the failed cycle completed through its catch: it ticked like any other
    assertEquals(1, heartbeat.ticks());
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
  }

  @Test
  void anIdlePollingFetcherTicksOncePerDelay() throws InterruptedException {
    final var rpc = new RecordingRpc();
    // the third idle tick interrupts the loop, whose next sleep then throws
    final var heartbeat = new RecordingHeartbeat(3);
    // a polling fetcher's cadence is its fetch delay -- what a supervisor sizes its
    // threshold from -- so the reactive idle window must play no part: hand it one
    // that never lapses and the ticks still have to arrive once per millisecond sleep
    final var fetcher = new AccountFetcherImpl(
        Duration.ofMillis(1), false, createCaller(rpc), Set.of(),
        NEVER_LAPSES_NANOS,
        withinTickBudget(heartbeat)
    );

    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "idle-account-fetcher");
    worker.start();
    try {
      assertExitsWithin(worker, "an idle polling fetcher must keep ticking on its delay and honour the interrupt");
      assertRanCleanly(run);
    } finally {
      stop(fetcher, rpc, worker);
    }

    assertEquals(3, heartbeat.ticks());
    assertTrue(rpc.calls.isEmpty(), "nothing was queued, so nothing may have been fetched");
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
  }

  @Test
  void aReactiveFetcherTicksAfterItsMinimumDelayThenParksForWork() throws InterruptedException {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = Integer.MAX_VALUE;
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    // the tick lands after the minimum delay and before the park: interrupting
    // there makes the park throw, so the loop exits without a second batch. The
    // park's window never lapses, so no idle tick can stand in for the cycle's own
    final var heartbeat = new RecordingHeartbeat(1);
    final var fetcher = createReactiveFetcher(rpc, NEVER_LAPSES_NANOS, heartbeat);
    final var consumer = new RecordingConsumer();
    fetcher.queue(List.of(present), consumer);

    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "reactive-account-fetcher");
    worker.start();
    try {
      assertExitsWithin(worker, "the cycle's tick must land before the reactive fetcher parks");
      assertRanCleanly(run);
    } finally {
      stop(fetcher, rpc, worker);
    }

    assertEquals(1, rpc.calls.size());
    assertEquals(1, consumer.received.size());
    assertEquals(1, heartbeat.ticks());
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
  }

  /// The idle-window seam: a reactive fetcher with a zero minimum delay and the given
  /// idle window -- one millisecond so the idle tests wait out windows rather than the
  /// production floor, or [#NEVER_LAPSES_NANOS] so nothing but the signal ends a park.
  private AccountFetcherImpl createReactiveFetcher(final RecordingRpc rpc,
                                                   final long idleTickNanos,
                                                   final LoopHeartbeat heartbeat) {
    return createReactiveFetcher(rpc, Set.of(), idleTickNanos, heartbeat);
  }

  private AccountFetcherImpl createReactiveFetcher(final RecordingRpc rpc,
                                                   final Set<PublicKey> alwaysFetch,
                                                   final long idleTickNanos,
                                                   final LoopHeartbeat heartbeat) {
    return new AccountFetcherImpl(
        Duration.ZERO, true, createCaller(rpc), alwaysFetch,
        idleTickNanos,
        heartbeat
    );
  }

  @Test
  void theIdleWindowIsTheFetchDelayFlooredAtTheProductionFloor() {
    final var rpc = new RecordingRpc();
    // a reactive fetcher accepts a zero delay as its batching hint; re-arming
    // that as the idle window would spin the park, so the floor wins
    final var hinted = (AccountFetcherImpl) AccountFetcher.createFetcher(
        Duration.ZERO, true, createCaller(rpc), Set.of(), LoopHeartbeat.NONE
    );
    assertEquals(AccountFetcherImpl.IDLE_TICK_FLOOR_NANOS, hinted.idleTickNanos);
    assertEquals(MILLISECONDS.toNanos(100), hinted.idleTickNanos);
    // a pacing delay above it is the idle cadence as configured
    final var paced = (AccountFetcherImpl) AccountFetcher.createFetcher(
        Duration.ofMillis(250), true, createCaller(rpc), Set.of(), LoopHeartbeat.NONE
    );
    assertEquals(MILLISECONDS.toNanos(250), paced.idleTickNanos);
  }

  @Test
  void anIdleReactiveFetcherTicksOncePerLapsedWindow() throws InterruptedException {
    final var rpc = new RecordingRpc();
    // one tick ends the (empty) minimum delay, then the park re-arms its window
    // and ticks each time it lapses with nothing queued; the third tick interrupts
    // the loop, whose next park throws instead of waiting
    final var heartbeat = new RecordingHeartbeat(3);
    final var fetcher = createReactiveFetcher(rpc, MILLISECONDS.toNanos(1), heartbeat);

    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "idle-reactive-account-fetcher");
    worker.start();
    try {
      assertExitsWithin(worker, "an idle reactive fetcher must keep ticking on its window and honour the interrupt");
      assertRanCleanly(run);
    } finally {
      stop(fetcher, rpc, worker);
    }

    assertEquals(3, heartbeat.ticks());
    assertTrue(rpc.calls.isEmpty(), "nothing was queued, so nothing may have been fetched");
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void workArrivingWhileAReactiveFetcherIsParkedTicksOnlyForItsCycle() throws InterruptedException {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = 1;
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    final var ticks = new AtomicInteger();
    final var ticksWithoutTheLock = new AtomicInteger();
    final var parked = new CountDownLatch(1);
    final var ticking = new AtomicReference<AccountFetcherImpl>();
    // every tick is taken under the fetcher's lock, so once one lands the runner
    // holds the lock until it re-arms its window and parks: the lock is the seam,
    // and the heartbeat reads it at each tick
    final var fetcher = createReactiveFetcher(rpc, MILLISECONDS.toNanos(1), () -> {
          if (!ticking.get().lock.isHeldByCurrentThread()) {
            ticksWithoutTheLock.incrementAndGet();
          }
          ticks.incrementAndGet();
          parked.countDown();
        }
    );
    ticking.set(fetcher);
    final var consumer = new RecordingConsumer();

    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "reactive-account-fetcher");
    worker.start();
    try {
      assertTrue(parked.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the reactive fetcher never ticked");
      final int idleTicks;
      assertTrue(fetcher.lock.tryLock(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the ticking runner never released the lock");
      try {
        // holding the lock the runner is inside its timed park, so this count is
        // stable and the batch lands before that park's own emptiness check
        idleTicks = ticks.get();
        fetcher.queue(List.of(present), consumer);
      } finally {
        fetcher.lock.unlock();
      }
      assertExitsWithin(worker, "the queued batch must wake the runner, which then exits on the fake's interrupt");
      assertRanCleanly(run);

      // the wake-up that found work is not an idle window, and the fake's interrupt
      // makes the next cycle's minimum delay throw before it can tick: no new ticks
      assertEquals(1, rpc.calls.size());
      assertEquals(1, consumer.received.size());
      assertEquals(0, ticksWithoutTheLock.get(), "a reactive fetcher ticks under the lock its producers queue through");
      assertEquals(idleTicks, ticks.get());
      assertFalse(fetcher.lock.isLocked());
    } finally {
      stop(fetcher, rpc, worker);
    }
  }

  @Test
  void pollingFetchersRejectADelayThatWouldNotSleep() {
    final var rpc = new RecordingRpc();
    // a polling fetcher sleeps between passes, so a sub-millisecond delay
    // would round to a spin
    for (final var tooSmall : new Duration[]{Duration.ZERO, Duration.ofNanos(999_999)}) {
      final var caller = createCaller(rpc);
      final var ex = assertThrows(
          IllegalArgumentException.class,
          () -> AccountFetcher.createFetcher(tooSmall, false, caller, Set.of())
      );
      assertTrue(ex.getMessage().contains("at least one millisecond"), ex.getMessage());
    }
    // exactly the floor is accepted
    assertNotNull(AccountFetcher.createFetcher(Duration.ofMillis(1), false, createCaller(rpc), Set.of()));
    // reactive fetchers wait on a condition instead of sleeping, so any delay
    // remains legal there
    assertNotNull(AccountFetcher.createFetcher(Duration.ZERO, true, createCaller(rpc), Set.of()));
  }

  @Test
  void deliversFetchedAndNullAccountsAndReadsTheClockSysVar() {
    final var rpc = new RecordingRpc();
    final var clockKey = SolanaAccounts.MAIN_NET.clockSysVar();
    final byte[] clockData = new byte[40];
    ByteUtil.putInt64LE(clockData, 32, 1_650_000_000L);
    rpc.universe.put(clockKey, account(clockKey, 4_242L, clockData));
    final var present = key(1);
    rpc.universe.put(present, account(present, 4_242L, new byte[]{5}));
    final var absent = key(2);

    final var fetcher = createFetcher(rpc, Set.of(clockKey));
    final var consumer = new RecordingConsumer();
    fetcher.queue(List.of(present, absent), consumer);
    fetcher.run();

    assertEquals(1, rpc.calls.size());
    // queueing and the run loop both hand the lock back
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
    // the batch carries the always-fetch keys alongside the queued ones
    assertTrue(rpc.calls.getFirst().containsAll(List.of(clockKey, present, absent)));

    assertEquals(1, consumer.received.size());
    final var accountMap = consumer.received.getFirst();
    assertArrayEquals(new byte[]{5}, accountMap.get(present).data());
    // a missing account maps to the NULL sentinel, not to an absent entry
    assertSame(AccountFetcher.NULL_ACCOUNT_INFO, accountMap.get(absent));
    assertTrue(AccountFetcher.isNull(accountMap.get(absent)));
    assertFalse(AccountFetcher.isNull(accountMap.get(present)));

    // slot and wall-clock time come from the clock sysvar when present
    final var recentSlot = fetcher.recentSlot();
    assertEquals(4_242L, recentSlot.slot());
    assertEquals(Instant.ofEpochSecond(1_650_000_000L), recentSlot.timestamp());
  }

  @Test
  void recentSlotFallsBackToAccountContexts() {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    rpc.universe.put(present, account(present, 7_777L, new byte[]{1}));

    final var fetcher = createFetcher(rpc, Set.of());
    final var consumer = new RecordingConsumer();
    fetcher.queue(List.of(present), consumer);
    final var before = Instant.now();
    fetcher.run();
    final var after = Instant.now();

    final var recentSlot = fetcher.recentSlot();
    assertEquals(7_777L, recentSlot.slot());
    assertFalse(recentSlot.timestamp().isBefore(before.minusMillis(1)));
    assertFalse(recentSlot.timestamp().isAfter(after.plusMillis(1)));
  }

  @Test
  void batchableRequestsChunkAtTheRpcLimit() {
    final var rpc = new RecordingRpc();
    final int total = 250;
    final var keys = new ArrayList<PublicKey>(total);
    for (int i = 0; i < total; ++i) {
      final var accountKey = key(i + 10);
      keys.add(accountKey);
      rpc.universe.put(accountKey, account(accountKey, 1L, new byte[]{1}));
    }
    rpc.interruptOnCall = 3;

    final var fetcher = createFetcher(rpc, Set.of());
    final var consumer = new RecordingConsumer();
    fetcher.queueBatchable(keys, consumer);
    fetcher.run();

    assertEquals(3, rpc.calls.size());
    for (final var call : rpc.calls) {
      assertTrue(call.size() <= SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS, "call size " + call.size());
    }
    final var fetched = rpc.calls.stream().flatMap(List::stream).distinct().toList();
    assertEquals(total, fetched.size());
    // one callback per chunk
    assertEquals(3, consumer.received.size());
  }

  @Test
  void priorityBatchesJumpTheQueue() {
    final var rpc = new RecordingRpc();
    final var slowKeys = new ArrayList<PublicKey>(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      slowKeys.add(key(1000 + i));
    }
    final var urgent = key(1);
    rpc.universe.put(urgent, account(urgent, 1L, new byte[]{1}));
    rpc.interruptOnCall = 2;

    final var fetcher = createFetcher(rpc, Set.of());
    final var slowConsumer = new RecordingConsumer();
    final var urgentConsumer = new RecordingConsumer();
    fetcher.queue(slowKeys, slowConsumer);
    fetcher.priorityQueue(List.of(urgent), urgentConsumer);
    fetcher.run();

    assertEquals(2, rpc.calls.size());
    assertTrue(rpc.calls.getFirst().contains(urgent), "priority batch must be fetched first");
    assertFalse(rpc.calls.getFirst().containsAll(slowKeys));
  }

  @Test
  void emptyBatchCompletesImmediatelyWithoutFetching() {
    final var rpc = new RecordingRpc();
    final var fetcher = createFetcher(rpc, Set.of());

    final var future = fetcher.queue(List.of());
    assertTrue(future.isDone());
    final var result = future.join();
    assertEquals(List.of(), result.accounts());
    assertEquals(Map.of(), result.accountMap());
    assertEquals(0, rpc.calls.size());
  }

  @Test
  void oversizedBatchesAreRejected() {
    final var rpc = new RecordingRpc();
    final var fetcher = createFetcher(rpc, Set.of());
    final var tooMany = new ArrayList<PublicKey>();
    for (int i = 0; i <= SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      tooMany.add(key(i + 1));
    }
    final var consumer = new RecordingConsumer();
    assertThrows(IllegalStateException.class, () -> fetcher.queue(tooMany, consumer));
    // batchable overloads are the escape hatch and must not throw
    assertDoesNotThrow(() -> fetcher.queueBatchable(tooMany, consumer));
  }

  /// An oversized drop must release the unique-pending claim: without the release the
  /// consumer's every later queueUnique is a silent no-op and it never hears from the
  /// fetcher again. The drop is only reachable through a caller-mutated collection
  /// growing past the limit between queueing and batch assembly, which is exactly what
  /// this test stages.
  @Test
  void anOversizedDropReleasesTheUniquePendingClaim() {
    final var rpc = new RecordingRpc();
    final var first = key(1);
    rpc.universe.put(first, account(first, 1L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of());
    final var consumer = new RecordingConsumer();

    final var mutableKeys = new ArrayList<PublicKey>();
    mutableKeys.add(first);
    fetcher.queueUnique(mutableKeys, consumer);
    for (int i = 2; i <= SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS + 1; ++i) {
      mutableKeys.add(key(i));
    }
    // the drop alone asks for nothing, and only a request ends the loop
    fetcher.queue(List.of(first), new RecordingConsumer());
    fetcher.run();
    assertTrue(consumer.exceeded, "the dropped batch must be reported to its consumer");
    assertEquals(0, consumer.received.size());

    Thread.interrupted();
    // the claim is released: the same consumer's next unique queue is served, where the
    // leak left this a silent no-op and the run below spinning on an empty queue
    fetcher.queueUnique(List.of(first), consumer);
    fetcher.run();
    assertEquals(1, consumer.received.size(),
        "a consumer whose batch was dropped must be heard again, not ignored forever"
    );
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
  }

  /// A cycle that fails must fail its in-flight futures over to their owners and keep
  /// polling: the catch used to sit outside the loop, so the first unexpected throw
  /// ended fetching for every service sharing this fetcher — and every future queued
  /// afterward parked its caller silently and forever. Driven on the calling thread like
  /// its siblings: the recovery future is queued from the first heartbeat tick, which the
  /// loop reaches after the failed cycle has been failed over and reset and right before
  /// it checks its queue, and the fake's interrupt on the second call ends the loop, so
  /// nothing here waits on time.
  @Test
  void aFailedCycleFailsItsFuturesOverAndKeepsPolling() throws Exception {
    final var rpc = new RecordingRpc();
    rpc.returnNullForFirstCalls = 1; // cycle one: a null RPC body poisons the dispatch
    rpc.interruptOnCall = 2;
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    final var fetcherRef = new java.util.concurrent.atomic.AtomicReference<AccountFetcher>();
    final var recovered = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<AccountResult>>();
    final var fetcher = createFetcher(rpc, Set.of(), withinTickBudget(() -> {
          if (recovered.get() == null) {
            recovered.set(fetcherRef.get().priorityQueue(List.of(present)));
          }
        })
    );
    fetcherRef.set(fetcher);

    final var poisoned = fetcher.priorityQueue(List.of(present));
    try (final var log = LogCapture.attach(AccountFetcher.class.getName())) {
      runWithinTheFixtureDeadline(fetcher);
      log.assertLogged("Unexpected error fetching accounts; continuing to poll.");
    }

    assertEquals(2, rpc.calls.size());
    assertTrue(poisoned.isCompletedExceptionally(), "the failed cycle must fail its future over, not leave the caller parked");
    final var failure = assertThrows(ExecutionException.class, poisoned::get);
    assertInstanceOf(NullPointerException.class, failure.getCause());
    // the loop survived: the future queued after the failure completed normally
    assertNotNull(recovered.get(), "the recovery future was never queued");
    assertTrue(recovered.get().isDone());
    assertArrayEquals(new byte[]{1}, recovered.get().get().accountMap().get(present).data());
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
  }

  @Test
  void futureBatchesCompleteWithTheResult() {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{9}));

    final var fetcher = createFetcher(rpc, Set.of());
    final var future = fetcher.priorityQueue(List.of(present));
    assertFalse(future.isDone());
    fetcher.run();

    // read without waiting: a batch the loop dropped would park this thread in join()
    assertTrue(future.isDone(), "the loop ended without completing the batch's future");
    final var result = future.join();
    assertArrayEquals(new byte[]{9}, result.accountMap().get(present).data());
    assertEquals(1, result.accounts().size());
  }

  @Test
  void uniqueConsumersAreNotDoubleQueued() {
    final var rpc = new RecordingRpc();
    final var first = key(1);
    final var second = key(2);
    rpc.universe.put(first, account(first, 1L, new byte[]{1}));

    final var fetcher = createFetcher(rpc, Set.of());
    final var consumer = new RecordingConsumer();
    fetcher.queueUnique(List.of(first), consumer);
    // same consumer still pending: this request is dropped
    fetcher.priorityQueueUnique(List.of(second), consumer);
    fetcher.run();

    assertEquals(1, rpc.calls.size());
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
    assertTrue(rpc.calls.getFirst().contains(first));
    assertFalse(rpc.calls.getFirst().contains(second));
    assertEquals(1, consumer.received.size());
  }

  @Test
  void listenToAllReceivesEveryBatchUntilStopped() {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));

    final var fetcher = createFetcher(rpc, Set.of());
    final var listener = new RecordingConsumer();
    fetcher.listenToAll(listener);
    fetcher.queue(List.of(present), new RecordingConsumer());
    fetcher.run();
    assertEquals(1, listener.received.size());

    Thread.interrupted();
    fetcher.stopListening(listener);
    fetcher.queue(List.of(present), new RecordingConsumer());
    fetcher.run();
    assertEquals(1, listener.received.size());
  }

  @Test
  void anEmptyBatchIsNeverDelivered() {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of());
    final var never = new RecordingConsumer();
    final var real = new RecordingConsumer();
    // empty collections are dropped at the door, for every queueing flavour
    fetcher.queue(List.of(), never);
    fetcher.priorityQueue(List.of(), never);
    fetcher.queueUnique(List.of(), never);
    fetcher.priorityQueueUnique(List.of(), never);
    fetcher.queue(List.of(present), real);
    fetcher.run();
    assertEquals(0, never.received.size());
    assertEquals(1, real.received.size());
  }

  @Test
  void smallBatchableListsAreQueuedWhole() {
    final var rpc = new RecordingRpc();
    final var a = key(1);
    final var b = key(2);
    rpc.universe.put(a, account(a, 1L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of());
    final var consumer = new RecordingConsumer();
    fetcher.queueBatchable(List.of(a, b), consumer);
    fetcher.run();
    assertEquals(1, rpc.calls.size());
    assertEquals(1, consumer.received.size());
  }

  @Test
  void aFreshPriorityUniqueConsumerIsServed() {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of());
    final var consumer = new RecordingConsumer();
    fetcher.priorityQueueUnique(List.of(present), consumer);
    fetcher.run();
    assertEquals(1, consumer.received.size());
  }

  @Test
  void recentSlotSkipsNullAccountsNullContextsAndZeroSlots() {
    final var rpc = new RecordingRpc();
    final var zeroSlot = key(1);
    final var nullContext = key(2);
    final var absent = key(3);
    final var real = key(4);
    rpc.universe.put(zeroSlot, account(zeroSlot, 0L, new byte[]{1}));
    rpc.universe.put(nullContext, new AccountInfo<>(
            nullContext, null, false, 0, SolanaAccounts.MAIN_NET.systemProgram(),
            BigInteger.ZERO, 0, new byte[]{1}
        )
    );
    rpc.universe.put(real, account(real, 7_777L, new byte[]{1}));

    final var fetcher = createFetcher(rpc, Set.of());
    final var consumer = new RecordingConsumer();
    // the real slot comes first; every later account must be skipped, not
    // allowed to overwrite it with zero or blow up on a null
    fetcher.queue(List.of(real, zeroSlot, nullContext, absent), consumer);
    fetcher.run();
    assertEquals(1, consumer.received.size());
    assertEquals(7_777L, fetcher.recentSlot().slot());
  }

  @Test
  void aCallbackMayQueueIntoTheBatchInFlight() {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of());

    // a consumer re-queueing keys the in-flight batch already covers is served
    // from that same batch — one RPC call, both consumers, the same result map
    final var second = new RecordingConsumer();
    final var first = new RecordingConsumer() {
      @Override
      public void accept(final List<AccountInfo<byte[]>> accounts,
                         final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
        super.accept(accounts, accountMap);
        if (received.size() == 1) {
          fetcher.queue(List.of(present), second);
        }
      }
    };
    fetcher.queue(List.of(present), first);
    fetcher.run();
    assertEquals(1, rpc.calls.size());
    assertEquals(1, first.received.size());
    assertEquals(1, second.received.size());
    assertSame(first.received.getFirst(), second.received.getFirst());
  }

  /// The drain finds the in-flight batch empty, then takes the lock to close the cycle. The
  /// test holds the lock across that gap and queues inside it.
  @Test
  void aRequestThatJoinsAtTheEndOfTheDrainIsServedByThatCycle() throws InterruptedException {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = Integer.MAX_VALUE;
    final var present = key(1);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    final var always = key(90);
    rpc.universe.put(always, account(always, 1L, new byte[]{2}));
    // the tick after the first cycle ends the loop
    final var fetcher = (AccountFetcherImpl) createFetcher(rpc, Set.of(always), new RecordingHeartbeat(1));

    final var dispatched = new CountDownLatch(1);
    final var lockHeld = new CountDownLatch(1);
    final var first = new RecordingConsumer() {
      @Override
      public void accept(final List<AccountInfo<byte[]>> accounts,
                         final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
        super.accept(accounts, accountMap);
        dispatched.countDown();
        try {
          // dispatch swallows a RuntimeException; an Error reaches the test through run()
          assertTrue(lockHeld.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the test never took the lock");
        } catch (final InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    };
    final var late = new RecordingConsumer();
    final var lateAlways = new RecordingConsumer();
    fetcher.queue(List.of(present), first);

    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "account-fetcher");
    worker.start();
    try {
      assertTrue(dispatched.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the first consumer was never served");
      assertTrue(fetcher.lock.tryLock(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the running loop kept the fetcher's lock");
      try {
        lockHeld.countDown();
        awaitWithin("the drain to close the cycle", () -> fetcher.lock.hasQueuedThread(worker));
        fetcher.queue(List.of(present), late);
        fetcher.queue(List.of(always), lateAlways);
        assertEquals(2, fetcher.currentBatchSize(), "the requests did not join the batch in flight");
      } finally {
        fetcher.lock.unlock();
      }
      assertExitsWithin(worker, "the loop must close the cycle and end on its tick's interrupt");
      assertRanCleanly(run);
    } finally {
      stop(fetcher, rpc, worker);
    }

    assertEquals(1, first.received.size());
    assertEquals(1, late.received.size(), "the late request was left behind");
    assertSame(first.received.getFirst(), late.received.getFirst());
    assertEquals(1, lateAlways.received.size(), "the late request for the always-fetched account was left behind");
    assertSame(first.received.getFirst(), lateAlways.received.getFirst());
    assertEquals(0, fetcher.currentBatchSize());
    assertEquals(1, rpc.calls.size());
    assertFalse(fetcher.lock.isLocked());
  }

  /// Every way to ask the fetcher for accounts.
  private enum Request {
    QUEUE,
    PRIORITY_QUEUE,
    QUEUE_BATCHABLE,
    PRIORITY_QUEUE_BATCHABLE,
    QUEUE_UNIQUE,
    PRIORITY_QUEUE_UNIQUE,
    QUEUE_FUTURE,
    PRIORITY_QUEUE_FUTURE;

    /// Makes the request and answers a view of the account maps it has received so far.
    Supplier<List<Map<PublicKey, AccountInfo<byte[]>>>> submit(final AccountFetcher fetcher, final PublicKey key) {
      final var keys = List.of(key);
      final var consumer = new RecordingConsumer();
      switch (this) {
        case QUEUE -> fetcher.queue(keys, consumer);
        case PRIORITY_QUEUE -> fetcher.priorityQueue(keys, consumer);
        case QUEUE_BATCHABLE -> fetcher.queueBatchable(keys, consumer);
        case PRIORITY_QUEUE_BATCHABLE -> fetcher.priorityQueueBatchable(keys, consumer);
        case QUEUE_UNIQUE -> fetcher.queueUnique(keys, consumer);
        case PRIORITY_QUEUE_UNIQUE -> fetcher.priorityQueueUnique(keys, consumer);
        case QUEUE_FUTURE -> {
          return received(fetcher.queue(keys));
        }
        case PRIORITY_QUEUE_FUTURE -> {
          return received(fetcher.priorityQueue(keys));
        }
      }
      return () -> consumer.received;
    }

    private static Supplier<List<Map<PublicKey, AccountInfo<byte[]>>>> received(final CompletableFuture<AccountResult> future) {
      return () -> future.isDone() ? List.of(future.join().accountMap()) : List.of();
    }
  }

  /// A polling or a reactive fetcher whose loop runs on the test thread: both tick once a
  /// millisecond while idle, so either one left without work fails on its tick budget.
  private AccountFetcherImpl createFetcher(final boolean reactive,
                                           final RecordingRpc rpc,
                                           final Set<PublicKey> alwaysFetch,
                                           final LoopHeartbeat heartbeat) {
    return reactive
        ? createReactiveFetcher(rpc, alwaysFetch, MILLISECONDS.toNanos(1), withinTickBudget(heartbeat))
        : (AccountFetcherImpl) createFetcher(rpc, alwaysFetch, withinTickBudget(heartbeat));
  }

  @Test
  void aRequestForAnAlwaysFetchedAccountStartsACycle() {
    final var always = key(90);
    for (final boolean reactive : new boolean[]{false, true}) {
      for (final var request : Request.values()) {
        final var fixture = request + (reactive ? " reactive" : " polling");
        final var rpc = new RecordingRpc();
        rpc.universe.put(always, account(always, 1L, new byte[]{9}));
        final var fetcher = createFetcher(reactive, rpc, Set.of(always), LoopHeartbeat.NONE);

        final var received = request.submit(fetcher, always);
        fetcher.run();

        assertEquals(List.of(List.of(always)), rpc.calls, fixture);
        assertEquals(1, received.get().size(), fixture);
        assertArrayEquals(new byte[]{9}, received.get().getFirst().get(always).data(), fixture);
        assertEquals(0, fetcher.currentBatchSize(), fixture);
        assertFalse(fetcher.lock.isLocked(), fixture);
      }
    }
  }

  /// The request is made from the tick that follows the first cycle.
  @Test
  void aRequestForAnAlwaysFetchedAccountBetweenCyclesStartsTheNextOne() throws InterruptedException {
    final var always = key(90);
    final var first = key(1);
    for (final boolean reactive : new boolean[]{false, true}) {
      for (final var request : Request.values()) {
        final var fixture = request + (reactive ? " reactive" : " polling");
        final var rpc = new RecordingRpc();
        rpc.interruptOnCall = 2;
        rpc.universe.put(always, account(always, 1L, new byte[]{9}));
        rpc.universe.put(first, account(first, 1L, new byte[]{1}));
        final var fetcherRef = new AtomicReference<AccountFetcher>();
        final var received = new AtomicReference<Supplier<List<Map<PublicKey, AccountInfo<byte[]>>>>>();
        final var fetcher = createFetcher(reactive, rpc, Set.of(always), () -> {
              if (received.get() == null) {
                received.set(request.submit(fetcherRef.get(), always));
              }
            }
        );
        fetcherRef.set(fetcher);
        final var firstConsumer = new RecordingConsumer();
        fetcher.queue(List.of(first), firstConsumer);

        runWithinTheFixtureDeadline(fetcher);

        assertEquals(2, rpc.calls.size(), fixture);
        assertEquals(Set.of(always, first), Set.copyOf(rpc.calls.getFirst()), fixture);
        assertEquals(List.of(always), rpc.calls.get(1), fixture);
        assertEquals(1, firstConsumer.received.size(), fixture);
        assertEquals(1, received.get().get().size(), fixture);
        assertNotSame(firstConsumer.received.getFirst(), received.get().get().getFirst(), fixture);
        assertEquals(0, fetcher.currentBatchSize(), fixture);
        assertFalse(fetcher.lock.isLocked(), fixture);
      }
    }
  }

  @Test
  void aRequestForAnAlwaysFetchedAccountJoinsTheCycleInFlight() {
    final var always = key(90);
    final var first = key(1);
    for (final var request : Request.values()) {
      final var rpc = new RecordingRpc();
      rpc.universe.put(always, account(always, 1L, new byte[]{9}));
      rpc.universe.put(first, account(first, 1L, new byte[]{1}));
      final var fetcher = (AccountFetcherImpl) createFetcher(rpc, Set.of(always));
      final var joined = new AtomicReference<Supplier<List<Map<PublicKey, AccountInfo<byte[]>>>>>();
      final var firstConsumer = new RecordingConsumer() {
        @Override
        public void accept(final List<AccountInfo<byte[]>> accounts,
                           final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
          super.accept(accounts, accountMap);
          joined.set(request.submit(fetcher, always));
        }
      };
      fetcher.queue(List.of(first), firstConsumer);

      fetcher.run();

      assertEquals(1, rpc.calls.size(), request.name());
      assertEquals(1, firstConsumer.received.size(), request.name());
      assertEquals(1, joined.get().get().size(), request.name());
      assertSame(firstConsumer.received.getFirst(), joined.get().get().getFirst(), request.name());
      assertEquals(0, fetcher.currentBatchSize(), request.name());
      assertFalse(fetcher.lock.isLocked(), request.name());
    }
  }

  @Test
  void aFailedCycleServesItsAlwaysFetchedRequestsOnTheNextOne() throws InterruptedException {
    final var always = key(90);
    final var fresh = key(1);
    for (final boolean reactive : new boolean[]{false, true}) {
      final var fixture = reactive ? "reactive" : "polling";
      final var rpc = new RecordingRpc();
      rpc.returnNullForFirstCalls = 1;
      rpc.interruptOnCall = 2;
      rpc.universe.put(always, account(always, 1L, new byte[]{9}));
      final var fetcher = createFetcher(reactive, rpc, Set.of(always), LoopHeartbeat.NONE);
      final var consumer = new RecordingConsumer();
      final var uniqueConsumer = new RecordingConsumer();
      // the failed cycle fails this one over instead of queueing it again, so only the
      // requests for the always-fetched account are left to start the next cycle
      final var failed = fetcher.queue(List.of(fresh));
      fetcher.queue(List.of(always), consumer);
      fetcher.queueUnique(List.of(always), uniqueConsumer);

      runWithinTheFixtureDeadline(fetcher);

      assertTrue(failed.isCompletedExceptionally(), fixture);
      assertEquals(2, rpc.calls.size(), fixture);
      assertEquals(Set.of(always, fresh), Set.copyOf(rpc.calls.getFirst()), fixture);
      assertEquals(List.of(always), rpc.calls.get(1), fixture);
      assertEquals(1, consumer.received.size(), fixture);
      assertEquals(1, uniqueConsumer.received.size(), fixture);
      assertSame(consumer.received.getFirst(), uniqueConsumer.received.getFirst(), fixture);
      assertEquals(0, fetcher.currentBatchSize(), fixture);
      assertFalse(fetcher.lock.isLocked(), fixture);
    }
  }

  @Test
  void directAFailedBatchWhoseLiveKeysWereClearedIsQueuedAgain() {
    final var rpc = new RecordingRpc();
    final var always = key(90);
    final var requested = key(1);
    final var fetcher = createDirectFetcher(rpc, Set.of(always));
    final var liveKeys = new HashSet<>(Set.of(requested));
    fetcher.queueUnique(liveKeys, new RecordingConsumer());
    assertEquals(Set.of(always, requested), Set.copyOf(fetcher.createBatch()));
    liveKeys.clear();

    fetcher.failCurrentBatches(new IllegalStateException("failed cycle"));

    assertEquals(0, fetcher.currentBatchSize(), "no cycle is in flight for the batch to join");
    assertEquals(List.of(always), fetcher.createBatch());
    assertEquals(1, fetcher.currentBatchSize());
    assertFalse(fetcher.lock.isLocked());
  }

  /// Requesting no accounts is an error to the RPC client. A failed cycle queues its callback
  /// batches again, so a batch that causes the failure would fail every later cycle as well.
  @Test
  void workWhoseLiveKeysWereClearedIsServedWithoutARequest() throws InterruptedException {
    final var fresh = key(1);
    for (final boolean reactive : new boolean[]{false, true}) {
      final var fixture = reactive ? "reactive" : "polling";
      final var rpc = new RecordingRpc();
      rpc.universe.put(fresh, account(fresh, 1L, new byte[]{1}));
      final var consumer = new RecordingConsumer();
      final var uniqueConsumer = new RecordingConsumer();
      final var fetcherRef = new AtomicReference<AccountFetcherImpl>();
      // the claim must be free again: this request starts the one cycle that has a request to make
      final var fetcher = createFetcher(reactive, rpc, Set.of(), () -> {
            if (uniqueConsumer.received.size() == 1) {
              fetcherRef.get().queueUnique(List.of(fresh), uniqueConsumer);
            }
          }
      );
      fetcherRef.set(fetcher);
      final var liveKeys = new HashSet<>(Set.of(key(2)));
      fetcher.queue(liveKeys, consumer);
      fetcher.queueUnique(liveKeys, uniqueConsumer);
      final var future = fetcher.queue(liveKeys);
      liveKeys.clear();

      runWithinTheFixtureDeadline(fetcher);

      assertEquals(List.of(List.of(fresh)), rpc.calls, fixture);
      assertEquals(List.of(Map.of()), consumer.received, fixture);
      assertTrue(future.isDone(), fixture);
      assertEquals(Map.of(), future.join().accountMap(), fixture);
      assertEquals(2, uniqueConsumer.received.size(), fixture);
      assertEquals(Map.of(), uniqueConsumer.received.getFirst(), fixture);
      assertEquals(Set.of(fresh), uniqueConsumer.received.getLast().keySet(), fixture);
      assertEquals(0, fetcher.currentBatchSize(), fixture);
      assertFalse(fetcher.lock.isLocked(), fixture);
    }
  }

  /// Past the queue a null key fails the assembly of every cycle, for every consumer.
  @Test
  void aNullKeyIsRefusedByTheCallThatQueuesIt() {
    final var always = key(90);
    final var requested = key(1);
    final var fetcher = createDirectFetcher(new RecordingRpc(), Set.of(always));
    final var consumer = new RecordingConsumer();
    for (final var keys : List.<Collection<PublicKey>>of(
        Arrays.asList((PublicKey) null),
        Arrays.asList(null, requested),
        Arrays.asList(requested, null),
        Arrays.asList(always, null),
        new HashSet<>(Arrays.asList(requested, null))
    )) {
      assertThrows(NullPointerException.class, () -> fetcher.queue(keys, consumer));
      assertThrows(NullPointerException.class, () -> fetcher.queueUnique(keys, consumer));
      assertThrows(NullPointerException.class, () -> fetcher.queue(keys));
    }
    // past the keys of a first request
    final var longList = new ArrayList<PublicKey>();
    for (int i = 0; i < 150; ++i) {
      longList.add(i == 120 ? null : key(100 + i));
    }
    assertThrows(NullPointerException.class, () -> fetcher.queueBatchable(longList, consumer));
    assertThrows(NullPointerException.class, () -> fetcher.priorityQueueBatchable(longList, consumer));

    // no claim was taken, and nothing refused is in the way
    fetcher.queueUnique(List.of(requested), consumer);
    assertEquals(Set.of(always, requested), Set.copyOf(fetcher.createBatch()));
    assertEquals(1, fetcher.currentBatchSize());
  }

  @Test
  void aParkedReactiveFetcherWakesForAnAlwaysFetchedAccount() throws InterruptedException {
    final var rpc = new RecordingRpc();
    final var always = key(90);
    rpc.universe.put(always, account(always, 42L, new byte[]{9}));
    final var fetcher = createReactiveFetcher(rpc, Set.of(always), NEVER_LAPSES_NANOS, LoopHeartbeat.NONE);
    final var consumer = new RecordingConsumer();

    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "account-fetcher");
    worker.start();
    try {
      awaitWithin("the reactive fetcher parked", () -> worker.getState() == Thread.State.TIMED_WAITING);
      queueBeside(fetcher, () -> fetcher.queue(List.of(always), consumer));
      assertExitsWithin(worker, "the request never woke the reactive fetcher");
      assertRanCleanly(run);
    } finally {
      stop(fetcher, rpc, worker);
    }
    assertEquals(List.of(List.of(always)), rpc.calls);
    assertEquals(1, consumer.received.size());
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void alwaysFetchKeysAreRestoredBetweenCycles() {
    final var rpc = new RecordingRpc();
    final var always = key(90);
    final var first = key(1);
    final var secondKey = key(2);
    rpc.universe.put(always, account(always, 1L, new byte[]{1}));
    rpc.universe.put(first, account(first, 1L, new byte[]{1}));
    rpc.universe.put(secondKey, account(secondKey, 1L, new byte[]{1}));
    rpc.interruptOnCall = 2;

    final var fetcher = createFetcher(rpc, Set.of(always));
    // a consumer that queues the SECOND batch from inside the first cycle's
    // callback, after createBatch has already run — forcing a second cycle
    final var second = new RecordingConsumer();
    final var firstConsumer = new RecordingConsumer() {
      @Override
      public void accept(final List<AccountInfo<byte[]>> accounts,
                         final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
        super.accept(accounts, accountMap);
        if (received.size() == 1) {
          fetcher.queue(List.of(secondKey), second);
        }
      }
    };
    fetcher.queue(List.of(first), firstConsumer);
    fetcher.run();
    // after the first cycle trims the batch back down, the always-fetch keys
    // must still ride along in the second cycle
    assertEquals(2, rpc.calls.size());
    assertTrue(rpc.calls.getFirst().contains(always));
    assertTrue(rpc.calls.get(1).contains(always));
    assertTrue(rpc.calls.get(1).contains(secondKey));
    assertFalse(rpc.calls.get(1).contains(first), "the first cycle's keys must be trimmed");
    assertEquals(1, second.received.size());
  }

  @Test
  void aFullBatchAbsorbsOverlapAndDefersTheRest() {
    final var rpc = new RecordingRpc();
    final var bigKeys = new ArrayList<PublicKey>(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      final var accountKey = key(500 + i);
      bigKeys.add(accountKey);
      rpc.universe.put(accountKey, account(accountKey, 1L, new byte[]{1}));
    }
    final var overlap = List.of(bigKeys.get(0), bigKeys.get(1));
    final var laterOverlap = List.of(bigKeys.get(2), bigKeys.get(3));
    final var distinct = key(2);
    rpc.universe.put(distinct, account(distinct, 1L, new byte[]{1}));
    rpc.interruptOnCall = 2;

    final var fetcher = createFetcher(rpc, Set.of());
    final var bigConsumer = new RecordingConsumer();
    final var overlapConsumer = new RecordingConsumer();
    final var laterOverlapConsumer = new RecordingConsumer();
    final var distinctConsumer = new RecordingConsumer();
    fetcher.queue(bigKeys, bigConsumer);
    fetcher.queue(overlap, overlapConsumer);
    fetcher.queue(List.of(distinct), distinctConsumer);
    fetcher.queue(laterOverlap, laterOverlapConsumer);
    fetcher.run();

    assertEquals(2, rpc.calls.size());
    // the full first batch absorbed every 100%-overlapping request, even one
    // queued behind the non-overlapping batch...
    assertEquals(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS, rpc.calls.getFirst().size());
    assertEquals(1, bigConsumer.received.size());
    assertEquals(1, overlapConsumer.received.size());
    assertSame(bigConsumer.received.getFirst(), overlapConsumer.received.getFirst());
    assertEquals(1, laterOverlapConsumer.received.size());
    assertSame(bigConsumer.received.getFirst(), laterOverlapConsumer.received.getFirst());
    // ...while the non-overlapping batch waited for the next cycle, which must
    // actually contain its key
    assertEquals(1, distinctConsumer.received.size());
    assertTrue(rpc.calls.get(1).contains(distinct));
    assertNotSame(bigConsumer.received.getFirst(), distinctConsumer.received.getFirst());
    // and the map it was served from holds its account: being absorbed into a
    // batch that never fetched the key would serve a hole
    assertNotNull(distinctConsumer.received.getFirst().get(distinct));
  }

  @Test
  void aThrowingConsumerDoesNotStopTheFetcher() {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    final var secondKey = key(2);
    rpc.universe.put(present, account(present, 1L, new byte[]{1}));
    rpc.universe.put(secondKey, account(secondKey, 1L, new byte[]{1}));
    rpc.interruptOnCall = 2;

    final var fetcher = createFetcher(rpc, Set.of());
    final var throwingListener = new RecordingConsumer() {
      @Override
      public void accept(final List<AccountInfo<byte[]>> accounts,
                         final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
        throw new IllegalStateException("listener boom");
      }
    };
    final var healthy = new RecordingConsumer();
    final var secondCycle = new RecordingConsumer();
    // one bad tenant in every dispatch flavour: an always-call listener, a
    // batch consumer served before the healthy one, and a unique consumer —
    // each failure is its own, and the poll loop outlives all of them
    fetcher.listenToAll(throwingListener);
    fetcher.queueUnique(List.of(present), new RecordingConsumer() {
          @Override
          public void accept(final List<AccountInfo<byte[]>> accounts,
                             final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
            // queue the second cycle before dying, proving the loop continues past
            fetcher.queue(List.of(secondKey), secondCycle);
            throw new IllegalStateException("unique boom");
          }
        }
    );
    fetcher.queue(List.of(present), new RecordingConsumer() {
          @Override
          public void accept(final List<AccountInfo<byte[]>> accounts,
                             final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
            throw new IllegalStateException("batch boom");
          }
        }
    );
    fetcher.queue(List.of(present), healthy);

    try (final var log = systems.glam.services.tests.LogCapture.attach(AccountFetcher.class.getName())) {
      fetcher.run();
      // each failure is reported, and none is the loop-fatal variant
      log.assertLogged("Account consumer failed");
      assertFalse(
          log.messages().stream().anyMatch(m -> m != null && m.contains("Unexpected error fetching accounts")),
          () -> log.messages().toString()
      );
    }

    // the healthy consumer in the same batch was still served, and the loop
    // survived into a second cycle
    assertEquals(1, healthy.received.size());
    assertEquals(1, secondCycle.received.size());
    assertEquals(2, rpc.calls.size());
  }

  @Test
  void anOversizedFirstCycleServesTheBatchAndPreservesAlwaysFetch() {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = 2;
    final var alwaysFetch = new LinkedHashSet<PublicKey>();
    for (int i = 0; i < 70; ++i) {
      alwaysFetch.add(key(100 + i));
    }
    // 20 keys shared with the always-fetch set, 40 fresh: the union with the
    // 70 always-fetch keys exceeds the 100-account RPC limit
    final var batchKeys = new ArrayList<PublicKey>(60);
    for (int i = 0; i < 20; ++i) {
      batchKeys.add(key(100 + i));
    }
    for (int i = 0; i < 40; ++i) {
      batchKeys.add(key(500 + i));
    }
    final var fetcher = createFetcher(rpc, alwaysFetch);

    final var tiny = key(9_000);
    final var secondCycle = new RecordingConsumer();
    final var consumer = new RecordingConsumer() {
      @Override
      public void accept(final List<AccountInfo<byte[]>> accounts,
                         final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
        received.add(accountMap);
        // drive a second cycle so the always-fetch base can be inspected
        fetcher.queue(List.of(tiny), secondCycle);
      }
    };
    fetcher.priorityQueue(batchKeys, consumer);

    fetcher.run();

    assertEquals(2, rpc.calls.size());
    // the first request serves the batch's own keys and tops up with as many
    // always-fetch keys as fit
    final var first = rpc.calls.get(0);
    assertEquals(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS, first.size());
    assertTrue(first.containsAll(batchKeys));
    final var union = new LinkedHashSet<>(alwaysFetch);
    union.addAll(batchKeys);
    assertTrue(union.containsAll(first));
    // the batch was served on the cycle that fetched its keys, not starved
    assertEquals(1, consumer.received.size());
    // the always-fetch base survived intact into the next cycle
    final var second = rpc.calls.get(1);
    assertTrue(second.containsAll(alwaysFetch), "always-fetch keys were corrupted by the oversized cycle");
    assertTrue(second.contains(tiny));
    assertEquals(71, second.size());
    assertEquals(1, secondCycle.received.size());
  }

  @Test
  void theSlotTimestampEstimateSplitsTheRoundTrip() {
    final var rpc = new RecordingRpc();
    rpc.respondDelayMillis = 80;
    final var present = key(1);
    rpc.universe.put(present, account(present, 7_777L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of());
    fetcher.queue(List.of(present), new RecordingConsumer());

    final long before = System.currentTimeMillis();
    fetcher.run();
    final long after = System.currentTimeMillis();

    // the estimate is the midpoint of an 80ms round trip: meaningfully after
    // the request went out and meaningfully before the response landed
    final long estimate = fetcher.recentSlot().timestamp().toEpochMilli();
    assertTrue(estimate >= before + 30, () -> "estimate " + estimate + " vs before " + before);
    assertTrue(estimate <= after - 30, () -> "estimate " + estimate + " vs after " + after);
  }

  /// Waits for a state no synchronous reader exposes -- a worker's thread state -- by
  /// polling it for at most [Workers#FIXTURE_DEADLINE_MILLIS], inside the mutation
  /// watchdog's budget: a worker that never gets there fails the test rather than
  /// racing the watchdog.
  private static void awaitWithin(final String what, final BooleanSupplier condition) {
    final long deadline = System.nanoTime() + MILLISECONDS.toNanos(Workers.FIXTURE_DEADLINE_MILLIS);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() - deadline >= 0) {
        fail("timed out awaiting " + what);
      }
      Thread.yield();
    }
  }

  /// Fails a worker that is still running at the fixture deadline. It only waits: [#stop],
  /// in the test's `finally`, is what ends a worker on every path.
  private static void assertExitsWithin(final Thread worker, final String expectation) throws InterruptedException {
    worker.join(Workers.FIXTURE_DEADLINE_MILLIS);
    assertFalse(worker.isAlive(), expectation);
  }

  /// Fails on what run() threw on a worker, once a join has shown the thread ended: a
  /// thread that dies of that throw has exited like one whose loop returned, and on the
  /// test thread the throw would have failed the test. So every loop on a thread of its own
  /// runs as a task that keeps it.
  private static void assertRanCleanly(final FutureTask<?> run) {
    assertDoesNotThrow(() -> run.get(), "run() threw");
  }

  /// What [#stop] queues for a loop no interrupt reached. Dispatch logs a consumer's
  /// RuntimeException and polls on, so only an Error leaves run().
  private static final AccountConsumer ENDS_THE_LOOP = new AccountConsumer() {
    @Override
    public void accept(final List<AccountInfo<byte[]>> accounts, final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
      throw new AssertionError("the loop outlived its test");
    }

    @Override
    public void mutableKeysExceededMaxSize() {
      throw new AssertionError("the loop outlived its test");
    }
  };

  /// The `finally` of every worker test. A worker still alive here belongs to a test that
  /// has already failed, and must not run on into the next test or mutant. This thread
  /// drops every hold a mutant left it with on the fetcher's lock, which a loop would
  /// otherwise wait on for good, interrupts the worker, and hands the rest to a thread of
  /// its own before it waits on anything, so that nothing which cuts its own waits short
  /// leaves the worker running. That thread gives the interrupt a moment. A loop that no
  /// interrupt reaches is ended through what it still does: it dispatches whatever is
  /// queued for a key of the batch in flight, so every key the fake serves gets a consumer
  /// of its own that throws an Error. The fetcher knows its batch before the fake has
  /// recorded the request, so a loop still inside its first fetch is reached like one
  /// already spinning in the drain. Queueing takes the fetcher's lock, which a stalled loop
  /// may be holding, so the thread keeps trying for it for as long as the worker is alive:
  /// no wait that runs out may leave a live worker without the consumer. Only this
  /// thread's waits are bounded, and they share one fixture deadline.
  private static void stop(final AccountFetcher fetcher,
                           final RecordingRpc rpc,
                           final Thread worker) throws InterruptedException {
    if (!worker.isAlive()) {
      return;
    }
    final var lock = ((AccountFetcherImpl) fetcher).lock;
    while (lock.isHeldByCurrentThread()) {
      lock.unlock();
    }
    final long step = Workers.FIXTURE_DEADLINE_MILLIS / 3;
    // the test thread filled this map before it started the worker
    final var keys = List.copyOf(rpc.universe.keySet());
    final var cleanup = new Thread(() -> {
      try {
        worker.join(step);
        while (worker.isAlive()) {
          if (lock.tryLock(step, MILLISECONDS)) {
            try {
              for (final var key : keys) {
                fetcher.queue(List.of(key), ENDS_THE_LOOP);
              }
              return;
            } finally {
              // a mutant may have left this thread a hold with every queue call
              while (lock.isHeldByCurrentThread()) {
                lock.unlock();
              }
            }
          }
        }
      } catch (final InterruptedException e) {
        // nothing interrupts this thread
      }
    }, "account-fetcher-cleanup"
    );
    cleanup.setDaemon(true);
    worker.interrupt();
    cleanup.start();
    cleanup.join(2 * step);
    worker.join(step);
  }

  /// Queues from the test thread beside a running loop. The queue methods take the
  /// fetcher's lock with no bound of their own, so it is taken and handed back here first,
  /// within the fixture deadline: a loop that a mutant left holding the lock fails the test
  /// instead of parking its thread for good. The call itself runs without the hold, so it
  /// still has to take the lock it signals under.
  private static void queueBeside(final AccountFetcher fetcher, final Runnable queue) throws InterruptedException {
    final var lock = ((AccountFetcherImpl) fetcher).lock;
    assertTrue(lock.tryLock(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the running loop kept the fetcher's lock");
    lock.unlock();
    queue.run();
  }

  @Test
  void reactiveFetchersParkAndWakeOnQueueSignals() throws InterruptedException {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    rpc.universe.put(present, account(present, 42L, new byte[]{1}));
    // the park's idle window never lapses here, so only the queue signal can end it
    final var fetcher = createReactiveFetcher(rpc, NEVER_LAPSES_NANOS, LoopHeartbeat.NONE);
    final var consumer = new RecordingConsumer();

    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "account-fetcher");
    try (final var log = LogCapture.attach(AccountFetcher.class.getName())) {
      worker.start();
      try {
        // a reactive fetcher parks on the condition; it must not busy-spin -- a
        // timed park, since an idle fetcher re-arms its window to keep its heartbeat
        // ticking. Nothing else in an idle reactive cycle waits on time, so this state
        // is the park, and a worker that never reaches it fails inside the deadline
        awaitWithin("the reactive fetcher parked", () -> worker.getState() == Thread.State.TIMED_WAITING);

        // queueing must signal the parked fetcher awake
        queueBeside(fetcher, () -> fetcher.queue(List.of(present), consumer));
        assertExitsWithin(worker, "the queue signal never woke the reactive fetcher");
        assertRanCleanly(run);
      } finally {
        stop(fetcher, rpc, worker);
      }
      assertFalse(
          log.messages().stream().anyMatch(m -> m != null && m.contains("Unexpected error fetching accounts")),
          () -> log.messages().toString()
      );
    }
    assertEquals(1, rpc.calls.size());
    assertEquals(1, consumer.received.size());
  }

  @Test
  void aPollingFetcherWaitsQuietlyThenServesLateWork() throws InterruptedException {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = 2;
    final var always = key(1);
    final var late = key(2);
    rpc.universe.put(always, account(always, 42L, new byte[]{1}));
    rpc.universe.put(late, account(late, 43L, new byte[]{2}));
    // each polling sleep ends in a tick, taken on the loop thread that also records the
    // RPC calls: a tick after the first fetch is one pass that found the queue empty, so
    // the quiet period is counted in passes rather than waited out on the clock
    final var quietPasses = new CountDownLatch(QUIET_POLLING_PASSES);
    final var fetcher = createFetcher(rpc, Set.of(always), () -> {
          if (rpc.calls.size() == 1) {
            quietPasses.countDown();
          } else if (rpc.calls.size() >= rpc.interruptOnCall) {
            // the sleep ahead of this tick reads that fetch's interrupt: a pass that lost its
            // sleep reads none, and this throw is what ends it on its own thread
            throw new AssertionError("the poller ticked after the fetch that interrupts it");
          }
        }
    );
    final var consumer = new RecordingConsumer();
    final var lateConsumer = new RecordingConsumer();

    final var fresh = key(10);
    rpc.universe.put(fresh, account(fresh, 41L, new byte[]{3}));
    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "account-fetcher");
    try (final var log = LogCapture.attach(AccountFetcher.class.getName())) {
      worker.start();
      try {
        queueBeside(fetcher, () -> fetcher.queue(List.of(fresh), consumer));

        // an empty queue means waiting, not free-running cycles of the
        // always-fetch keys
        assertTrue(quietPasses.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
            "the first batch was never fetched, or the poller stopped polling after it"
        );
        assertEquals(1, rpc.calls.size(), "the poller cycled on an empty queue");

        // late work is picked up by the polling sleep, no signal involved
        queueBeside(fetcher, () -> fetcher.queue(List.of(late), lateConsumer));
        assertExitsWithin(worker, "the poller never picked up late work");
        assertRanCleanly(run);
      } finally {
        stop(fetcher, rpc, worker);
      }
      assertFalse(
          log.messages().stream().anyMatch(m -> m != null && m.contains("Unexpected error fetching accounts")),
          () -> log.messages().toString()
      );
    }
    assertEquals(2, rpc.calls.size());
    assertTrue(rpc.calls.get(1).contains(late));
    assertEquals(1, lateConsumer.received.size());
  }

  @Test
  void aMutatedOversizedBatchIsDroppedAndReported() {
    final var rpc = new RecordingRpc();
    final var always = key(1);
    rpc.universe.put(always, account(always, 42L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of(always));
    final var consumer = new RecordingConsumer();
    // batches hold the caller's collection by reference; growing it past the
    // RPC limit after queueing is the failure this path guards against
    final var mutableKeys = new ArrayList<PublicKey>();
    mutableKeys.add(key(2));
    fetcher.queue(mutableKeys, consumer);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      mutableKeys.add(key(1_000 + i));
    }

    try (final var log = systems.glam.services.tests.LogCapture.attach(AccountFetcher.class.getName())) {
      fetcher.run();
      log.assertLogged("Ignoring batch because it exceeds the RPC limit");
      // dropping the only queued batch must not run the queue iterator dry
      assertFalse(
          log.messages().stream().anyMatch(m -> m != null && m.contains("Unexpected error fetching accounts")),
          () -> log.messages().toString()
      );
    }

    assertTrue(consumer.exceeded, "the batch owner was never told its batch was dropped");
    assertEquals(0, consumer.received.size());
    // the cycle fell back to the always-fetch base
    assertEquals(1, rpc.calls.size());
    assertEquals(List.of(always), rpc.calls.getFirst());
  }

  @Test
  void aDroppedOversizedBatchLeavesTheQueueAndItsNeighborsAlone() {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = 2;
    final var always = key(1);
    final var small = key(2);
    final var fresh = key(4);
    rpc.universe.put(always, account(always, 42L, new byte[]{1}));
    rpc.universe.put(small, account(small, 43L, new byte[]{2}));
    rpc.universe.put(fresh, account(fresh, 44L, new byte[]{3}));
    final var fetcher = createFetcher(rpc, Set.of(always));
    final var oversizedConsumer = new RecordingConsumer();
    final var smallConsumer = new RecordingConsumer();
    final var freshConsumer = new RecordingConsumer();
    final var mutableKeys = new ArrayList<PublicKey>();
    mutableKeys.add(key(3));
    fetcher.queue(mutableKeys, oversizedConsumer);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      mutableKeys.add(key(1_000 + i));
    }
    fetcher.queue(List.of(small), smallConsumer);
    // queue more work from inside the first cycle so a second cycle runs
    fetcher.listenToAll(new RecordingConsumer() {
      @Override
      public void accept(final List<AccountInfo<byte[]>> accounts,
                         final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
        if (received.isEmpty()) {
          fetcher.queue(List.of(fresh), freshConsumer);
        }
        received.add(accountMap);
      }
    });

    try (final var log = systems.glam.services.tests.LogCapture.attach(AccountFetcher.class.getName())) {
      fetcher.run();
      // dropped means dropped: the oversized batch must not be reprocessed on
      // the second cycle, so exactly one warning ever fires
      assertEquals(1,
          log.messages().stream().filter(m -> m != null && m.contains("Ignoring batch")).count(),
          () -> log.messages().toString()
      );
    }

    assertTrue(oversizedConsumer.exceeded);
    // the batch queued behind the dropped one rides the same cycle
    assertEquals(2, rpc.calls.size());
    assertTrue(rpc.calls.getFirst().contains(small));
    assertEquals(1, smallConsumer.received.size());
    assertTrue(rpc.calls.get(1).contains(fresh));
    assertEquals(1, freshConsumer.received.size());
  }

  @Test
  void anOversizedUniqueBatchIsAlsoReported() {
    final var rpc = new RecordingRpc();
    final var always = key(1);
    rpc.universe.put(always, account(always, 42L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of(always));
    final var consumer = new RecordingConsumer();
    final var mutableKeys = new ArrayList<PublicKey>();
    mutableKeys.add(key(2));
    fetcher.priorityQueueUnique(mutableKeys, consumer);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      mutableKeys.add(key(1_000 + i));
    }

    fetcher.run();

    assertTrue(consumer.exceeded, "the unique batch owner was never told its batch was dropped");
    assertEquals(0, consumer.received.size());
  }

  @Test
  void theLastBatchDeferringEndsTheScan() {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = 2;
    final var fetcher = createFetcher(rpc, Set.of());
    final var a = new ArrayList<PublicKey>(60);
    for (int i = 0; i < 60; ++i) {
      a.add(key(500 + i));
    }
    final var b = new ArrayList<PublicKey>(90);
    for (int i = 0; i < 90; ++i) {
      b.add(key(600 + i));
    }
    final var aConsumer = new RecordingConsumer();
    final var bConsumer = new RecordingConsumer();
    fetcher.queue(a, aConsumer);
    fetcher.queue(b, bConsumer);

    fetcher.run();

    // b cannot join a and nothing is queued behind it: the scan must stop
    // cleanly and serve b whole on the next cycle
    assertEquals(2, rpc.calls.size());
    assertEquals(60, rpc.calls.getFirst().size());
    assertTrue(rpc.calls.getFirst().containsAll(a));
    assertEquals(90, rpc.calls.get(1).size());
    assertTrue(rpc.calls.get(1).containsAll(b));
    assertEquals(1, aConsumer.received.size());
    assertEquals(1, bConsumer.received.size());
  }

  @Test
  void anExactlyFullBatchIsServedNotDropped() {
    final var rpc = new RecordingRpc();
    final var always = key(1);
    final var fetcher = createFetcher(rpc, Set.of(always));
    final var consumer = new RecordingConsumer();
    final var batchKeys = new ArrayList<PublicKey>(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      batchKeys.add(key(1_000 + i));
    }
    fetcher.queue(batchKeys, consumer);

    fetcher.run();

    // exactly at the limit there is no room for always-fetch keys, but the
    // batch itself is fetched whole and served -- not treated as oversized
    assertEquals(1, rpc.calls.size());
    assertEquals(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS, rpc.calls.getFirst().size());
    assertTrue(rpc.calls.getFirst().containsAll(batchKeys));
    assertEquals(1, consumer.received.size());
    assertFalse(consumer.exceeded);
  }

  @Test
  void deferredWorkIsStillMergedBehindAnOversizedMiss() {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = 2;
    final var fetcher = createFetcher(rpc, Set.of());
    final var a = new ArrayList<PublicKey>(60);
    for (int i = 0; i < 60; ++i) {
      a.add(key(500 + i));
    }
    final var b = new ArrayList<PublicKey>(90);
    for (int i = 0; i < 90; ++i) {
      b.add(key(600 + i));
    }
    final var c = new ArrayList<PublicKey>(30);
    for (int i = 0; i < 30; ++i) {
      c.add(key(700 + i));
    }
    final var aConsumer = new RecordingConsumer();
    final var bConsumer = new RecordingConsumer();
    final var cConsumer = new RecordingConsumer();
    fetcher.queue(a, aConsumer);
    fetcher.queue(b, bConsumer);
    fetcher.queue(c, cConsumer);

    fetcher.run();

    // b does not fit next to a, but c does: deferring b must not also defer c
    assertEquals(2, rpc.calls.size());
    final var first = rpc.calls.getFirst();
    assertEquals(90, first.size());
    assertTrue(first.containsAll(a));
    assertTrue(first.containsAll(c));
    assertEquals(1, aConsumer.received.size());
    assertEquals(1, cConsumer.received.size());
    // the deferred batch is served whole on the next cycle
    assertEquals(90, rpc.calls.get(1).size());
    assertTrue(rpc.calls.get(1).containsAll(b));
    assertEquals(1, bConsumer.received.size());
  }

  @Test
  void directBatchResetRestoresExactlyTheAlwaysFetchBase() {
    final var rpc = new RecordingRpc();
    final var always = key(1);
    final var first = key(2);
    final var second = key(3);
    final var fetcher = createDirectFetcher(rpc, Set.of(always));

    fetcher.queue(List.of(first));
    assertEquals(Set.of(always, first), Set.copyOf(fetcher.createBatch()));
    assertFalse(fetcher.lock.isLocked());

    fetcher.clearBatch();
    fetcher.queue(List.of(second));
    assertEquals(Set.of(always, second), Set.copyOf(fetcher.createBatch()));
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directOversizedFirstBatchTopsUpWithoutDuplicatingKeys() {
    final var rpc = new RecordingRpc();
    final var alwaysFetch = new LinkedHashSet<PublicKey>();
    for (int i = 0; i < 3; ++i) {
      alwaysFetch.add(key(100 + i));
    }
    final var fetcher = createDirectFetcher(rpc, alwaysFetch);
    final var firstKeys = new ArrayList<PublicKey>(99);
    for (int i = 0; i < 99; ++i) {
      firstKeys.add(key(1_000 + i));
    }

    fetcher.queue(firstKeys);
    final var firstBatch = fetcher.createBatch();
    assertEquals(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS, firstBatch.size());
    assertTrue(firstBatch.containsAll(firstKeys));
    final var selectedAlways = alwaysFetch.stream().filter(firstBatch::contains).toList();
    assertEquals(1, selectedAlways.size());

    fetcher.clearBatch();
    final var secondKeys = new ArrayList<PublicKey>(99);
    secondKeys.add(selectedAlways.getFirst());
    for (int i = 0; i < 98; ++i) {
      secondKeys.add(key(2_000 + i));
    }
    fetcher.queue(secondKeys);
    final var secondBatch = fetcher.createBatch();
    assertEquals(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS, secondBatch.size());
    assertEquals(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS, Set.copyOf(secondBatch).size());
    assertTrue(secondBatch.containsAll(secondKeys));
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directAssemblyDropsAMutatedOversizedBatchButKeepsItsNeighbor() {
    final var rpc = new RecordingRpc();
    final var always = key(1);
    final var neighbor = key(2);
    final var fetcher = createDirectFetcher(rpc, Set.of(always));
    final var oversizedConsumer = new RecordingConsumer();
    final var mutableKeys = new ArrayList<PublicKey>();
    mutableKeys.add(key(3));
    fetcher.queue(mutableKeys, oversizedConsumer);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      mutableKeys.add(key(1_000 + i));
    }
    fetcher.queue(List.of(neighbor));

    assertEquals(Set.of(always, neighbor), Set.copyOf(fetcher.createBatch()));
    assertTrue(oversizedConsumer.exceeded);
    assertEquals(0, oversizedConsumer.received.size());
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directAnOwnerThatThrowsOnItsDroppedBatchIsLogged() {
    final var rpc = new RecordingRpc();
    final var always = key(1);
    final var neighbor = key(2);
    final var fetcher = createDirectFetcher(rpc, Set.of(always));
    final var throwingConsumer = new RecordingConsumer() {
      @Override
      public void mutableKeysExceededMaxSize() {
        super.mutableKeysExceededMaxSize();
        throw new IllegalStateException("the owner failed");
      }
    };
    final var mutableKeys = new ArrayList<PublicKey>();
    mutableKeys.add(key(3));
    fetcher.queue(mutableKeys, throwingConsumer);
    mutableKeys.addAll(keyRange(1_000, SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS));
    fetcher.queue(List.of(neighbor));

    try (final var log = LogCapture.attach(AccountFetcher.class.getName())) {
      assertEquals(Set.of(always, neighbor), Set.copyOf(fetcher.createBatch()));
      assertTrue(throwingConsumer.exceeded);
      log.assertLogged(Level.SEVERE, "Account consumer failed handling an oversized batch");
    }
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directAssemblyReleasesTheClaimForADroppedUniqueBatch() {
    final var rpc = new RecordingRpc();
    final var always = key(1);
    final var next = key(2);
    final var fetcher = createDirectFetcher(rpc, Set.of(always));
    final var consumer = new RecordingConsumer();
    final var mutableKeys = new ArrayList<PublicKey>();
    mutableKeys.add(key(3));
    fetcher.queueUnique(mutableKeys, consumer);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      mutableKeys.add(key(1_000 + i));
    }

    assertEquals(List.of(always), fetcher.createBatch());
    assertTrue(consumer.exceeded);
    fetcher.clearBatch();

    fetcher.queueUnique(List.of(next), consumer);
    assertEquals(Set.of(always, next), Set.copyOf(fetcher.createBatch()));
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directAssemblyMergesWorkThatFitsBehindADeferredBatch() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var firstKeys = new ArrayList<PublicKey>(60);
    final var deferredKeys = new ArrayList<PublicKey>(90);
    final var fittingKeys = new ArrayList<PublicKey>(30);
    for (int i = 0; i < 60; ++i) {
      firstKeys.add(key(1_000 + i));
    }
    for (int i = 0; i < 90; ++i) {
      deferredKeys.add(key(2_000 + i));
    }
    for (int i = 0; i < 30; ++i) {
      fittingKeys.add(key(3_000 + i));
    }
    fetcher.queue(firstKeys);
    fetcher.queue(deferredKeys);
    fetcher.queue(fittingKeys);

    final var firstBatch = fetcher.createBatch();
    assertEquals(90, firstBatch.size());
    assertTrue(firstBatch.containsAll(firstKeys));
    assertTrue(firstBatch.containsAll(fittingKeys));
    assertFalse(firstBatch.stream().anyMatch(deferredKeys::contains));

    fetcher.clearBatch();
    final var secondBatch = fetcher.createBatch();
    assertEquals(90, secondBatch.size());
    assertTrue(secondBatch.containsAll(deferredKeys));
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directFullBatchAbsorbsOnlyCoveredWork() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var full = new ArrayList<PublicKey>(SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    for (int i = 0; i < SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS; ++i) {
      full.add(key(1_000 + i));
    }
    final var distinct = key(9_000);
    fetcher.queue(full);
    fetcher.queue(List.of(full.get(0), full.get(1)));
    fetcher.queue(List.of(distinct));

    final var firstBatch = fetcher.createBatch();
    assertEquals(Set.copyOf(full), Set.copyOf(firstBatch));
    fetcher.clearBatch();
    assertEquals(List.of(distinct), fetcher.createBatch());
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directLastDeferredBatchEndsTheScan() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var firstKeys = new ArrayList<PublicKey>(60);
    final var deferredKeys = new ArrayList<PublicKey>(90);
    for (int i = 0; i < 60; ++i) {
      firstKeys.add(key(1_000 + i));
    }
    for (int i = 0; i < 90; ++i) {
      deferredKeys.add(key(2_000 + i));
    }
    fetcher.queue(firstKeys);
    fetcher.queue(deferredKeys);

    assertEquals(Set.copyOf(firstKeys), Set.copyOf(fetcher.createBatch()));
    fetcher.clearBatch();
    assertEquals(Set.copyOf(deferredKeys), Set.copyOf(fetcher.createBatch()));
    assertFalse(fetcher.lock.isLocked());
  }

  /// `count` distinct keys numbered from `firstId`, in order.
  private static List<PublicKey> keyRange(final int firstId, final int count) {
    final var keys = new ArrayList<PublicKey>(count);
    for (int i = 0; i < count; ++i) {
      keys.add(key(firstId + i));
    }
    return keys;
  }

  // priorityQueue, priorityQueueUnique and queueBatchable return normally whether or
  // not they queued anything, so the tests below read a lost submission straight
  // from batch assembly; driven through run() alone it shows only as a loop waiting for
  // a batch that never comes.

  @Test
  void directPriorityCallbackBatchesJumpTheQueue() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var waitingKeys = keyRange(1_000, SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    final var urgent = key(1);
    fetcher.queue(waitingKeys, new RecordingConsumer());
    fetcher.priorityQueue(List.of(urgent), new RecordingConsumer());

    // the priority batch is assembled first, and the full batch queued ahead of it
    // cannot share its request
    assertEquals(List.of(urgent), fetcher.createBatch());
    assertEquals(1, fetcher.currentBatchSize());
    fetcher.clearBatch();
    assertEquals(Set.copyOf(waitingKeys), Set.copyOf(fetcher.createBatch()));
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directASingleKeyPriorityRequestJumpsTheQueue() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var waitingKeys = keyRange(1_000, SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    final var urgent = key(1);
    fetcher.queue(waitingKeys, new RecordingConsumer());
    fetcher.priorityQueue(urgent, new RecordingConsumer());

    assertEquals(List.of(urgent), fetcher.createBatch());
    assertEquals(1, fetcher.currentBatchSize());
    fetcher.clearBatch();
    assertEquals(Set.copyOf(waitingKeys), Set.copyOf(fetcher.createBatch()));
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directPriorityBatchableListsJumpTheQueue() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var waitingKeys = keyRange(1_000, SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    final var urgent = key(1);
    fetcher.queue(waitingKeys, new RecordingConsumer());
    fetcher.priorityQueueBatchable(List.of(urgent), new RecordingConsumer());

    assertEquals(List.of(urgent), fetcher.createBatch());
    assertEquals(1, fetcher.currentBatchSize());
    fetcher.clearBatch();
    assertEquals(Set.copyOf(waitingKeys), Set.copyOf(fetcher.createBatch()));
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directASingleKeyRequestWaitsItsTurn() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var waitingKeys = keyRange(1_000, SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    final var next = key(2);
    fetcher.queue(waitingKeys, new RecordingConsumer());
    fetcher.queue(next, new RecordingConsumer());

    assertEquals(Set.copyOf(waitingKeys), Set.copyOf(fetcher.createBatch()));
    assertEquals(1, fetcher.currentBatchSize());
    fetcher.clearBatch();
    assertEquals(List.of(next), fetcher.createBatch());
    assertEquals(2, fetcher.currentBatchSize());
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directPriorityUniqueBatchesJumpTheQueueOncePerConsumer() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var waitingKeys = keyRange(1_000, SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS);
    final var urgent = key(1);
    final var consumer = new RecordingConsumer();
    fetcher.queue(waitingKeys, new RecordingConsumer());
    fetcher.priorityQueueUnique(List.of(urgent), consumer);
    // still pending: the same consumer's next unique request is refused, not queued
    // ahead of the first
    fetcher.priorityQueueUnique(List.of(key(2)), consumer);

    assertEquals(List.of(urgent), fetcher.createBatch());
    assertEquals(1, fetcher.currentBatchSize());
    fetcher.clearBatch();
    assertEquals(Set.copyOf(waitingKeys), Set.copyOf(fetcher.createBatch()));
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directBatchableListsChunkAtTheRpcLimit() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final int max = SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS;
    final int total = (2 * max) + (max / 2);
    final var keys = keyRange(10, total);
    fetcher.queueBatchable(keys, new RecordingConsumer());

    // one batch per chunk, in list order: two full requests, then the remainder
    assertEquals(Set.copyOf(keys.subList(0, max)), Set.copyOf(fetcher.createBatch()));
    fetcher.clearBatch();
    assertEquals(Set.copyOf(keys.subList(max, 2 * max)), Set.copyOf(fetcher.createBatch()));
    fetcher.clearBatch();
    assertEquals(Set.copyOf(keys.subList(2 * max, total)), Set.copyOf(fetcher.createBatch()));
    assertEquals(3, fetcher.currentBatchSize());
    assertFalse(fetcher.lock.isLocked());
  }

  /// Growing, shrinking and replacing keys: none of them reaches a long list once it is queued.
  @Test
  void directALongBatchableListIsServedAsItWasQueued() {
    final int max = SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS;
    final var always = key(90);
    final var neighbor = key(91);
    final var keys = keyRange(1_000, max + 1);
    final var changes = new LinkedHashMap<String, Consumer<List<PublicKey>>>();
    changes.put("grown", list -> list.add(key(2_000)));
    changes.put("cleared", List::clear);
    changes.put("replaced", list -> list.replaceAll(_ -> key(2_000)));
    for (final boolean priority : new boolean[]{false, true}) {
      changes.forEach((change, mutation) -> {
            final var fixture = change + (priority ? " priority" : "");
            final var rpc = new RecordingRpc();
            final var fetcher = createDirectFetcher(rpc, Set.of(always));
            final var consumer = new RecordingConsumer();
            final var callersList = new ArrayList<>(keys);
            if (priority) {
              fetcher.priorityQueueBatchable(callersList, consumer);
            } else {
              fetcher.queueBatchable(callersList, consumer);
            }
            mutation.accept(callersList);
            fetcher.queue(List.of(neighbor));

            final var fullChunk = Set.copyOf(keys.subList(0, max));
            final var remainder = Set.of(always, neighbor, keys.getLast());
            // each priority chunk goes ahead of the one before it
            final var expected = priority ? List.of(remainder, fullChunk) : List.of(fullChunk, remainder);
            for (final var request : expected) {
              assertEquals(request, Set.copyOf(fetcher.createBatch()), fixture);
              fetcher.clearBatch();
            }
            assertEquals(3, fetcher.currentBatchSize(), fixture);
            assertFalse(consumer.exceeded, fixture);
            assertFalse(fetcher.lock.isLocked(), fixture);
          }
      );
    }
  }

  /// A list that fits one request stays the caller's own until it is fetched, as with every
  /// other queueing method.
  @Test
  void directAFullBatchableListThatGrewIsDroppedAndReported() {
    final var rpc = new RecordingRpc();
    final var always = key(90);
    final var fetcher = createDirectFetcher(rpc, Set.of(always));
    final var consumer = new RecordingConsumer();
    final var callersList = new ArrayList<>(keyRange(1_000, SolanaRpcClient.MAX_MULTIPLE_ACCOUNTS));
    fetcher.queueBatchable(callersList, consumer);
    callersList.add(key(2_000));

    assertEquals(List.of(always), fetcher.createBatch());
    assertTrue(consumer.exceeded);
    assertEquals(0, fetcher.currentBatchSize());
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void directSmallBatchableListsAreQueuedWhole() {
    final var rpc = new RecordingRpc();
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var a = key(1);
    final var b = key(2);
    fetcher.queueBatchable(List.of(a, b), new RecordingConsumer());

    assertEquals(Set.of(a, b), Set.copyOf(fetcher.createBatch()));
    assertEquals(1, fetcher.currentBatchSize());
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void interruptCausesAreRecognizedAcrossTheChain() {
    assertFalse(AccountFetcherImpl.causedByInterrupt(new IllegalStateException("plain")));
    assertFalse(AccountFetcherImpl.causedByInterrupt(
        new IllegalStateException("outer", new IllegalArgumentException("inner"))
    ));
    assertTrue(AccountFetcherImpl.causedByInterrupt(
        new IllegalStateException(
            "outer",
            new IllegalArgumentException("middle", new InterruptedException("stop"))
        )
    ));

    final var first = new IllegalStateException("first");
    final var second = new IllegalArgumentException("second");
    first.initCause(second);
    second.initCause(first);
    assertFalse(AccountFetcherImpl.causedByInterrupt(first));
  }

  @Test
  void directFailedBatchFailsFuturesRequeuesCallbacksAndReleasesTheLock() {
    final var rpc = new RecordingRpc();
    final var requested = key(1);
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var retried = new RecordingConsumer();
    final var future = fetcher.priorityQueue(List.of(requested));
    fetcher.queue(List.of(requested), retried);
    assertEquals(List.of(requested), fetcher.createBatch());
    assertEquals(2, fetcher.currentBatchSize());
    final var cause = new IllegalStateException("failed cycle");

    fetcher.failCurrentBatches(cause);

    assertTrue(future.isCompletedExceptionally());
    assertSame(cause, assertThrows(ExecutionException.class, () -> future.get()).getCause());
    assertEquals(0, fetcher.currentBatchSize());
    assertFalse(fetcher.lock.isLocked());
    assertEquals(List.of(requested), fetcher.createBatch());
  }

  @Test
  void directFailedBatchClearsStaleRequestKeys() {
    final var rpc = new RecordingRpc();
    final var stale = key(1);
    final var fresh = key(2);
    final var fetcher = createDirectFetcher(rpc, Set.of());
    final var failed = fetcher.priorityQueue(List.of(stale));
    assertEquals(List.of(stale), fetcher.createBatch());

    fetcher.failCurrentBatches(new IllegalStateException("failed cycle"));
    fetcher.queue(List.of(fresh));

    assertTrue(failed.isCompletedExceptionally());
    assertEquals(List.of(fresh), fetcher.createBatch());
    assertFalse(fetcher.lock.isLocked());
  }

  @Test
  void interruptedFailedCycleFailsItsFutureBeforeStopping() {
    final var rpc = new RecordingRpc();
    rpc.returnNull = true;
    final var requested = key(1);
    final var fetcher = (AccountFetcherImpl) createFetcher(rpc, Set.of());
    final var failed = fetcher.priorityQueue(List.of(requested));

    try (final var log = LogCapture.attach(AccountFetcher.class.getName())) {
      Thread.currentThread().interrupt();
      fetcher.run();
      log.assertLogged("Unexpected error fetching accounts; continuing to poll.");
    }

    assertTrue(failed.isCompletedExceptionally());
    assertFalse(fetcher.lock.isLocked());
    assertFalse(Thread.currentThread().isInterrupted(), "the terminating sleep consumes the interrupt");
  }

  @Test
  void wrappedInterruptFailsTheCycleAndStopsBeforeRetrying() {
    final var rpc = new RecordingRpc();
    rpc.accountsReadFailure = new IllegalStateException(
        "failed response",
        new IllegalArgumentException("wrapped", new InterruptedException("stop"))
    );
    rpc.accountsReadFailureForFirstCalls = 1;
    rpc.interruptOnCall = 2;
    final var requested = key(1);
    rpc.universe.put(requested, account(requested, 1L, new byte[]{1}));
    final var fetcher = (AccountFetcherImpl) createFetcher(rpc, Set.of());
    final var failed = fetcher.priorityQueue(List.of(requested));
    final var retried = new RecordingConsumer();
    fetcher.queue(List.of(requested), retried);

    try {
      fetcher.run();
      assertTrue(failed.isCompletedExceptionally());
      assertEquals(1, rpc.calls.size());
      assertEquals(0, retried.received.size());
      assertTrue(Thread.currentThread().isInterrupted(), "shutdown interrupts remain visible to the caller");
      assertFalse(fetcher.lock.isLocked());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void theReactiveMinimumDelaySeparatesCycles() throws InterruptedException {
    final var rpc = new RecordingRpc();
    rpc.interruptOnCall = 2;
    final var first = key(1);
    final var second = key(2);
    rpc.universe.put(first, account(first, 42L, new byte[]{1}));
    rpc.universe.put(second, account(second, 43L, new byte[]{2}));
    final var fetcher = AccountFetcher.createFetcher(Duration.ofMillis(150), true, createCaller(rpc), Set.of());
    // each delivery is timed on the loop thread, so the gap measured between the two
    // cycles is the loop's own, whatever the test thread's scheduling
    final long[] servedAt = new long[2];
    final var firstServed = new CountDownLatch(1);
    final var consumer = new RecordingConsumer() {
      @Override
      public void accept(final List<AccountInfo<byte[]>> accounts,
                         final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
        servedAt[Math.min(received.size(), 1)] = System.nanoTime();
        super.accept(accounts, accountMap);
        firstServed.countDown();
      }
    };
    // queued before the loop starts, so the first cycle runs at once instead of after a
    // minimum delay of its own
    fetcher.queue(List.of(first), consumer);

    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "account-fetcher");
    worker.start();
    try {
      assertTrue(firstServed.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the first batch was never fetched");
      // the minimum delay is the only timed wait after a served cycle: once the worker is
      // in it, the next batch's signal arrives mid-delay and must not cut it short
      awaitWithin("the minimum delay after the first cycle", () -> worker.getState() == Thread.State.TIMED_WAITING);
      queueBeside(fetcher, () -> fetcher.queue(List.of(second), consumer));
      assertExitsWithin(worker, "the second cycle never ran");
      assertRanCleanly(run);
    } finally {
      stop(fetcher, rpc, worker);
    }
    // a reactive fetcher still honors the minimum delay between cycles
    final long elapsedMillis = (servedAt[1] - servedAt[0]) / 1_000_000L;
    assertTrue(elapsedMillis >= 120, () -> "second cycle ran after only " + elapsedMillis + "ms");
    assertEquals(2, rpc.calls.size());
    assertEquals(2, consumer.received.size());
  }

  @Test
  void aServedUniqueConsumerMayBeQueuedAgain() {
    final var rpc = new RecordingRpc();
    final var present = key(1);
    rpc.universe.put(present, account(present, 42L, new byte[]{1}));
    final var fetcher = createFetcher(rpc, Set.of());
    final var consumer = new RecordingConsumer() {
      @Override
      public void accept(final List<AccountInfo<byte[]>> accounts,
                         final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
        received.add(accountMap);
        if (received.size() == 1) {
          // being served must clear the unique guard, or this re-queue is
          // silently refused and the consumer starves; the keys are covered
          // by the batch in flight, so it is served from the same cycle
          fetcher.priorityQueueUnique(List.of(present), this);
        }
      }
    };
    fetcher.priorityQueueUnique(List.of(present), consumer);

    // on the calling thread like its siblings: the fake interrupts on the one call this
    // test expects, so the loop ends with the cycle that served the consumer, and a
    // re-queue the guard refused -- or one left for a later cycle -- reads as a single
    // delivery here, at once, instead of a worker waited on for a second
    fetcher.run();

    assertEquals(2, consumer.received.size(), "the re-queued unique consumer was not served");
    assertEquals(1, rpc.calls.size());
    assertFalse(((AccountFetcherImpl) fetcher).lock.isLocked());
  }
}
