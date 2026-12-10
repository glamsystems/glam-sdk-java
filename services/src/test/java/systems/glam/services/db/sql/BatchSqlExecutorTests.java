package systems.glam.services.db.sql;

import org.junit.jupiter.api.Test;
import software.sava.services.core.remote.call.Backoff;
import systems.glam.services.LoopHeartbeat;
import systems.glam.services.tests.LogCapture;
import systems.glam.services.tests.RecordingHeartbeat;
import systems.glam.services.tests.Workers;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.junit.jupiter.api.Assertions.*;

/// run() executes on the test thread against proxied JDBC interfaces; the fake
/// interrupts the thread once the last expected batch lands, so the loop exits
/// through its InterruptedException path instead of awaiting new work.
///
/// A mutant that drops that batch, or steps over the interrupt, would leave such a run
/// with no end but the mutation watchdog. So each of these tests runs under
/// `boundedHeartbeat`, which ends a runner left idling so that the test fails on its
/// counts, and the fake fails a runner that spins through it (`FakeJdbc.CALL_BUDGET`).
///
/// The tests that need the runner parked, or that send it through the fill/wait block
/// with work pending (`runToExit`), run it on a thread of its own instead.
/// Every wait there is bounded by the fixture deadline, so a mutant fails an assertion
/// well inside the mutation watchdog's budget, and every thread they start is ended by
/// `stop` in a finally.
final class BatchSqlExecutorTests {

  @Test
  void parseTableNameHandlesEachStatementShape() {
    assertEquals("holdings", BatchSqlExecutorImpl.parseTableName("INSERT INTO holdings (a, b) VALUES (?, ?)"));
    assertEquals("holdings", BatchSqlExecutorImpl.parseTableName("  insert into holdings(a) values(?)"));
    assertEquals("holdings", BatchSqlExecutorImpl.parseTableName("UPDATE holdings SET a = ?"));
    assertEquals("holdings", BatchSqlExecutorImpl.parseTableName("DELETE FROM holdings;"));
    assertEquals("holdings", BatchSqlExecutorImpl.parseTableName("MERGE INTO holdings USING dual"));
    // unrecognized statements fall back to the trimmed statement itself
    assertEquals("SELECT 1", BatchSqlExecutorImpl.parseTableName("  SELECT 1"));
    // a name running to the end of the statement, and a keyword with nothing
    // after it, must both stay within bounds
    assertEquals("holdings", BatchSqlExecutorImpl.parseTableName("UPDATE holdings"));
    assertEquals("", BatchSqlExecutorImpl.parseTableName("INSERT INTO "));
    assertEquals("", BatchSqlExecutorImpl.parseTableName("INSERT INTO"));
  }

  @Test
  void batchExecutionCountSumsAndFails() throws SQLException {
    assertEquals(5, BatchSqlExecutorImpl.batchExecutionCount(new int[]{2, 3}));
    // SUCCESS_NO_INFO counts as one row
    assertEquals(3, BatchSqlExecutorImpl.batchExecutionCount(new int[]{1, Statement.SUCCESS_NO_INFO, 1}));
    assertEquals(0, BatchSqlExecutorImpl.batchExecutionCount(new int[0]));
    final var failure = assertThrows(
        SQLException.class,
        () -> BatchSqlExecutorImpl.batchExecutionCount(new int[]{1, Statement.EXECUTE_FAILED})
    );
    assertTrue(failure.getMessage().contains("statement 1"), failure.getMessage());
  }

  /// Counts commits and executeBatch calls; can fail the first N executions and
  /// interrupts the running thread once `interruptOnExecution` is reached. `onExecution`
  /// runs on the runner's thread with each execution's ordinal before the fake decides
  /// its fate: a producer hooked there can queue into the executor mid-drain. The
  /// `failConnection`th getConnection call (0: never) fails instead of handing out the
  /// connection, so a retry can be made to fail before it reaches a statement.
  private static final class FakeJdbc {

    /// More connections or executions than any test drives.
    static final int CALL_BUDGET = 16;

    /// The budget holds on the thread that built the fake only: there it is the one thing
    /// that can end a runner spinning without a blocking call, whereas a runner on a
    /// thread of its own is ended by its test's bounded waits and `stop`.
    private final Thread testThread = Thread.currentThread();
    int executions;
    int commits;
    int connections;
    int failFirst;
    int failConnection;
    int interruptOnExecution = 1;
    IntConsumer onExecution = execution -> {
    };
    /// The threaded tests' stop switch, set only by `stop` once their assertions are
    /// done; a calling-thread test must never set it. From then on getConnection and
    /// executeBatch throw, so a runner that a mutant left spinning without a blocking
    /// call -- never reading its interrupt -- leaves through run()'s RuntimeException
    /// path instead of outliving the test and spinning on through the next mutant.
    volatile boolean closed;

