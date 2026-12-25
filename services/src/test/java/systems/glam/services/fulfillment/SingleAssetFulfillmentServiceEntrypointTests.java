package systems.glam.services.fulfillment;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.core.accounts.meta.AccountMeta;
import software.sava.core.accounts.sysvar.Clock;
import software.sava.core.tx.Instruction;
import software.sava.rpc.json.http.response.LatestBlockHash;
import software.sava.rpc.json.http.ws.SolanaRpcWebsocket;
import software.sava.services.core.net.http.NotifyClient;
import software.sava.services.solana.epoch.EpochInfoService;
import software.sava.services.solana.transactions.TransactionResult;
import software.sava.services.solana.transactions.TxMonitorService;
import software.sava.services.solana.websocket.WebSocketManager;
import systems.glam.sdk.GlamAccounts;
import systems.glam.sdk.Protocol;
import systems.glam.sdk.StateAccountClient;
import systems.glam.sdk.idl.programs.glam.mint.gen.GlamMintConstants;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.*;
import systems.glam.services.tests.LogCapture;
import systems.glam.services.tests.RpcCallers;
import systems.glam.services.tests.UnsentTransactions;
import systems.glam.services.tests.Workers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Level;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.*;

final class SingleAssetFulfillmentServiceEntrypointTests {

  @Test
  void dryRunDefaultsOff() {
    assertFalse(SingleAssetFulfillmentServiceEntrypoint.DRY_RUN);
  }

  /// The switch is read under the module's name or, on the class path, whose module has none, the
  /// package's.
  @Test
  void dryRunIsKeyedByTheModuleOrOnTheClassPathByThePackage() {
    final var packageName = SingleAssetFulfillmentServiceEntrypoint.class.getPackageName();
    assertEquals(
        "java.base.dry_run",
        SingleAssetFulfillmentServiceEntrypoint.dryRunKey(Object.class.getModule(), packageName)
    );
    assertEquals(
        "systems.glam.services.fulfillment.dry_run",
        SingleAssetFulfillmentServiceEntrypoint.dryRunKey(ClassLoader.getSystemClassLoader().getUnnamedModule(), packageName)
    );
  }