    private void ensureOpen() {
      if (closed) {
        throw new IllegalStateException("the fixture is closed");
      }
    }

    private void spend(final int calls, final String what) {
      if (calls > CALL_BUDGET && Thread.currentThread() == testThread) {
        throw new AssertionError("the runner is spinning: " + calls + ' ' + what);
      }
    }

    DataSource dataSource() {
      final var preparedStatement = (PreparedStatement) Proxy.newProxyInstance(
          PreparedStatement.class.getClassLoader(),
          new Class<?>[]{PreparedStatement.class},
          (proxy, method, args) -> switch (method.getName()) {
            case "executeBatch" -> {
              ensureOpen();
              spend(++executions, "executions");
              onExecution.accept(executions);
              if (executions >= interruptOnExecution) {
                Thread.currentThread().interrupt();
              }
              if (executions <= failFirst) {
                throw new SQLException("boom", "57P01", 57);
              }
              yield new int[]{1};
            }
            case "close" -> null;
            default -> throw new UnsupportedOperationException(method.getName());
          }
      );
      final var connection = (Connection) Proxy.newProxyInstance(
          Connection.class.getClassLoader(),
          new Class<?>[]{Connection.class},
          (proxy, method, args) -> switch (method.getName()) {
            case "prepareStatement" -> preparedStatement;
            case "commit" -> {
              ++commits;
              yield null;
            }
            case "close" -> null;
            default -> throw new UnsupportedOperationException(method.getName());
          }
      );
      return (DataSource) Proxy.newProxyInstance(
          DataSource.class.getClassLoader(),
          new Class<?>[]{DataSource.class},
          (proxy, method, args) -> switch (method.getName()) {
            case "getConnection" -> {
              ensureOpen();
              spend(++connections, "connections");
              if (connections == failConnection) {
                throw new SQLException("pool exhausted", "08001", 0);
              }
              yield connection;
            }
            default -> throw new UnsupportedOperationException(method.getName());
          }
      );
    }
  }

  private static BatchSqlExecutor<String> createExecutor(final FakeJdbc jdbc,
                                                         final int batchSize,
                                                         final List<String> prepared) {
    return BatchSqlExecutor.create(
        String.class,
        jdbc.dataSource(),
        "INSERT INTO items (v) VALUES (?)",
        batchSize,
        (ps, item) -> {
          prepared.add(item);
          return 1;
        },
        Duration.ZERO,
        Backoff.single(MILLISECONDS, 0)
    );
  }

  private static BatchSqlExecutorImpl<String> createExecutor(final FakeJdbc jdbc,
                                                             final int batchSize,
                                                             final List<String> prepared,
                                                             final Duration batchDelay,
                                                             final LoopHeartbeat heartbeat) {
    return (BatchSqlExecutorImpl<String>) BatchSqlExecutor.create(
        String.class,
        jdbc.dataSource(),
        "INSERT INTO items (v) VALUES (?)",
        batchSize,
        (ps, item) -> {
          prepared.add(item);
          return 1;
        },
        batchDelay,
        Backoff.single(MILLISECONDS, 0),
        heartbeat
    );
  }

  /// The heartbeat of a calling-thread run that is to tick `expectedTicks` times. It
  /// interrupts the runner on the tick after. A runner that a mutant left idling ticks
  /// once per lapsed idle window, so its next wait ends the run after at most one window
  /// more than `expectedTicks`: keep that well inside the mutation watchdog. A test that
  /// passes this asserts the count, so no run that took the extra tick passes.
  private static RecordingHeartbeat boundedHeartbeat(final int expectedTicks) {
    return new RecordingHeartbeat(expectedTicks + 1);
  }

  @Test
  void aSingleCommittedBatchTicksOnce() {
    final var jdbc = new FakeJdbc();
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(1);
    final var executor = createExecutor(jdbc, 3, prepared, Duration.ZERO, heartbeat);
    executor.queue("a");
    executor.queue("b");
    executor.queue("c");

    executor.run();

    // one batch, one commit, one tick -- and nothing extra once the queue is found empty
    assertEquals(List.of("a", "b", "c"), prepared);
    assertEquals(1, jdbc.executions);
    assertEquals(1, jdbc.commits);
    assertEquals(1, heartbeat.ticks());
    assertFalse(executor.lock.isLocked());
  }

  @Test
  void aDrainTicksOncePerCommittedBatch() {
    final var jdbc = new FakeJdbc();
    jdbc.interruptOnExecution = 3;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(3);
    final var executor = createExecutor(jdbc, 2, prepared, Duration.ZERO, heartbeat);
    for (int i = 0; i < 5; ++i) {
      executor.queue("item" + i);
    }

    executor.run();

    // one wake-up drained the whole queue as two full batches and the odd remainder:
    // three commits, three ticks -- the remainder's commit is a cycle like any other
    assertEquals(3, jdbc.executions);
    assertEquals(3, jdbc.commits);
    assertEquals(3, heartbeat.ticks());
    assertFalse(executor.lock.isLocked());
  }

  @Test
  void aProducerThatKeepsTheQueueAheadOfTheRunnerTicksPerCommittedBatch() {
    final var jdbc = new FakeJdbc();
    final int batches = 4;
    jdbc.interruptOnExecution = batches;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(batches);
    final var executor = createExecutor(jdbc, 1, prepared, Duration.ZERO, heartbeat);
    // the producer queues the next item during each execution, before the runner polls
    // again: the queue is never empty while commits keep succeeding, so the runner never
    // returns to its idle wait and a tick taken only there, or only after a drain that
    // ends, would never land
    jdbc.onExecution = execution -> {
      if (execution < batches) {
        executor.queue("item" + execution);
      }
    };
    executor.queue("item0");

    executor.run();

    // every committed batch ticked, and the fake's interrupt then ended the run at the
    // idle wait before any idle window could lapse
    assertEquals(List.of("item0", "item1", "item2", "item3"), prepared);
    assertEquals(batches, jdbc.executions);
    assertEquals(batches, jdbc.commits);
    assertEquals(batches, heartbeat.ticks());
    assertTrue(executor.batchComplete);
    assertFalse(executor.lock.isLocked());
  }

  @Test
  void aFailedBatchStillTicksAfterItsBackoff() {
    final var jdbc = new FakeJdbc();
    jdbc.failFirst = 1;
    jdbc.interruptOnExecution = 2;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(2);
    final var executor = createExecutor(jdbc, 2, prepared, Duration.ZERO, heartbeat);
    executor.queue("a");
    executor.queue("b");

    executor.run();

    // the contained failure ticks once after its backoff (a retrying runner is alive),
    // then the retry's commit ticks once more: two ticks
    assertEquals(List.of("a", "b", "a", "b"), prepared);
    assertEquals(2, jdbc.executions);
    assertEquals(1, jdbc.commits);
    assertEquals(2, heartbeat.ticks());
  }

  /// A committed batch ends the failure streak: the backoff tier is chosen by the count of
  /// consecutive failures since the last commit, so an executor that failed once during an
  /// outage weeks ago does not back off from that outage's tier on its next failure.
  @Test
  void aCommittedBatchResetsTheBackoffTier() {
    final var jdbc = new FakeJdbc();
    jdbc.failFirst = 1;                // execution 1 fails, execution 2 (the retry) commits
    jdbc.interruptOnExecution = 4;     // execution 4 (the second retry) commits, then the loop exits
    final var prepared = new ArrayList<String>();
    final var delays = new ArrayList<Long>();
    final var heartbeat = boundedHeartbeat(4);
    final var backoff = (Backoff) Proxy.newProxyInstance(
        Backoff.class.getClassLoader(),
        new Class<?>[]{Backoff.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "delay" -> {
            delays.add((Long) args[0]);
            yield 0L;
          }
          default -> throw new UnsupportedOperationException(method.getName());
        }
    );
    final var executor = BatchSqlExecutor.create(
        String.class,
        jdbc.dataSource(),
        "INSERT INTO items (v) VALUES (?)",
        1,
        (ps, item) -> {
          prepared.add(item);
          return 1;
        },
        Duration.ZERO,
        backoff,
        heartbeat
    );
    jdbc.onExecution = execution -> {
      if (execution == 2) {
        executor.queue("b");           // arrives while the retry of "a" is executing
      } else if (execution == 3) {
        jdbc.failFirst = 3;            // the first attempt at "b" fails too
      }
    };
    executor.queue("a");

    executor.run();

    assertEquals(List.of("a", "a", "b", "b"), prepared);
    assertEquals(2, jdbc.commits);
    assertEquals(List.of(1L, 1L), delays, "the second failure follows a commit, so it backs off from the first tier again");
    assertEquals(4, heartbeat.ticks());
  }