  /// Processes one instruction with the service of a dry or a real run, which is given everything a
  /// send takes.
  private static TransactionResult process(final boolean dryRun,
                                           final UnsentTransactions transactions) throws InterruptedException {
    final var txMonitorService = (TxMonitorService) Proxy.newProxyInstance(
        TxMonitorService.class.getClassLoader(),
        new Class<?>[]{TxMonitorService.class},
        (_, method, _) -> {
          if (method.getName().equals("stopped")) {
            return false;
          }
          throw new AssertionError("nothing is sent, but the monitor's " + method.getName() + " was called");
        }
    );
    final var instruction = Instruction.createInstruction(
        AccountMeta.createInvoked(STATE_KEY), List.of(AccountMeta.createRead(OWNER)), new byte[]{1}
    );
    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var rpcCaller = RpcCallers.answering(executor, (method, _) -> {
            assertEquals("getLatestBlockHash", method);
            return new LatestBlockHash(null, STATE_KEY.toBase58(), 8_642L);
          }
      );
      return SingleAssetFulfillmentServiceEntrypoint.instructionService(
          dryRun, rpcCaller, transactions.processor, null, null, txMonitorService
      ).processInstructions(List.of(instruction), BigDecimal.valueOf(42_000), 3, "test");
    }
  }

  @Test
  void aDryRunNeitherSignsNorSends() throws InterruptedException {
    final var transactions = UnsentTransactions.simulating(FEE_PAYER);
    final var result = process(true, transactions);
    assertNull(result.error());
    assertNull(result.sig());
    assertEquals(List.of("simulateAndEstimate"), transactions.calls);
  }

  @Test
  void aRealRunSends() {
    final var transactions = UnsentTransactions.simulating(FEE_PAYER);
    assertThrows(AssertionError.class, () -> process(false, transactions));
    assertEquals("signAndSendTx", transactions.calls.getLast());
  }

  private static final PublicKey FEE_PAYER =
      PublicKey.fromBase58Encoded("F1oQY1jbdiJyxxeeuMBF2NsUckboyWo6TSXNqzJbrhxs");
  private static final PublicKey STATE_KEY =
      PublicKey.fromBase58Encoded("9fkan2jCsS7Xq3fLqgxgZT5pDCbj2MhQ5MAoEKSHrcAT");
  private static final PublicKey DELEGATE =
      PublicKey.fromBase58Encoded("EMou4Rxje9ddgFubx92Grg3doP2vvKrxJiGdyiv6jxQY");
  private static final PublicKey OWNER =
      PublicKey.fromBase58Encoded("yuru1ARL4bcmSFpufUCdCrF4joamZRui9CawdgE4ZCW");
  private static final long NOW = 1_650_000_000L;

  private static StateAccountClient stateClient(
      final DelegateAcl... delegateAcls) {
    final var name = Arrays.copyOf(
        "Fulfill".getBytes(US_ASCII),
        StateAccount.NAME_LEN
    );
    final var stateAccount = new StateAccount(
        STATE_KEY,
        StateAccount.DISCRIMINATOR,
        AccountType.TokenizedVault,
        true,
        DELEGATE, OWNER,
        new byte[StateAccount.PORTFOLIO_MANAGER_NAME_LEN],
        new CreatedModel(new byte[8], FEE_PAYER, 1_650_000_000L),
        DELEGATE, 9, 0,
        name,
        0L, 0L,
        GlamAccounts.MAIN_NET.mintPDA(STATE_KEY, 0).publicKey(),
        new PublicKey[0],
        new IntegrationAcl[0],
        delegateAcls,
        new PublicKey[0],
        new PricedProtocol[0],
        new EngineField[0][]
    );
    return StateAccountClient.createClient(stateAccount, FEE_PAYER);
  }

  private static DelegateAcl fulfillGrant(final long expiresAt) {
    return new DelegateAcl(
        DELEGATE,
        new IntegrationPermissions[]{
            new IntegrationPermissions(
                GlamAccounts.MAIN_NET.mintIntegrationProgram(),
                new ProtocolPermissions[]{
                    new ProtocolPermissions(Protocol.MINT.protocolBitFlag(), GlamMintConstants.PROTO_MINT_PERM_FULFILL)
                }
            )
        },
        expiresAt
    );
  }

  /// The permission gate is what stands between a misconfigured delegate and
  /// a fulfillment run loop that fails on every transaction: misses must be
  /// reported, not just refused. Logged, and paged too, since main exits on
  /// them for a supervisor that reruns the bootstrap for as long as the
  /// misconfiguration lasts; the page is awaited before that exit.
  @Test
  void delegatePermissionsAreValidatedAndMissesAreNeverSilent() {
    final var mintProgram = GlamAccounts.MAIN_NET.mintIntegrationProgram();
    final long fulfill = GlamMintConstants.PROTO_MINT_PERM_FULFILL;
    final var required = Map.of(mintProgram, Protocol.MINT.permissions(fulfill));
    final var clock = new Clock(SolanaAccounts.MAIN_NET.clockSysVar(), 130_000_000L, NOW - 100_000L, 300L, 301L, NOW);

    final var pages = new ArrayList<String>();
    final NotifyClient notifyClient = msg -> {
      pages.add(msg);
      // a post that has failed already: the await of the page is seen in the log, without a wait
      return List.of(CompletableFuture.failedFuture(new IllegalStateException("the webhook refused the post")));
    };

    final var loggerName = SingleAssetFulfillmentServiceEntrypoint.class.getName();
    // a missing state account is fatal and says so, in the log and in a page awaited before the exit
    try (final var log = LogCapture.attach(loggerName)) {
      assertFalse(SingleAssetFulfillmentServiceEntrypoint.validateDelegatePermissions(required, DELEGATE, null, clock, notifyClient));
      // the refusal is an ERROR record of its own, not only the text of the page's delivery record
      assertTrue(log.messages().contains("Glam account does not exist, exiting."), () -> log.messages().toString());
      log.assertLogged(Level.SEVERE, "Glam account does not exist");
      log.assertLogged(Level.SEVERE, "The page may not have been delivered: Glam account does not exist, exiting.");
    }
    assertEquals(List.of("Glam account does not exist, exiting."), pages);
    pages.clear();

    // a delegate without the fulfill grant, or whose grant expires right now, is refused and
    // named, in the log and in the page
    final var refusal = "Service key " + DELEGATE + " holds no unexpired grant of the required permissions.";
    for (final var refused : List.of(
        new DelegateAcl(DELEGATE, new IntegrationPermissions[0], Long.MAX_VALUE),
        fulfillGrant(NOW)
    )) {
      final var client = stateClient(refused);
      try (final var log = LogCapture.attach(loggerName)) {
        assertFalse(SingleAssetFulfillmentServiceEntrypoint.validateDelegatePermissions(required, DELEGATE, client, clock, notifyClient));
        assertTrue(log.messages().contains(refusal), () -> log.messages().toString());
        log.assertLogged(Level.SEVERE, refusal);
        log.assertLogged(Level.SEVERE, "The page may not have been delivered: " + refusal);
      }
      assertEquals(List.of(refusal), pages);
      pages.clear();
    }

    // a granted delegate, and the state owner without an entry, pass without noise or a page
    try (final var log = LogCapture.attach(loggerName)) {
      assertTrue(SingleAssetFulfillmentServiceEntrypoint.validateDelegatePermissions(required, DELEGATE, stateClient(fulfillGrant(NOW + 1)), clock, notifyClient));
      assertTrue(SingleAssetFulfillmentServiceEntrypoint.validateDelegatePermissions(required, OWNER, stateClient(), clock, notifyClient));
      assertTrue(log.messages().isEmpty(), () -> log.messages().toString());
    }
    assertTrue(pages.isEmpty(), pages::toString);
  }

  private static final String LOGGER_NAME = SingleAssetFulfillmentServiceEntrypoint.class.getName();

  /// A call budget for the connection-check stub. The monitor loop checks once per 3 s pacing
  /// wait, so each test here sees a single call. A loop that lost its pacing, or kept going after
  /// the worker ended, where the wait on its finished future returns at once, would spin on the
  /// stub, where nothing is interruptible, so past the budget the stub throws: that ends the loop
  /// instead of leaving it spinning into the next test or the next mutant.
  private static final int CONNECTION_CHECK_BUDGET = 10;

  /// A websocket manager that counts its connection checks, throwing past the budget, and counts
  /// `closed` down when it is closed.
  private static WebSocketManager webSocketManager(final AtomicInteger connectionChecks, final CountDownLatch closed) {
    return webSocketManager(connectionChecks, closed, false);
  }

  /// `closedItself` is what the manager answers to `closed()`.
  private static WebSocketManager webSocketManager(final AtomicInteger connectionChecks,
                                                   final CountDownLatch closed,
                                                   final boolean closedItself) {
    return (WebSocketManager) Proxy.newProxyInstance(
        WebSocketManager.class.getClassLoader(),
        new Class<?>[]{WebSocketManager.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "checkConnection" -> {
            if (connectionChecks.incrementAndGet() > CONNECTION_CHECK_BUDGET) {
              throw new IllegalStateException("the monitor loop is spinning on checkConnection");
            }
            yield null;
          }
          case "closed" -> closedItself;
          case "close" -> {
            closed.countDown();
            yield null;
          }
          default -> throw new UnsupportedOperationException(method.getName());
        }
    );
  }

  /// An epoch service whose run() is `body`.
  private static EpochInfoService epochInfoService(final Runnable body) {
    return (EpochInfoService) Proxy.newProxyInstance(
        EpochInfoService.class.getClassLoader(),
        new Class<?>[]{EpochInfoService.class},
        (proxy, method, args) -> {
          if (method.getName().equals("run")) {
            body.run();
            return null;
          }
          throw new UnsupportedOperationException(method.getName());
        }
    );
  }

  /// A transaction monitor whose run(Executor) hands `loop` to the executor it is given, where the
  /// real monitor starts its loops: `loop` running proves that executor live.
  private static TxMonitorService txMonitorService(final Runnable loop) {
    return (TxMonitorService) Proxy.newProxyInstance(
        TxMonitorService.class.getClassLoader(),
        new Class<?>[]{TxMonitorService.class},
        (proxy, method, args) -> {
          if (method.getName().equals("run") && args != null && args.length == 1) {
            ((Executor) args[0]).execute(loop);
            return null;
          }
          throw new UnsupportedOperationException(method.getName());
        }
    );
  }

  /// A fulfillment service whose run() is `body`; nothing here subscribes it.
  private static FulfillmentService fulfillmentService(final Runnable body) {
    return new FulfillmentService() {
      @Override
      public void run() {
        body.run();
      }

      @Override
      public void subscribe(final SolanaRpcWebsocket websocket) {
        throw new UnsupportedOperationException();
      }
    };
  }

  /// Blocks until this thread is interrupted, as a live service loop does, then counts
  /// `interrupted` down: the latch it waits on is never counted down, so only an interrupt ends
  /// the wait. Each caller runs on the entrypoint's pool, which run() interrupts on its way out
  /// without awaiting it, so a test reads `interrupted` with a bounded await, never at once.
  private static void awaitInterrupt(final CountDownLatch interrupted) {
    try {
      new CountDownLatch(1).await();
    } catch (final InterruptedException e) {
      interrupted.countDown();
    }
  }

  /// Returns once the monitor loop parks in its pacing wait, the timed wait on the fulfillment
  /// worker's future. run() takes no timed wait before it, so the runner's first TIMED_WAITING is
  /// that wait itself.
  private static void awaitPacingWait(final Thread runner,
                                      final AtomicInteger connectionChecks) throws InterruptedException {
    final long deadline = System.nanoTime() + MILLISECONDS.toNanos(Workers.FIXTURE_DEADLINE_MILLIS);
    while (runner.getState() != Thread.State.TIMED_WAITING) {
      assertTrue(runner.isAlive(),
          () -> "the monitor loop ended without pausing, after " + connectionChecks.get() + " connection checks"
      );
      assertTrue(System.nanoTime() < deadline, "the monitor loop never paused between connection checks");
      //noinspection BusyWait
      Thread.sleep(1L);
    }
  }

  @Test
  void runExecutesTheServicesAndMonitorsTheConnectionUntilInterrupted() throws InterruptedException {
    final var connectionChecks = new AtomicInteger();
    final var closed = new CountDownLatch(1);
    final var webSocketManager = webSocketManager(connectionChecks, closed);

    final var epochServiceRan = new CountDownLatch(1);
    final var epochInfoService = epochInfoService(epochServiceRan::countDown);

    // a live worker, as the real one is until its loop fails: only an interrupt ends it here
    final var fulfillmentServiceRan = new CountDownLatch(1);
    final var fulfillmentServiceInterrupted = new CountDownLatch(1);
    final var fulfillmentService = fulfillmentService(() -> {
      fulfillmentServiceRan.countDown();
      awaitInterrupt(fulfillmentServiceInterrupted);
    });

    // the monitor is started through its own run(Executor), which must receive a live executor
    // of the entrypoint's: the stub proves it by running a task on what it was given
    final var monitorRan = new CountDownLatch(1);
    final var txMonitorService = txMonitorService(monitorRan::countDown);

    final var entrypoint = new SingleAssetFulfillmentServiceEntrypoint(
        webSocketManager, epochInfoService, txMonitorService, fulfillmentService
    );
    assertSame(webSocketManager, entrypoint.webSocketManager());
    assertSame(epochInfoService, entrypoint.epochInfoService());
    assertSame(txMonitorService, entrypoint.txMonitorService());
    assertSame(fulfillmentService, entrypoint.fulfillmentService());

    // an exception escaping run() is recorded rather than printed: an unmutated run ends on
    // the interrupt and lets none escape
    final var escaped = new AtomicReference<Throwable>();
    final var runner = new Thread(entrypoint::run, "fulfillment-entrypoint");
    runner.setUncaughtExceptionHandler((thread, ex) -> escaped.set(ex));
    try (final var log = LogCapture.attach(LOGGER_NAME)) {
      runner.start();
      try {
        assertTrue(epochServiceRan.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
            "the epoch service was never executed"
        );
        assertTrue(monitorRan.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
            "the transaction monitor was never started on the entrypoint's executor"
        );
        assertTrue(fulfillmentServiceRan.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
            "the fulfillment service was never executed"
        );

        // the loop paces itself: one connection check, then its wait on the live worker. Without
        // the check it parks having checked nothing; without the wait it spins into the budget
        awaitPacingWait(runner, connectionChecks);
        assertEquals(1, connectionChecks.get(), "the monitor loop must check the connection once, then pause");

        runner.interrupt();
        Workers.joinWithin(runner, "the monitor loop must exit on interrupt");
        // the runner has terminated, so its finally has run: it closed the websocket manager on
        // its own thread, and interrupted the worker on the pool's, which it does not await
        assertTrue(fulfillmentServiceInterrupted.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
            "an interrupt of run() must interrupt the fulfillment worker too"
        );
        assertEquals(0L, closed.getCount(), "the websocket manager was not closed on exit");
        // the interrupt ended the first pause, so no second check ever ran
        assertEquals(1, connectionChecks.get(), "the interrupt must end the loop inside its first pause");
        assertNull(escaped.get(), "run() must end on the interrupt, not on an exception");
        // an interrupt is a shutdown, not the worker's end: it ends the loop quietly
        assertTrue(log.messages().isEmpty(), () -> log.messages().toString());
      } finally {
        runner.interrupt();
        runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
      }
    }
  }

  /// Runs an entrypoint over `fulfillmentService`, whose run() ends by itself, and over an epoch
  /// service and a monitor that, like the real loops, end only on an interrupt. Then asserts what
  /// every end of the worker must leave: run() returned with no interrupt sent, within the fixture
  /// deadline, and let no exception escape; the epoch service and the monitor were interrupted,
  /// which ends their loops; the websocket manager was closed.
  private static void runUntilTheFulfillmentServiceEnds(final FulfillmentService fulfillmentService) throws InterruptedException {
    final var closed = new CountDownLatch(1);
    final var webSocketManager = webSocketManager(new AtomicInteger(), closed);
    final var epochServiceInterrupted = new CountDownLatch(1);
    final var epochInfoService = epochInfoService(() -> awaitInterrupt(epochServiceInterrupted));
    final var monitorInterrupted = new CountDownLatch(1);
    final var txMonitorService = txMonitorService(() -> awaitInterrupt(monitorInterrupted));
    final var entrypoint = new SingleAssetFulfillmentServiceEntrypoint(
        webSocketManager, epochInfoService, txMonitorService, fulfillmentService
    );

    final var escaped = new AtomicReference<Throwable>();
    final var runner = new Thread(entrypoint::run, "fulfillment-entrypoint");
    runner.setUncaughtExceptionHandler((thread, ex) -> escaped.set(ex));
    runner.start();
    try {
      // nothing interrupts the runner before this join: the worker's end alone must end run()
      Workers.joinWithin(runner, "run() must return by itself once the fulfillment service has ended");
      assertNull(escaped.get(), "run() must return, not throw, once the fulfillment service has ended");
      // the runner has terminated, so its finally has run: it closed the websocket manager on its
      // own thread, and interrupted the loops on the pool's, which it does not await
      assertTrue(epochServiceInterrupted.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
          "the epoch service must be interrupted once the fulfillment service has ended"
      );
      assertTrue(monitorInterrupted.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
          "the transaction monitor must be interrupted once the fulfillment service has ended"
      );
      assertEquals(0L, closed.getCount(), "the websocket manager was not closed on exit");
    } finally {
      runner.interrupt();
      runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
    }
  }

  /// The worker's loop ends for good (as when the transaction monitor has stopped, which never
  /// restarts), so its end is the service's: run() returns by itself, for main to exit the
  /// process for a supervisor to restart, and says so at ERROR, pointing at the record that names
  /// the failure, since a worker that returns has logged it itself.
  @Test
  void runReturnsOnceTheFulfillmentServiceEnds() throws InterruptedException {
    try (final var log = LogCapture.attach(LOGGER_NAME)) {
      // BaseFulfillmentService.run returns once its loop has failed
      runUntilTheFulfillmentServiceEnds(fulfillmentService(() -> {
      }));
      log.assertLogged(Level.SEVERE,
          "The fulfillment service has ended, exiting for a supervisor to restart the process; the worker's own record names what ended it."
      );
    }
  }

  /// Nothing reopens a manager that closed itself, so the service would miss every websocket update
  /// from then on without a word. It says so and runs on: its fetches still find every change.
  @Test
  void aClosedWebSocketManagerIsReportedAndTheServiceRunsOn() throws InterruptedException {
    final var connectionChecks = new AtomicInteger();
    final var workerInterrupted = new CountDownLatch(1);
    final var entrypoint = new SingleAssetFulfillmentServiceEntrypoint(
        webSocketManager(connectionChecks, new CountDownLatch(1), true),
        epochInfoService(() -> {
        }),
        txMonitorService(() -> {
        }),
        fulfillmentService(() -> awaitInterrupt(workerInterrupted))
    );
    final var runner = new Thread(entrypoint::run, "fulfillment-entrypoint");
    try (final var log = LogCapture.attach(LOGGER_NAME)) {
      runner.start();
      try {
        awaitPacingWait(runner, connectionChecks);
        log.assertLogged(Level.SEVERE, "The websocket manager is closed");
        assertEquals(1L, workerInterrupted.getCount(), "the fulfillment service must run on");
      } finally {
        runner.interrupt();
        runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
      }
    }
  }

  @Test
  void aClosedWebSocketManagerIsReportedOnce() {
    final var connectionChecks = new AtomicInteger();
    final var open = new SingleAssetFulfillmentServiceEntrypoint.WebSocketCheck(
        webSocketManager(connectionChecks, new CountDownLatch(1), false)
    );
    final var closed = new SingleAssetFulfillmentServiceEntrypoint.WebSocketCheck(
        webSocketManager(connectionChecks, new CountDownLatch(1), true)
    );
    try (final var log = LogCapture.attach(LOGGER_NAME)) {
      open.run();
      assertTrue(log.messages().isEmpty(), () -> log.messages().toString());
      closed.run();
      closed.run();
      assertEquals(1, log.messages().size(), () -> log.messages().toString());
    }
    assertEquals(3, connectionChecks.get(), "every pass checks the connection");
  }

  /// A loop that swallows its interrupt (as ravina's epoch loop could before 25.8.0, when its
  /// balanced call rethrew the interrupt wrapped without restoring the flag and the loop backed
  /// off and retried; any loop a deployment adds may) must not hold run() once the worker has
  /// ended: run() interrupts it and returns without awaiting it, and main exits the process. The
  /// stub here catches its interrupt and blocks again, on a latch only this test's finally
  /// releases.
  @Test
  void runReturnsOnceTheFulfillmentServiceEndsThoughALoopSwallowsItsInterrupt() throws InterruptedException {
    final var closed = new CountDownLatch(1);
    final var webSocketManager = webSocketManager(new AtomicInteger(), closed);
    final var release = new CountDownLatch(1);
    final var epochServiceRunning = new CountDownLatch(1);
    final var epochServiceSwallowed = new CountDownLatch(1);
    final var epochServiceEnded = new CountDownLatch(1);
    final var epochInfoService = epochInfoService(() -> {
      epochServiceRunning.countDown();
      try {
        for (; ; ) {
          try {
            release.await();
            return;
          } catch (final InterruptedException swallowed) {
            epochServiceSwallowed.countDown();
          }
        }
      } finally {
        epochServiceEnded.countDown();
      }
    });
    final var monitorInterrupted = new CountDownLatch(1);
    final var txMonitorService = txMonitorService(() -> awaitInterrupt(monitorInterrupted));
    // the worker ends once the epoch loop is running, so that the interrupt reaches a live loop;
    // it takes no deadline of its own, which would end it though that loop never started
    final var fulfillmentService = fulfillmentService(() -> {
      try {
        epochServiceRunning.await();
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    final var entrypoint = new SingleAssetFulfillmentServiceEntrypoint(
        webSocketManager, epochInfoService, txMonitorService, fulfillmentService
    );

    final var escaped = new AtomicReference<Throwable>();
    final var runner = new Thread(entrypoint::run, "fulfillment-entrypoint");
    runner.setUncaughtExceptionHandler((thread, ex) -> escaped.set(ex));
    try (final var log = LogCapture.attach(LOGGER_NAME)) {
      runner.start();
      try {
        assertTrue(epochServiceRunning.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
            "the epoch service was never executed"
        );
        // nothing interrupts the runner before this join, and nothing ends the epoch loop
        Workers.joinWithin(runner, "run() must return once the fulfillment service has ended, without awaiting a loop that swallowed its interrupt");
        assertNull(escaped.get(), "run() must return, not throw, once the fulfillment service has ended");
        assertTrue(epochServiceSwallowed.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
            "run() must still interrupt the epoch service on its way out"
        );
        assertEquals(1L, epochServiceEnded.getCount(), "the epoch loop must still be running after run() returned");
        assertTrue(monitorInterrupted.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
            "the transaction monitor must be interrupted once the fulfillment service has ended"
        );
        assertEquals(0L, closed.getCount(), "the websocket manager was not closed on exit");
        log.assertLogged(Level.SEVERE, "The fulfillment service has ended, exiting for a supervisor to restart the process");
      } finally {
        // ends the epoch loop, and with it the pool's last thread; under a run() that awaits the
        // pool this is also what lets the runner end, after the failed join above
        release.countDown();
        runner.interrupt();
        runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
        // a loop that never started has no end to wait for
        if (epochServiceRunning.getCount() == 0L) {
          epochServiceEnded.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS);
        }
      }
    }
  }

  /// A worker that throws ends run() the same way, and the log names the failure itself, not
  /// the ExecutionException its future wraps it in.
  @Test
  void runReturnsOnceTheFulfillmentServiceFailsAndLogsTheFailure() throws InterruptedException {
    final var failure = new IllegalStateException("the stub fulfillment worker failed");
    try (final var log = LogCapture.attach(LOGGER_NAME)) {
      runUntilTheFulfillmentServiceEnds(fulfillmentService(() -> {
        throw failure;
      }));
      log.assertLogged(Level.SEVERE,
          "The fulfillment service failed, exiting for a supervisor to restart the process: " + failure
      );
    }
  }

  /// What a launch did: the statuses it exited with and, as they stood at that exit, the log and
  /// whether the executor every service runs on had been closed.
  private static final class Launch implements AutoCloseable {

    final LogCapture log = LogCapture.attach(LOGGER_NAME);
    final ExecutorService taskExecutor = Executors.newVirtualThreadPerTaskExecutor();
    final List<Integer> exits = new ArrayList<>();
    final List<String> loggedAtExit = new ArrayList<>();
    boolean closedAtExit;

    void run(final boolean dryRun,
             final Supplier<HttpClient> httpClientFactory,
             final SingleAssetFulfillmentServiceEntrypoint.ServiceFactory serviceFactory) {
      SingleAssetFulfillmentServiceEntrypoint.launch(dryRun, taskExecutor, httpClientFactory, serviceFactory, status -> {
            exits.add(status);
            loggedAtExit.addAll(log.messages());
            closedAtExit = taskExecutor.isShutdown();
          }
      );
      // System.exit would not have returned; past the stand-in only the closes are left
      assertTrue(taskExecutor.isShutdown(), "the executor is closed on every path");
    }

    void run(final SingleAssetFulfillmentServiceEntrypoint.ServiceFactory serviceFactory) {
      run(false, HttpClient::newHttpClient, serviceFactory);
    }

    @Override
    public void close() {
      log.close();
    }
  }

  /// A refusal to start has logged and paged itself, so the launch only exits, non-zero for a
  /// supervisor to restart the process, and before a close that might wait on what is still running.
  @Test
  void aServiceThatRefusesToStartExitsNonZero() {
    try (final var launch = new Launch()) {
      final var httpClient = HttpClient.newHttpClient();
      launch.run(false, () -> httpClient, (taskExecutor, serviceHttpClient, wsHttpClient, dryRun) -> {
            assertSame(launch.taskExecutor, taskExecutor);
            assertSame(httpClient, serviceHttpClient);
            assertNotSame(httpClient, wsHttpClient);
            assertFalse(dryRun);
            return null;
          }
      );
      assertEquals(List.of(1), launch.exits);
      assertFalse(launch.closedAtExit);
      assertEquals(List.of(), launch.log.messages());
    }
  }

  @Test
  void aDryRunIsAnnouncedAndHandedToTheService() {
    try (final var launch = new Launch()) {
      final var dryRuns = new ArrayList<Boolean>();
      launch.run(true, HttpClient::newHttpClient, (_, _, _, dryRun) -> {
            dryRuns.add(dryRun);
            return null;
          }
      );
      assertEquals(List.of(true), dryRuns);
      launch.log.assertLogged(Level.WARNING, "DRY RUN ENABLED");
      assertEquals(List.of(1), launch.exits);
    }
  }

  @Test
  void aServiceThatFailsIsLoggedAndExitsNonZero() throws InterruptedException {
    final var fulfillmentServiceRan = new CountDownLatch(1);
    final var webSocketManager = (WebSocketManager) Proxy.newProxyInstance(
        WebSocketManager.class.getClassLoader(),
        new Class<?>[]{WebSocketManager.class},
        (_, method, _) -> {
          if (method.getName().equals("checkConnection")) {
            throw new IllegalStateException("the stub connection check failed");
          }
          return null;
        }
    );
    try (final var launch = new Launch()) {
      launch.run((_, _, _, _) -> new SingleAssetFulfillmentServiceEntrypoint(
          webSocketManager,
          epochInfoService(() -> {
          }),
          txMonitorService(() -> {
          }),
          fulfillmentService(fulfillmentServiceRan::countDown)
      ));
      assertTrue(fulfillmentServiceRan.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the service was never run");
      assertEquals(List.of(1), launch.exits);
      assertFalse(launch.closedAtExit);
      assertEquals(List.of("Unexpected service failure."), launch.loggedAtExit);
      launch.log.assertLogged(Level.SEVERE, "Unexpected service failure.");
    }
  }

  @Test
  void anInterruptDuringStartupIsAQuietShutdown() {
    try (final var launch = new Launch()) {
      launch.run((_, _, _, _) -> {
        throw new InterruptedException("a shutdown");
      });
      assertEquals(List.of(), launch.exits);
      assertEquals(List.of(), launch.log.messages());
    }
  }

  @Test
  void aResourceThatCannotBeBuiltIsLoggedAndExitsNonZero() {
    try (final var launch = new Launch()) {
      launch.run(
          false,
          () -> {
            throw new UncheckedIOException(new IOException("a TLS misconfiguration"));
          },
          (_, _, _, _) -> fail("nothing can be started without the client")
      );
      assertEquals(List.of(1), launch.exits);
      assertTrue(launch.closedAtExit);
      assertEquals(List.of("Unexpected service failure."), launch.loggedAtExit);
      launch.log.assertLogged(Level.SEVERE, "Unexpected service failure.");
    }
  }
}