  @Test
  void aCycleCutShortInItsBackoffDoesNotTick() {
    final var jdbc = new FakeJdbc();
    jdbc.failFirst = 1;
    jdbc.interruptOnExecution = 1;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(0);
    final var executor = createExecutor(jdbc, 2, prepared, Duration.ZERO, heartbeat);
    executor.queue("a");
    executor.queue("b");

    executor.run();

    // the interrupt lands in the backoff sleep, ahead of the failure's tick: nothing
    // committed and nothing was slept through, so nothing ticked
    assertEquals(1, jdbc.executions);
    assertEquals(0, heartbeat.ticks());
  }

  /// The idle-window seam: a one-millisecond window so the idle tests wait out
  /// windows, not the production floor.
  private static BatchSqlExecutorImpl<String> createIdleExecutor(final FakeJdbc jdbc,
                                                                 final int batchSize,
                                                                 final List<String> prepared,
                                                                 final LoopHeartbeat heartbeat) {
    return new BatchSqlExecutorImpl<>(
        String.class,
        jdbc.dataSource(),
        "INSERT INTO items (v) VALUES (?)",
        batchSize,
        (ps, item) -> {
          prepared.add(item);
          return 1;
        },
        Duration.ofMillis(1),
        MILLISECONDS.toNanos(1),
        Backoff.single(MILLISECONDS, 0),
        heartbeat
    );
  }

  /// Joins a thread that is expected to end on its own, failing once the fixture deadline
  /// passes. Ending a thread that did not is `stop`'s job, in the test's finally.
  private static void assertExits(final Thread thread, final String expectation) throws InterruptedException {
    thread.join(Workers.FIXTURE_DEADLINE_MILLIS);
    assertFalse(thread.isAlive(), expectation);
  }

  /// Ends every thread a threaded test started, whatever a mutant left it doing, so
  /// nothing leaks into the next test or the next mutant. An interrupt alone reaches
  /// neither shape that never blocks: a runner spinning without a blocking call never
  /// reads it, and a waiter whose await() was removed spins on the open batch holding the
  /// lock, which leaves a signalled runner in an uninterruptible reacquire. So the fake is
  /// closed first, the batch is marked complete, and any hold a mutant leaked onto the
  /// test thread is handed back; only then is each thread interrupted, and all of them are
  /// joined against one fixture deadline. Cleanup only: it runs after the assertions.
  private static void stop(final FakeJdbc jdbc,
                           final BatchSqlExecutorImpl<?> executor,
                           final Thread... threads) throws InterruptedException {
    jdbc.closed = true;
    executor.batchComplete = true;
    while (executor.lock.isHeldByCurrentThread()) {
      executor.lock.unlock();
    }
    for (final var thread : threads) {
      thread.interrupt();
    }
    final long deadline = System.nanoTime() + MILLISECONDS.toNanos(Workers.FIXTURE_DEADLINE_MILLIS);
    for (final var thread : threads) {
      final long remainingMillis = NANOSECONDS.toMillis(deadline - System.nanoTime());
      if (remainingMillis > 0) {
        thread.join(remainingMillis);
      }
    }
  }

  /// Joins a runner that is expected to end on its own and fails on what its run() threw. A
  /// thread that dies of that throw has exited like one whose loop returned, and on the
  /// calling thread the throw would have failed the test: so every runner on a thread of
  /// its own is a task that keeps it, read here once the join has shown the thread ended.
  private static void assertExitsCleanly(final Thread worker,
                                         final FutureTask<?> run,
                                         final String expectation) throws InterruptedException {
    assertExits(worker, expectation);
    assertDoesNotThrow(() -> run.get(), "run() threw");
  }

  /// Runs the loop on a thread of its own and fails unless it ends by itself. For a test
  /// whose runner enters the fill/wait block with fewer than a batch pending and no
  /// interrupt raised yet: a mutant can hold it there without a tick or a call on the
  /// fake, so nothing could end that run on the calling thread.
  private static void runToExit(final FakeJdbc jdbc,
                                final BatchSqlExecutorImpl<?> executor,
                                final String expectation) throws InterruptedException {
    final var run = new FutureTask<Void>(executor::run, null);
    final var worker = new Thread(run, "batch-sql-runner");
    worker.start();
    try {
      assertExitsCleanly(worker, run, expectation);
    } finally {
      stop(jdbc, executor, worker);
    }
  }

  @Test
  void theIdleWindowIsTheBatchDelayFlooredAtTheProductionFloor() {
    final var jdbc = new FakeJdbc();
    final var prepared = new ArrayList<String>();
    // a flush hint below the floor would spin the idle loop: the floor wins
    final var hinted = createExecutor(jdbc, 2, prepared, Duration.ofMillis(1), LoopHeartbeat.NONE);
    assertEquals(BatchSqlExecutorImpl.IDLE_TICK_FLOOR_NANOS, hinted.idleTickNanos);
    assertEquals(MILLISECONDS.toNanos(100), hinted.idleTickNanos);
    // a pacing delay above it is the idle cadence as configured
    final var paced = createExecutor(jdbc, 2, prepared, Duration.ofMillis(250), LoopHeartbeat.NONE);
    assertEquals(MILLISECONDS.toNanos(250), paced.idleTickNanos);
  }

  @Test
  void anIdleRunnerTicksOncePerLapsedWindow() throws InterruptedException {
    final var jdbc = new FakeJdbc();
    final var prepared = new ArrayList<String>();
    // the heartbeat interrupts the runner on its third idle tick: the re-armed
    // window then throws instead of parking, and run() exits on its own
    final var heartbeat = new RecordingHeartbeat(3);
    final var executor = createIdleExecutor(jdbc, 2, prepared, heartbeat);

    final var run = new FutureTask<Void>(executor::run, null);
    final var worker = new Thread(run, "batch-sql-idle-runner");
    worker.start();
    final boolean batchComplete;
    try {
      assertExitsCleanly(worker, run, "an idle runner must keep ticking on its window and honour the interrupt");
      // read before stop(), which forces the flag for its own cleanup
      batchComplete = executor.batchComplete;
    } finally {
      stop(jdbc, executor, worker);
    }

    // nothing was ever queued: every tick was an idle window, no statement ran
    assertEquals(3, heartbeat.ticks());
    assertEquals(0, jdbc.executions);
    assertTrue(prepared.isEmpty());
    assertTrue(batchComplete, "an idle runner leaves no batch open");
    assertFalse(executor.lock.isLocked());
  }

  @Test
  void workArrivingWhileParkedTicksOnlyForItsDrain() throws InterruptedException {
    final var jdbc = new FakeJdbc();
    final var prepared = new ArrayList<String>();
    final var ticks = new AtomicInteger();
    final var parked = new CountDownLatch(1);
    // an idle tick is taken under the executor's lock, so once it lands the runner
    // holds the lock until it re-arms its window and parks: the lock is the seam
    final var executor = createIdleExecutor(jdbc, 1, prepared, () -> {
      ticks.incrementAndGet();
      parked.countDown();
    });

    final var run = new FutureTask<Void>(executor::run, null);
    final var worker = new Thread(run, "batch-sql-runner");
    worker.start();
    try {
      assertTrue(parked.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the idle runner never ticked");
      final int idleTicks;
      assertTrue(executor.lock.tryLock(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the ticking runner never released the lock");
      try {
        // holding the lock the runner is inside its timed wait, so this count is
        // stable and the item lands before that wait's own emptiness check
        idleTicks = ticks.get();
        executor.queue("a");
      } finally {
        executor.lock.unlock();
      }
      assertExitsCleanly(worker, run, "the queued item must wake the runner, which then exits on the fake's interrupt");

      // the wake-up that found work is not an idle window: only the drain ticked
      assertEquals(List.of("a"), prepared);
      assertEquals(1, jdbc.executions);
      assertEquals(idleTicks + 1, ticks.get());
      assertFalse(executor.lock.isLocked());
    } finally {
      stop(jdbc, executor, worker);
    }
  }

  @Test
  void executesAFullBatchAndCommits() throws InterruptedException {
    final var jdbc = new FakeJdbc();
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(1);
    final var executor = createExecutor(jdbc, 3, prepared, Duration.ZERO, heartbeat);
    executor.queue("a");
    executor.queue("b");
    executor.queue("c");

    try (final var log = LogCapture.attach(BatchSqlExecutor.class.getName())) {
      executor.run();
      // a completed batch reports what it wrote
      log.assertLogged("Inserted");
      // a clean interrupt exit is not an error; the lock discipline held
      assertTrue(log.messages().stream().noneMatch(m -> m.contains("Unexpected error")),
          () -> String.join("\n", log.messages()));
    }

    assertEquals(List.of("a", "b", "c"), prepared);
    // the run loop hands the lock back on the way out
    assertFalse(executor.lock.isLocked());
    assertEquals(1, jdbc.executions);
    assertEquals(1, jdbc.commits);
    assertEquals(1, heartbeat.ticks());
    // the queue drained fully, so the completion latch is already open
    Thread.interrupted();
    executor.awaitBatchComplete();
  }

  @Test
  void flushesTheRemainderAsAFinalSubBatch() {
    final var jdbc = new FakeJdbc();
    jdbc.interruptOnExecution = 3;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(3);
    final var executor = createExecutor(jdbc, 2, prepared, Duration.ZERO, heartbeat);
    for (int i = 0; i < 5; ++i) {
      executor.queue("item" + i);
    }

    try (final var log = LogCapture.attach(BatchSqlExecutor.class.getName())) {
      executor.run();
      // the odd remainder reports its own insert
      log.assertLogged("1 out of 1");
    }

    assertEquals(List.of("item0", "item1", "item2", "item3", "item4"), prepared);
    assertFalse(executor.lock.isLocked());
    // two full batches plus the odd remainder
    assertEquals(3, jdbc.executions);
    assertEquals(3, jdbc.commits);
    assertEquals(3, heartbeat.ticks());
  }

  @Test
  void interruptionDuringBackoffCancelsTheRetry() {
    final var jdbc = new FakeJdbc();
    jdbc.failFirst = 1;
    jdbc.interruptOnExecution = 1;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(0);
    final var executor = createExecutor(jdbc, 2, prepared, Duration.ZERO, heartbeat);
    executor.queue("a");
    executor.queue("b");

    executor.run();

    // the backoff sleep is where a pending interrupt cancels the retry;
    // skipping it would re-execute the failed batch before exiting
    assertEquals(List.of("a", "b"), prepared);
    assertEquals(1, jdbc.executions);
    assertEquals(0, jdbc.commits);
    assertEquals(0, heartbeat.ticks());
  }

  @Test
  void aSubBatchSizeItemQueuedUpFrontIsFlushed() throws InterruptedException {
    final var jdbc = new FakeJdbc();
    final var prepared = new ArrayList<String>();
    final var executor = (BatchSqlExecutorImpl<String>) createExecutor(jdbc, 2, prepared);
    executor.queue("a");

    // fewer items than a batch at loop entry: the runner must pass through the
    // delay window and flush, not treat the non-empty queue as drained
    runToExit(jdbc, executor, "the runner never flushed the sub-batch-size item");
    assertEquals(List.of("a"), prepared);
    assertEquals(1, jdbc.executions);
    assertEquals(1, jdbc.commits);
  }

  /// Polls for progress no synchronous reader exposes -- another thread reaching its
  /// park -- and fails once the fixture deadline passes, so a condition that never comes
  /// fails here, well inside the mutation watchdog's budget.
  private static void awaitTrue(final String what, final BooleanSupplier condition) throws InterruptedException {
    final long deadline = System.nanoTime() + MILLISECONDS.toNanos(Workers.FIXTURE_DEADLINE_MILLIS);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() - deadline < 0, () -> "timed out awaiting " + what);
      //noinspection BusyWait
      Thread.sleep(1L);
    }
  }

  @Test
  void queueSignalsWakeTheRunnerAndCompletionWakesWaiters() throws InterruptedException {
    final var jdbc = new FakeJdbc();
    final var prepared = new ArrayList<String>();
    // a long delay window: a lost or misrouted signal leaves the runner parked for 30s,
    // so only the signal itself can move it in time
    final var executor = (BatchSqlExecutorImpl<String>) BatchSqlExecutor.create(
        String.class,
        jdbc.dataSource(),
        "INSERT INTO items (v) VALUES (?)",
        2,
        (ps, item) -> {
          prepared.add(item);
          return 1;
        },
        Duration.ofSeconds(30),
        Backoff.single(MILLISECONDS, 0)
    );

    final var sizeAtRelease = new AtomicInteger(-1);
    final var waiterFailure = new AtomicReference<Throwable>();
    // a runner that ended holding the lock would leave the signalled waiter queued for it
    // for good, out of an interrupt's reach: it hands its holds back and reports them
    final var leakedHolds = new AtomicInteger();
    final var run = new FutureTask<Void>(() -> {
      try {
        executor.run();
      } finally {
        leakedHolds.set(executor.lock.getHoldCount());
        while (executor.lock.isHeldByCurrentThread()) {
          executor.lock.unlock();
        }
      }
    }, null);
    final var worker = new Thread(run, "batch-sql-runner");
    final var waiter = new Thread(() -> {
      try {
        executor.awaitBatchComplete();
        sizeAtRelease.set(prepared.size());
      } catch (final InterruptedException | RuntimeException e) {
        waiterFailure.set(e);
      }
    }, "batch-complete-waiter");
    worker.start();
    try {
      // the runner parks awaiting the first item -- a timed park, since an idle
      // runner re-arms its window to keep its heartbeat ticking
      awaitTrue("runner parked on an empty queue",
          () -> !worker.isAlive() || (executor.batchComplete && worker.getState() == Thread.State.TIMED_WAITING));
      assertTrue(worker.isAlive(), "the runner ended before it parked on the empty queue");

      // while the test holds the lock, a signalled runner can only be queued to reacquire
      // it, so each signal below is read synchronously instead of raced against the runner
      assertTrue(executor.lock.tryLock(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the parked runner kept the lock");
      try {
        // the first item must signal the start window
        executor.queue("a");
        assertTrue(executor.lock.hasQueuedThread(worker), "the first item never signalled the runner's start window");
      } finally {
        executor.lock.unlock();
      }
      // woken, the runner opens the batch and parks in its window for the batch to fill
      awaitTrue("the runner parked in its batch window",
          () -> !worker.isAlive() || (!executor.batchComplete && worker.getState() == Thread.State.TIMED_WAITING));
      assertTrue(worker.isAlive(), "the woken runner flushed its lone item instead of waiting in its batch window");

      // a waiter arriving while the batch is open must block until completion: parked on
      // the completion condition, so waiting yet not queued for the lock
      waiter.start();
      awaitTrue("the waiter parked",
          () -> !waiter.isAlive() || (waiter.getState() == Thread.State.WAITING && !executor.lock.hasQueuedThread(waiter)));
      assertTrue(waiter.isAlive(), () -> "the waiter left the open batch "
          + (waiterFailure.get() == null ? "by returning" : "on " + waiterFailure.get()));

      assertTrue(executor.lock.tryLock(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the parked waiter kept the lock");
      try {
        // filling the batch must signal the delay window, not wait out the 30s
        executor.queue("b");
        assertTrue(executor.lock.hasQueuedThread(worker), "filling the batch never signalled the runner's batch window");
      } finally {
        executor.lock.unlock();
      }

      assertExitsCleanly(worker, run, "the signalled runner must drain its full batch and exit on the fake's interrupt");
      assertEquals(0, leakedHolds.get(), "the runner ended holding the lock");
      assertExits(waiter, "completion never signalled the waiter");
      assertNull(waiterFailure.get());
      // the waiter was only released once the batch had fully executed
      assertEquals(2, sizeAtRelease.get());
      assertEquals(List.of("a", "b"), prepared);
      assertEquals(1, jdbc.executions);
      assertEquals(1, jdbc.commits);
      assertFalse(executor.lock.isLocked());
    } finally {
      stop(jdbc, executor, worker, waiter);
    }
  }

  @Test
  void aFailedMultiRowBatchRequeuesEveryItem() throws InterruptedException {
    final var jdbc = new FakeJdbc();
    jdbc.failFirst = 1;
    jdbc.interruptOnExecution = 2;
    final var prepared = new ArrayList<String>();
    // each item expands to two rows: the row count reaches the batch size
    // after two items, and a failure must requeue both of them
    final var executor = (BatchSqlExecutorImpl<String>) BatchSqlExecutor.create(
        String.class,
        jdbc.dataSource(),
        "INSERT INTO items (v) VALUES (?)",
        4,
        (ps, item) -> {
          prepared.add(item);
          return 2;
        },
        Duration.ZERO,
        Backoff.single(MILLISECONDS, 0)
    );
    executor.queue("a");
    executor.queue("b");
    executor.queue("c");

    runToExit(jdbc, executor, "the runner never retried the failed batch and flushed the remainder");

    // the failed two-item batch is retried whole, then the remainder flushes
    assertEquals(List.of("a", "b", "a", "b", "c"), prepared);
    assertEquals(3, jdbc.executions);
    assertEquals(2, jdbc.commits);
  }

  @Test
  void zeroRowItemsStillFlushWithoutOverflowingTheBatch() {
    final var jdbc = new FakeJdbc();
    jdbc.interruptOnExecution = 2;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(2);
    // a preparer may add no rows for an item (e.g. filtered out); more items
    // than the batch size must still cycle through without overflowing batch[]
    final var executor = BatchSqlExecutor.create(
        String.class,
        jdbc.dataSource(),
        "INSERT INTO items (v) VALUES (?)",
        2,
        (ps, item) -> {
          prepared.add(item);
          return 0;
        },
        Duration.ZERO,
        Backoff.single(MILLISECONDS, 0),
        heartbeat
    );
    executor.queue("a");
    executor.queue("b");
    executor.queue("c");

    try (final var log = LogCapture.attach(BatchSqlExecutor.class.getName())) {
      executor.run();
      assertTrue(log.messages().stream().noneMatch(m -> m.contains("Unexpected error")),
          () -> String.join("\n", log.messages()));
    }
    assertEquals(List.of("a", "b", "c"), prepared);
    assertEquals(2, jdbc.executions);
    assertEquals(2, heartbeat.ticks());
  }

  @Test
  void anUnexpectedRuntimeErrorIsLoggedAndEndsTheRun() {
    final var badDataSource = (DataSource) Proxy.newProxyInstance(
        DataSource.class.getClassLoader(),
        new Class<?>[]{DataSource.class},
        (proxy, method, args) -> {
          throw new IllegalStateException("pool torn down");
        }
    );
    final var heartbeat = boundedHeartbeat(0);
    final var executor = BatchSqlExecutor.create(
        String.class,
        badDataSource,
        "INSERT INTO items (v) VALUES (?)",
        2,
        (ps, item) -> 1,
        Duration.ZERO,
        Backoff.single(MILLISECONDS, 0),
        heartbeat
    );
    executor.queue("a");
    executor.queue("b");

    try (final var log = LogCapture.attach(BatchSqlExecutor.class.getName())) {
      // the loop must not leak the runtime error to the executing thread,
      // and the death of the run loop must never be silent
      assertDoesNotThrow(executor::run);
      log.assertLogged("Unexpected error executing batch.");
    }
    assertEquals(0, heartbeat.ticks());
  }

  @Test
  void requeuesTheFailedBatchInOrderAndRetries() {
    final var jdbc = new FakeJdbc();
    jdbc.failFirst = 1;
    jdbc.interruptOnExecution = 2;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(2);
    final var executor = createExecutor(jdbc, 2, prepared, Duration.ZERO, heartbeat);
    executor.queue("a");
    executor.queue("b");

    try (final var log = LogCapture.attach(BatchSqlExecutor.class.getName())) {
      executor.run();
      // the failure is reported with its SQL state and attempt count,
      // never swallowed silently
      log.assertLogged("Failed 1 times");
      log.assertLogged("57P01");
    }

    // the failed batch is prepared again, oldest first
    assertEquals(List.of("a", "b", "a", "b"), prepared);
    assertEquals(2, jdbc.executions);
    // only the successful execution commits
    assertEquals(1, jdbc.commits);
    assertEquals(2, heartbeat.ticks());
  }

  @Test
  void aConnectionFailureAfterARequeuedFullBatchDoesNotRequeueItAgain() {
    final var jdbc = new FakeJdbc();
    // the full batch fails, is requeued, then the retry's getConnection fails before any
    // statement: that failure has nothing in flight to hand back
    jdbc.failFirst = 1;
    jdbc.failConnection = 2;
    jdbc.interruptOnExecution = 2;
    final var prepared = new ArrayList<String>();
    final var heartbeat = boundedHeartbeat(3);
    final var executor = createExecutor(jdbc, 2, prepared, Duration.ZERO, heartbeat);
    executor.queue("a");
    executor.queue("b");

    try (final var log = LogCapture.attach(BatchSqlExecutor.class.getName())) {
      executor.run();
      log.assertLogged("Failed 2 times");
      assertTrue(log.messages().stream().noneMatch(m -> m.contains("Unexpected error")),
          () -> String.join("\n", log.messages()));
    }

    // the batch is written exactly once after its single requeue, not a second copy of
    // it from the connection failure
    assertEquals(List.of("a", "b", "a", "b"), prepared);
    assertEquals(3, jdbc.connections);
    assertEquals(2, jdbc.executions);
    assertEquals(1, jdbc.commits);
    // the two contained failures each ticked after their backoff, then the commit
    assertEquals(3, heartbeat.ticks());
    assertFalse(executor.lock.isLocked());
  }

  @Test
  void aConnectionFailureAfterARequeuedRemainderKeepsTheRunnerAlive() throws InterruptedException {
    final var jdbc = new FakeJdbc();
    // a sub-batch-size remainder fails and is requeued; the runner then passes through
    // the fill/wait block, which clears batch[], before the retry's getConnection fails
    jdbc.failFirst = 1;
    jdbc.failConnection = 2;
    jdbc.interruptOnExecution = 2;
    final var prepared = new ArrayList<String>();
    final var heartbeat = new RecordingHeartbeat();
    final var executor = createExecutor(jdbc, 2, prepared, Duration.ZERO, heartbeat);
    executor.queue("a");

    try (final var log = LogCapture.attach(BatchSqlExecutor.class.getName())) {
      runToExit(jdbc, executor, "the runner never retried the requeued remainder");
      log.assertLogged("Failed 2 times");
      // requeueing the cleared slots would push a null into the deque and end the run
      assertTrue(log.messages().stream().noneMatch(m -> m.contains("Unexpected error")),
          () -> String.join("\n", log.messages()));
    }

    assertEquals(List.of("a", "a"), prepared);
    assertEquals(3, jdbc.connections);
    assertEquals(2, jdbc.executions);
    assertEquals(1, jdbc.commits);
    assertEquals(3, heartbeat.ticks());
    assertFalse(executor.lock.isLocked());
  }
}
