package systems.glam.services.fulfillment;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.core.accounts.sysvar.Clock;
import software.sava.core.accounts.token.TokenAccount;
import software.sava.core.encoding.ByteUtil;
import software.sava.core.tx.Instruction;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.rpc.json.http.response.Context;
import software.sava.services.core.net.http.NotifyClient;
import software.sava.services.solana.remote.call.RpcCaller;
import systems.glam.sdk.GlamAccounts;
import systems.glam.sdk.StateAccountClient;
import systems.glam.sdk.idl.programs.glam.mint.gen.types.PendingRequest;
import systems.glam.sdk.idl.programs.glam.mint.gen.types.RequestQueue;
import systems.glam.sdk.idl.programs.glam.mint.gen.types.RequestType;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.*;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.TimeUnit;
import systems.glam.services.execution.DryRunInstructionService;
import systems.glam.services.execution.ExecutionServiceContext;
import systems.glam.services.execution.InstructionProcessor;
import systems.glam.services.fulfillment.accounting.RedemptionSummary;
import systems.glam.services.mints.MintContext;
import systems.glam.services.tests.LogCapture;
import systems.glam.services.tests.StrictJson;
import systems.glam.services.tests.UnsentTransactions;
import systems.glam.services.tests.Workers;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static software.sava.core.accounts.PublicKey.fromBase58Encoded;

final class SingleAssetFulfillmentServiceTests {

  private static final PublicKey FEE_PAYER = fromBase58Encoded("F1oQY1jbdiJyxxeeuMBF2NsUckboyWo6TSXNqzJbrhxs");
  private static final PublicKey STATE_KEY = fromBase58Encoded("9fkan2jCsS7Xq3fLqgxgZT5pDCbj2MhQ5MAoEKSHrcAT");
  private static final PublicKey BASE_ASSET_MINT = fromBase58Encoded("So11111111111111111111111111111111111111112");
  private static final SolanaAccounts SOLANA = SolanaAccounts.MAIN_NET;
  private static final GlamAccounts GLAM = GlamAccounts.MAIN_NET_STAGING;
  private static final PublicKey MINT_PDA = GLAM.mintPDA(STATE_KEY, 0).publicKey();
  private static final PublicKey REQUEST_QUEUE_KEY = GLAM.requestQueuePDA(MINT_PDA).publicKey();

  private static final String LOGGER_NAME = FulfillmentService.class.getName();

  private static byte[] fixLength(final String value) {
    return Arrays.copyOf(value.getBytes(US_ASCII), StateAccount.NAME_LEN);
  }

  private static NotifyAndSettle notifyAndSettle(final NoticePeriodType redeemType,
                                                 final TimeUnit timeUnit,
                                                 final long redeemNoticePeriod) {
    return new NotifyAndSettle(
        ValuationModel.Continuous, false,
        NoticePeriodType.Hard, 11L, 12L, 13L,
        redeemType, redeemNoticePeriod, 22L, 23L,
        timeUnit, new byte[NotifyAndSettle.PADDING_LEN]
    );
  }

  private static StateAccountClient stateClient(final NoticePeriodType redeemType,
                                                final TimeUnit timeUnit,
                                                final long redeemNoticePeriod) {
    return stateClient(redeemType, timeUnit, redeemNoticePeriod, MINT_PDA);
  }

  private static StateAccountClient stateClient(final NoticePeriodType redeemType,
                                                final TimeUnit timeUnit,
                                                final long redeemNoticePeriod,
                                                final PublicKey mintKey) {
    return stateClient(redeemType, timeUnit, redeemNoticePeriod, mintKey, "Test Vault");
  }

  private static StateAccountClient stateClient(final NoticePeriodType redeemType,
                                                final TimeUnit timeUnit,
                                                final long redeemNoticePeriod,
                                                final PublicKey mintKey,
                                                final String name) {
    final var stateAccount = new StateAccount(
        STATE_KEY,
        StateAccount.DISCRIMINATOR,
        AccountType.TokenizedVault,
        true,
        fromBase58Encoded("EMou4Rxje9ddgFubx92Grg3doP2vvKrxJiGdyiv6jxQY"),
        fromBase58Encoded("yuru1ARL4bcmSFpufUCdCrF4joamZRui9CawdgE4ZCW"),
        fixLength("pm"),
        new CreatedModel(new byte[8], FEE_PAYER, 1_650_000_000L),
        BASE_ASSET_MINT,
        9,
        0,
        fixLength(name),
        0L,
        0L,
        mintKey,
        new PublicKey[]{BASE_ASSET_MINT},
        new IntegrationAcl[0],
        new DelegateAcl[0],
        new PublicKey[]{FEE_PAYER},
        new PricedProtocol[0],
        new EngineField[][]{{
            new EngineField(EngineFieldName.NotifyAndSettle, new EngineFieldValue.NotifyAndSettle(
                notifyAndSettle(redeemType, timeUnit, redeemNoticePeriod)
            )
            )
        }}
    );
    final var accountClient = systems.glam.sdk.GlamAccountClient.createClient(SOLANA, GLAM, FEE_PAYER, STATE_KEY);
    return StateAccountClient.createClient(stateAccount, accountClient);
  }

  /// The scripted service context: rpc accounts served from a map, the
  /// fee-payer script doubles as the run-loop exit (an empty script throws).
  private static final class ScriptedContext implements ExecutionServiceContext {

    static final class StopRun extends RuntimeException {
    }

    /// Every page posted through [#notifyClient], which the loop reaches only to page its own end.
    final List<String> pages = new CopyOnWriteArrayList<>();
    /// Records each page and answers no posts; a test that needs other answers replaces it
    /// before the loop runs.
    NotifyClient notifyClient = msg -> {
      pages.add(msg);
      return List.of();
    };
    /// What a fetch throws from the RPC call itself in place of an answer, the way ravina's
    /// balanced call rethrows an interrupt of the fetch; null for a fetch that answers.
    RuntimeException fetchFailure;
    final Map<PublicKey, AccountInfo<byte[]>> accounts = new HashMap<>();
    final ArrayDeque<Boolean> feePayerLow = new ArrayDeque<>();
    /// Interrupts the loop's thread as it reads the fee payer's balance, after the fetch: a low
    /// balance then takes the interrupt into the wait.
    boolean interruptOnFeePayerRead;
    final ArrayDeque<Boolean> processResults = new ArrayDeque<>();
    /// Processes each batch once it is recorded, in place of the scripted results; null for those.
    InstructionProcessor instructionProcessor;
    final List<String> processedContexts = new ArrayList<>();
    final List<List<Instruction>> processedBatches = new ArrayList<>();
    final List<Long> backoffs = new ArrayList<>();
    final long minDelayNanos;
    final long maxDelayNanos;
    Clock clock;
    long medianMillisPerSlot = 400;
    int fetches = 0;
    private final RpcCaller rpcCaller;

    ScriptedContext(final long minDelayNanos, final long maxDelayNanos) {
      this.minDelayNanos = minDelayNanos;
      this.maxDelayNanos = maxDelayNanos;
      final var client = (software.sava.rpc.json.http.client.SolanaRpcClient) java.lang.reflect.Proxy.newProxyInstance(
          software.sava.rpc.json.http.client.SolanaRpcClient.class.getClassLoader(),
          new Class<?>[]{software.sava.rpc.json.http.client.SolanaRpcClient.class},
          (proxy, method, args) -> {
            if (method.getName().equals("getAccounts")) {
              ++fetches;
              if (fetchFailure != null) {
                throw fetchFailure;
              }
              @SuppressWarnings("unchecked") final var keys = (List<PublicKey>) args[0];
              final var response = new ArrayList<AccountInfo<byte[]>>(keys.size());
              for (final var key : keys) {
                response.add(accounts.get(key));
              }
              return java.util.concurrent.CompletableFuture.completedFuture(response);
            }
            throw new UnsupportedOperationException(method.getName());
          }
      );
      final var resetDuration = java.time.Duration.ofSeconds(1);
      final var config = new software.sava.services.core.request_capacity.CapacityConfig(
          0, 1_000, resetDuration, 8, resetDuration, resetDuration, resetDuration, resetDuration);
      final var monitor = config.createMonitor("test", NoopTracker::new);
      final var item = software.sava.services.core.remote.load_balance.BalancedItem.createItem(
          client, monitor, software.sava.services.core.remote.call.Backoff.single(MILLISECONDS, 0));
      this.rpcCaller = new RpcCaller(
          java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor(),
          software.sava.services.core.remote.load_balance.LoadBalancer.createBalancer(item),
          software.sava.services.solana.remote.call.CallWeights.createDefault()
      );
    }

    @Override
    public long minCheckStateDelayNanos() {
      return minDelayNanos;
    }

    @Override
    public long maxCheckStateDelayNanos() {
      return maxDelayNanos;
    }

    @Override
    public Clock clock(final Map<PublicKey, AccountInfo<byte[]>> accountsNeededMap) {
      return clock;
    }

    @Override
    public boolean feePayerBalanceLow() {
      if (feePayerLow.isEmpty()) {
        throw new StopRun();
      }
      if (interruptOnFeePayerRead) {
        Thread.currentThread().interrupt();
      }
      return feePayerLow.removeFirst();
    }

    @Override
    public RpcCaller rpcCaller() {
      return rpcCaller;
    }

    @Override
    public software.sava.services.solana.epoch.EpochInfoService epochInfoService() {
      throw new UnsupportedOperationException();
    }

    /// The loop sends its instructions through [#processInstructions] and pages its own end through
    /// [#notifyClient], so it never reaches the processor itself.
    @Override
    public InstructionProcessor instructionProcessor() {
      throw new UnsupportedOperationException();
    }

    @Override
    public NotifyClient notifyClient() {
      return notifyClient;
    }

    @Override
    public long medianMillisPerSlot() {
      return medianMillisPerSlot;
    }

    @Override
    public boolean processInstructions(final String logContext,
                                       final List<Instruction> instructions) throws InterruptedException {
      processedContexts.add(logContext);
      processedBatches.add(List.copyOf(instructions));
      return instructionProcessor == null
          ? processResults.removeFirst()
          : instructionProcessor.processInstructions(logContext, instructions);
    }

    @Override
    public void backoff(final long failureCount) {
      backoffs.add(failureCount);
    }
  }

  private static final class NoopTracker extends software.sava.services.core.request_capacity.trackers.RootErrorTracker<software.sava.rpc.json.http.client.SolanaRpcClient, byte[]> {

    NoopTracker(final software.sava.services.core.request_capacity.CapacityState capacityState) {
      super(capacityState);
    }

    @Override
    protected boolean isServerError(final software.sava.rpc.json.http.client.SolanaRpcClient response) {
      return false;
    }

    @Override
    protected boolean isRequestError(final software.sava.rpc.json.http.client.SolanaRpcClient response) {
      return false;
    }

    @Override
    protected boolean isRateLimited(final software.sava.rpc.json.http.client.SolanaRpcClient response) {
      return false;
    }

    @Override
    protected boolean updateGroupedErrorResponseCount(final long now,
                                                      final software.sava.rpc.json.http.client.SolanaRpcClient response,
                                                      final byte[] body) {
      return false;
    }

    @Override
    protected void logResponse(final software.sava.rpc.json.http.client.SolanaRpcClient response, final byte[] body) {
    }
  }

  // --- fixtures -------------------------------------------------------------

  private static AccountInfo<byte[]> account(final PublicKey key,
                                             final long slot,
                                             final PublicKey owner,
                                             final byte[] data) {
    return new AccountInfo<>(key, new Context(slot, null), false, 0, owner, java.math.BigInteger.ZERO, 0, data);
  }

  private static PendingRequest pending(final int userId,
                                        final long shares,
                                        final long createdAt) {
    final byte[] userBytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    userBytes[0] = (byte) userId;
    return new PendingRequest(
        PublicKey.createPubKey(userBytes), shares, 0L, createdAt, 0L, 0, RequestType.Redemption,
        new byte[PendingRequest.RESERVED_LEN]
    );
  }

  private static byte[] queueData(final PendingRequest... requests) {
    final var queue = new RequestQueue(
        REQUEST_QUEUE_KEY, RequestQueue.DISCRIMINATOR,
        MINT_PDA, STATE_KEY,
        false, false,
        requests
    );
    final byte[] data = new byte[queue.l()];
    queue.write(data, 0);
    return data;
  }

  private static byte[] mintData(final long supply, final int decimals) {
    final var mint = new software.sava.idl.clients.spl.token.gen.types.Mint(
        MINT_PDA, null, supply, decimals, true, null
    );
    final byte[] data = new byte[software.sava.idl.clients.spl.token.gen.types.Mint.BYTES];
    mint.write(data, 0);
    return data;
  }

  private static byte[] tokenAccountData(final PublicKey mint, final long amount) {
    final byte[] data = new byte[TokenAccount.BYTES];
    mint.write(data, TokenAccount.MINT_OFFSET);
    ByteUtil.putInt64LE(data, TokenAccount.AMOUNT_OFFSET, amount);
    return data;
  }

  private record Harness(SingleAssetFulfillmentService service,
                         ScriptedContext ctx,
                         StateAccountClient stateClient,
                         PublicKey ataKey,
                         MintContext vaultMintContext,
                         MintContext baseAssetMintContext) {

    void serveAccounts(final long slot, final long mintSupply, final Long ataAmount, final byte[] queueData) {
      ctx.accounts.put(MINT_PDA, account(MINT_PDA, slot, SOLANA.tokenProgram(), mintData(mintSupply, 6)));
      if (ataAmount != null) {
        ctx.accounts.put(ataKey, account(ataKey, slot, SOLANA.tokenProgram(), tokenAccountData(BASE_ASSET_MINT, ataAmount)));
      }
      ctx.accounts.put(REQUEST_QUEUE_KEY, account(REQUEST_QUEUE_KEY, slot, GLAM.mintProgram(), queueData));
    }
  }

  private static Harness harness(final NoticePeriodType redeemType,
                                 final TimeUnit timeUnit,
                                 final long noticePeriod,
                                 final boolean softRedeem,
                                 final long minDelayMillis,
                                 final long maxDelayMillis) {
    final var ctx = new ScriptedContext(MILLISECONDS.toNanos(minDelayMillis), MILLISECONDS.toNanos(maxDelayMillis));
    return harness(redeemType, timeUnit, noticePeriod, softRedeem, ctx);
  }

  private static Harness harness(final NoticePeriodType redeemType,
                                 final TimeUnit timeUnit,
                                 final long noticePeriod,
                                 final boolean softRedeem,
                                 final ScriptedContext ctx) {
    return harness(softRedeem, ctx, stateClient(redeemType, timeUnit, noticePeriod));
  }

  private static Harness harness(final boolean softRedeem,
                                 final ScriptedContext ctx,
                                 final StateAccountClient stateClient) {
    final var vaultMintContext = MintContext.createContext(SOLANA, MINT_PDA, 6, SOLANA.tokenProgram());
    final var baseAssetMintContext = MintContext.createContext(SOLANA, BASE_ASSET_MINT, 9, SOLANA.tokenProgram());
    final var service = (SingleAssetFulfillmentService) FulfillmentService.createSingleAssetService(
        ctx, softRedeem, stateClient, vaultMintContext, baseAssetMintContext
    );
    final var ataKey = baseAssetMintContext.ata(
        SOLANA.associatedTokenAccountProgram(),
        stateClient.accountClient().vaultAccounts().vaultPublicKey()
    );
    return new Harness(service, ctx, stateClient, ataKey, vaultMintContext, baseAssetMintContext);
  }

  private static Clock clock(final long slot, final long unixTimestamp) {
    return new Clock(SOLANA.clockSysVar(), slot, 0L, 0L, 0L, unixTimestamp);
  }

  private static void assertSameInstruction(final Instruction expected, final Instruction actual) {
    assertEquals(expected.programId().publicKey(), actual.programId().publicKey());
    assertArrayEquals(expected.copyData(), actual.copyData());
    assertEquals(expected.accounts().size(), actual.accounts().size());
  }

  // --- run-loop behavior ----------------------------------------------------

  @Test
  void aMissingBaseAssetAccountWaitsAndPollsAgain() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.serveAccounts(500L, 1_000_000L, null, queueData());
    harness.ctx.clock = clock(500L, 10_000L);
    harness.ctx.feePayerLow.addAll(List.of(false, false));

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      final long start = System.nanoTime();
      harness.service.run();
      final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
      // two full awaitChange(max) rounds before the script ran out
      assertTrue(elapsedMillis >= 50, () -> "ran only " + elapsedMillis + "ms");
      logs.assertLogged("Waiting for base asset token account");
      // the empty script's StopRun is a failure the loop does not survive: it ends on it, at
      // ERROR, naming it
      logs.assertLogged(Level.SEVERE, "The fulfillment loop has ended: " + ScriptedContext.StopRun.class.getName());
    }
    assertEquals(3, harness.ctx.fetches);
    assertEquals(List.of(), harness.ctx.processedContexts);
    // and pages it, once: which vault's loop ended, that the process exits for a supervisor to
    // restart it, and on what, as the module's one summary of a throwable renders it (StopRun
    // carries no message, so its simple class name alone)
    assertEquals(1, harness.ctx.pages.size(), harness.ctx.pages::toString);
    final var page = harness.ctx.pages.getFirst();
    assertTrue(page.startsWith("The Test Vault fulfillment loop has ended"), page);
    assertTrue(page.contains("the process exits for a supervisor to restart it"), page);
    assertTrue(page.endsWith("Failure: " + ScriptedContext.StopRun.class.getSimpleName()), page);
  }

  /// A share mint with no supply (an account that exists before the first subscription, or every
  /// share redeemed and fulfilled) has no NAV to divide out: the cycle says so and goes on to its
  /// wait and its next fetch, where dividing by the zero supply would end the loop.
  @Test
  void aVaultWithNoSharesOutstandingSkipsTheNavAndCarriesOn() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.serveAccounts(500L, 0L, 2_000_000_000L, queueData());
    harness.ctx.clock = clock(500L, 10_000L);
    harness.ctx.feePayerLow.add(false);

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.run();
      logs.assertLogged(Level.INFO, "Test Vault has no shares outstanding, so it has no NAV to log.");
      assertTrue(logs.messages().stream().noneMatch(m -> m != null && m.contains("\"nav\"")), () -> logs.messages().toString());
      // the loop ended on the script running dry at the second fetch, not on the division
      logs.assertLogged(Level.SEVERE, "The fulfillment loop has ended: " + ScriptedContext.StopRun.class.getName());
      assertTrue(logs.messages().stream().noneMatch(m -> m != null && m.contains(ArithmeticException.class.getName())),
          () -> logs.messages().toString()
      );
    }
    assertEquals(2, harness.ctx.fetches);
    assertEquals(List.of(), harness.ctx.processedContexts);
  }

  @Test
  void aLowFeePayerBalanceSkipsTheVaultEntirely() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.serveAccounts(500L, 1_000_000L, 2_000_000_000L, queueData(pending(1, 40L, 9_000L)));
    harness.ctx.clock = clock(500L, 10_000L);
    harness.ctx.feePayerLow.add(true);

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      final long start = System.nanoTime();
      harness.service.run();
      final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
      assertTrue(elapsedMillis >= 25, () -> "ran only " + elapsedMillis + "ms");
    }
    assertEquals(2, harness.ctx.fetches);
    assertEquals(List.of(), harness.ctx.processedContexts);
  }

  @Test
  void fulfillableRedemptionsAreExecutedAndTheNavIsLogged() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.serveAccounts(500L, 4_000_000L, 2_000_000_000L,
        queueData(pending(1, 40L, 9_000L), pending(2, 10L, 9_950L))
    );
    harness.ctx.clock = clock(500L, 10_000L);
    harness.ctx.feePayerLow.add(false);
    harness.ctx.processResults.add(true);

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      final long start = System.nanoTime();
      harness.service.run();
      final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
      // the redemption maturity wait ran before the script ended the loop
      assertTrue(elapsedMillis >= 25, () -> "ran only " + elapsedMillis + "ms");
      logs.assertLogged("\"name\": \"Test Vault\"");
      logs.assertLogged("\"mintSupply\": 4,");
      logs.assertLogged("\"baseSupply\": 2,");
      logs.assertLogged("\"nav\": \"0.5\"");
    }
    assertEquals(List.of("Test Vault Fulfill Redemptions"), harness.ctx.processedContexts);
    final var batch = harness.ctx.processedBatches.getFirst();
    assertEquals(2, batch.size());
    final var accountClient = harness.stateClient.accountClient();
    assertSameInstruction(accountClient.priceSingleAssetVault(harness.ataKey, true), batch.getFirst());
    assertSameInstruction(
        accountClient.fulfill(BASE_ASSET_MINT, harness.baseAssetMintContext.tokenProgram()),
        batch.getLast()
    );
    assertEquals(List.of(), harness.ctx.backoffs);
  }

  /// The name is free text from the state account.
  @Test
  void theNavIsLoggedAsJsonWhateverTheVaultIsCalled() {
    final var harness = harness(
        false,
        new ScriptedContext(MILLISECONDS.toNanos(5), MILLISECONDS.toNanos(30)),
        stateClient(NoticePeriodType.Hard, TimeUnit.Second, 100L, MINT_PDA, "The \"A\\B\" Vault")
    );
    harness.serveAccounts(500L, 4_000_000L, 2_000_000_000L, queueData());
    harness.ctx.clock = clock(500L, 10_000L);
    harness.ctx.feePayerLow.add(false);

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.run();
      final var nav = logs.messages().stream().filter(m -> m != null && m.startsWith("{")).toList();
      assertEquals(1, nav.size(), () -> logs.messages().toString());
      assertEquals(
          Map.of("name", "\"The \\\"A\\\\B\\\" Vault\"", "mintSupply", "4", "baseSupply", "2", "nav", "\"0.5\""),
          StrictJson.parseObject(nav.getFirst())
      );
    }
  }

  /// A dry run leaves the redemption pending, so every pass finds it again: each simulates it once and
  /// then waits as after a real fulfillment.
  @Test
  void aDryRunWaitsBetweenItsSimulations() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.serveAccounts(500L, 4_000_000L, 2_000_000_000L, queueData(pending(1, 40L, 9_000L)));
    harness.ctx.clock = clock(500L, 10_000L);
    harness.ctx.feePayerLow.addAll(List.of(false, false));
    final var transactions = UnsentTransactions.simulating(FEE_PAYER);
    harness.ctx.instructionProcessor = InstructionProcessor.createProcessor(
        transactions.processor, new DryRunInstructionService(transactions.processor), GLAM,
        BigDecimal.valueOf(42_000), harness.ctx.notifyClient, 1.2, 3
    );

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      final long start = System.nanoTime();
      harness.service.run();
      final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
      assertTrue(elapsedMillis >= 50, () -> "ran only " + elapsedMillis + "ms");
      logs.assertLogged(Level.SEVERE, "The fulfillment loop has ended: " + ScriptedContext.StopRun.class.getName());
    }
    assertEquals(List.of("simulateAndEstimate", "simulateAndEstimate"), transactions.calls);
    assertEquals(List.of(), harness.ctx.backoffs);
  }

  @Test
  void anEmptyQueueSkipsStraightToTheNavLog() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.serveAccounts(500L, 4_000_000L, 2_000_000_000L, queueData());
    harness.ctx.clock = clock(500L, 10_000L);
    harness.ctx.feePayerLow.add(false);
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.run();
      logs.assertLogged("\"nav\": \"0.5\"");
    }
    assertEquals(List.of(), harness.ctx.processedContexts);
  }

  @Test
  void aFailedFulfillmentBacksOffWithAGrowingCount() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.serveAccounts(500L, 1_000_000L, 2_000_000_000L, queueData(pending(1, 40L, 9_000L)));
    harness.ctx.clock = clock(500L, 10_000L);
    harness.ctx.feePayerLow.addAll(List.of(false, false));
    harness.ctx.processResults.addAll(List.of(false, false));

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.run();
      // the failure return path never reaches the NAV log
      assertTrue(logs.messages().stream().noneMatch(m -> m != null && m.contains("\"nav\"")), () -> logs.messages().toString());
    }
    assertEquals(List.of(1L, 2L), harness.ctx.backoffs);

    // a success after failures resets the count: next failure backs off with 1 again
    final var recovered = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    recovered.serveAccounts(500L, 1_000_000L, 2_000_000_000L, queueData(pending(1, 40L, 9_000L)));
    recovered.ctx.clock = clock(500L, 10_000L);
    recovered.ctx.feePayerLow.addAll(List.of(false, false, false));
    recovered.ctx.processResults.addAll(List.of(false, true, false));
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      recovered.service.run();
    }
    assertEquals(List.of(1L, 1L), recovered.ctx.backoffs);
  }

  // --- the page of the loop's end ---------------------------------------------
  //
  // The entrypoint exits the process as soon as the loop's run() returns, so the page of its end
  // is awaited first. Each harness below runs an empty fee-payer script, which ends the loop at its
  // first check, before any wait of its own: once the page is posted, the runner's next timed wait
  // is the page's await.

  /// Returns once `runner` parks in a timed wait. A runner that ends first fails `expectation` at
  /// once rather than spinning out the deadline.
  private static void awaitTimedWait(final Thread runner, final String expectation) throws InterruptedException {
    final long deadline = System.nanoTime() + MILLISECONDS.toNanos(Workers.FIXTURE_DEADLINE_MILLIS);
    while (runner.getState() != Thread.State.TIMED_WAITING) {
      assertTrue(runner.isAlive(), expectation);
      assertTrue(System.nanoTime() < deadline, "the loop never parked to await the page of its end");
      //noinspection BusyWait
      Thread.sleep(1L);
    }
  }

  /// The post completes only when the test lets it, so run() is parked in its await when the test
  /// looks, and returns once the post completes.
  @Test
  void runAwaitsThePageOfItsEndBeforeItReturns() throws InterruptedException {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    final var post = new CompletableFuture<String>();
    final var posted = new CountDownLatch(1);
    harness.ctx.notifyClient = msg -> {
      harness.ctx.pages.add(msg);
      posted.countDown();
      return List.of(post);
    };
    final var runner = new Thread(harness.service::run, "fulfillment-loop");
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      runner.start();
      try {
        assertTrue(posted.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the loop's end was never paged");
        awaitTimedWait(runner, "run() returned before the page of its end was delivered");
        assertFalse(post.isDone(), "the post completes only when this test lets it");
        post.complete("delivered");
        Workers.joinWithin(runner, "run() must return once the page of its end is delivered");
      } finally {
        runner.interrupt();
        runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
      }
      logs.assertLogged(Level.SEVERE, "The fulfillment loop has ended: " + ScriptedContext.StopRun.class.getName());
      // a delivered page is no failure of its own
      assertTrue(logs.messages().stream().noneMatch(m -> m != null && m.contains("may not have been delivered")),
          () -> logs.messages().toString()
      );
    }
    assertEquals(1, harness.ctx.pages.size(), harness.ctx.pages::toString);
  }

  /// A post that fails is logged at ERROR, and run() still returns: the page may be lost, the end
  /// is not.
  @Test
  void aPageOfTheEndWhosePostFailsIsLogged() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.ctx.notifyClient = msg -> {
      harness.ctx.pages.add(msg);
      return List.of(CompletableFuture.failedFuture(new IllegalStateException("the webhook refused the post")));
    };
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.run();
      logs.assertLogged(Level.SEVERE, "The page may not have been delivered: The Test Vault fulfillment loop has ended");
    }
    assertEquals(1, harness.ctx.pages.size(), harness.ctx.pages::toString);
  }

  /// A notify client that throws, as ravina's does once its executor has shut down, loses the page
  /// and nothing else: the loss is logged at ERROR beside the end, and run() returns.
  @Test
  void aNotifyClientThatThrowsLosesThePageOfTheEndAndNothingElse() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.ctx.notifyClient = msg -> {
      throw new RejectedExecutionException("the notify executor has shut down");
    };
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.run();
      logs.assertLogged(Level.SEVERE, "The fulfillment loop has ended: " + ScriptedContext.StopRun.class.getName());
      logs.assertLogged(Level.SEVERE, "Failed to post the page: The Test Vault fulfillment loop has ended");
    }
  }

  /// A null answer from the notify client, or a null post in its answer, is no post: run() awaits
  /// what posts there are and returns, with nothing more to log.
  @Test
  void aNullAnswerFromTheNotifyClientIsNoPost() {
    final var nullAnswer = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    nullAnswer.ctx.notifyClient = msg -> {
      nullAnswer.ctx.pages.add(msg);
      return null;
    };
    final var nullPost = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    nullPost.ctx.notifyClient = msg -> {
      nullPost.ctx.pages.add(msg);
      return Arrays.asList(null, CompletableFuture.completedFuture("delivered"));
    };
    for (final var harness : List.of(nullAnswer, nullPost)) {
      try (final var logs = LogCapture.attach(LOGGER_NAME)) {
        harness.service.run();
        assertEquals(1, logs.messages().size(), () -> logs.messages().toString());
        logs.assertLogged(Level.SEVERE, "The fulfillment loop has ended: " + ScriptedContext.StopRun.class.getName());
      }
      assertEquals(1, harness.ctx.pages.size(), harness.ctx.pages::toString);
    }
  }

  /// An interrupt while the page's posts are awaited ends the wait, and run() keeps it for its
  /// caller, whose own interrupt it is: the entrypoint's shutdown reaches the worker this way.
  @Test
  void anInterruptEndsTheAwaitOfThePageAndIsKept() throws InterruptedException {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    final var posted = new CountDownLatch(1);
    harness.ctx.notifyClient = msg -> {
      harness.ctx.pages.add(msg);
      posted.countDown();
      return List.of(new CompletableFuture<>());
    };
    final var interruptedAfterRun = new AtomicReference<Boolean>();
    final var runner = new Thread(() -> {
      harness.service.run();
      interruptedAfterRun.set(Thread.currentThread().isInterrupted());
    }, "fulfillment-loop"
    );
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      runner.start();
      try {
        assertTrue(posted.await(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS), "the loop's end was never paged");
        awaitTimedWait(runner, "run() returned before the page of its end was delivered");
        runner.interrupt();
        Workers.joinWithin(runner, "an interrupt must end the await of the page");
      } finally {
        runner.interrupt();
        runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
      }
      assertEquals(Boolean.TRUE, interruptedAfterRun.get(), "run() must keep the interrupt for its caller");
      // an interrupted await is a shutdown, not a lost page
      assertTrue(logs.messages().stream().noneMatch(m -> m != null && m.contains("may not have been delivered")),
          () -> logs.messages().toString()
      );
    }
  }

  // The page names the failure as the module's one summary of a throwable renders it, held rule by
  // rule in PagesTests.

  // --- an interrupt during a fetch ------------------------------------------
  //
  // ravina's UncheckedBalancedCall.get rethrows an interrupt of the fetch as a RuntimeException
  // around the InterruptedException (the flag restored since ravina 25.8.0; the loop reads the
  // cause either way), so the loop meets a shutdown as the failure of a fetch: it is a shutdown
  // all the same.

  /// An interrupt that meets the loop in its wait ends it quietly, with the flag re-set for the
  /// caller: no record at any level, and no page.
  @Test
  void anInterruptDuringTheWaitEndsTheLoopQuietlyAndIsKept() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.ctx.feePayerLow.add(true);
    harness.ctx.interruptOnFeePayerRead = true;
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.run();
      // read and cleared in one, so that no later test inherits the flag
      assertTrue(Thread.interrupted(), "run() must re-set the interrupt for its caller");
      assertEquals(List.of(), logs.messages(), "a shutdown is not a failure");
    } finally {
      Thread.interrupted();
    }
    assertEquals(1, harness.ctx.fetches, "the loop ended in the wait after its first fetch");
    assertTrue(harness.ctx.pages.isEmpty(), harness.ctx.pages::toString);
  }

  /// An interrupt wrapped in the fetch's failure ends the loop quietly, with the flag re-set for
  /// the caller: one DEBUG record, nothing at ERROR, and no page.
  @Test
  void anInterruptWrappedInTheFetchsFailureEndsTheLoopQuietly() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    harness.ctx.fetchFailure = new RuntimeException(new InterruptedException("interrupted during the fetch"));
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.run();
      // read and cleared in one, so that no later test inherits the flag
      assertTrue(Thread.interrupted(), "run() must re-set the interrupt for its caller");
      logs.assertLogged(Level.FINE, "The fulfillment loop was interrupted during a fetch");
      assertEquals(1, logs.messages().size(), () -> "a shutdown is not a failure, got " + logs.messages());
    } finally {
      Thread.interrupted();
    }
    assertEquals(1, harness.ctx.fetches, "the loop ended on its first fetch");
    assertTrue(harness.ctx.pages.isEmpty(), harness.ctx.pages::toString);
  }

  /// The walk finds the interrupt at any depth of the cause chain and nowhere else: a failure
  /// without one answers false, and so does a chain that cycles, which initCause permits between
  /// two throwables.
  @Test
  void anInterruptIsFoundAtAnyDepthOfTheCauseChainAndNowhereElse() {
    assertTrue(BaseFulfillmentService.causedByInterrupt(new InterruptedException()));
    assertTrue(BaseFulfillmentService.causedByInterrupt(new RuntimeException(new InterruptedException())));
    assertTrue(BaseFulfillmentService.causedByInterrupt(
        new CompletionException(new RuntimeException(new InterruptedException()))));
    assertFalse(BaseFulfillmentService.causedByInterrupt(new RuntimeException("rpc down")));
    assertFalse(BaseFulfillmentService.causedByInterrupt(new RuntimeException(new IllegalStateException("rpc down"))));
    final var first = new RuntimeException("first");
    final var second = new RuntimeException(first);
    first.initCause(second);
    assertFalse(BaseFulfillmentService.causedByInterrupt(first));
  }

  // --- redemption accounting ------------------------------------------------

  private static RedemptionSummary summary(final long epochSeconds,
                                           final long slot,
                                           final long noticePeriod,
                                           final boolean windowInSeconds,
                                           final PendingRequest... requests) {
    final var queue = new RequestQueue(
        REQUEST_QUEUE_KEY, RequestQueue.DISCRIMINATOR, MINT_PDA, STATE_KEY, false, false, requests
    );
    return RedemptionSummary.createSummary(epochSeconds, slot, queue, noticePeriod, windowInSeconds);
  }

  @Test
  void redemptionAvailabilityInSecondsSlotsAndWithoutSoftRequests() {
    final var seconds = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 77);
    // no soft requests: wait the maximum delay
    assertEquals(
        seconds.ctx.maxDelayNanos,
        seconds.service.redemptionAvailableIn(summary(10_000L, 500L, 100L, true))
    );
    // seconds window: the oldest soft request matures at createdAt + notice
    assertEquals(
        SECONDS.toNanos(50L),
        seconds.service.redemptionAvailableIn(summary(10_000L, 500L, 100L, true, pending(1, 10L, 9_950L)))
    );

    final var slots = harness(NoticePeriodType.Hard, TimeUnit.Slot, 100L, false, 5, 77);
    slots.ctx.medianMillisPerSlot = 400;
    assertEquals(
        MILLISECONDS.toNanos(50L * 400L),
        slots.service.redemptionAvailableIn(summary(10_000L, 500L, 100L, false, pending(1, 10L, 450L)))
    );
  }

  @Test
  void fulfillableRedemptionsRespectTheSoftRedeemFlags() {
    final var hardShares = summary(10_000L, 500L, 100L, true, pending(1, 40L, 9_000L));
    final var softShares = summary(10_000L, 500L, 100L, true, pending(1, 10L, 9_950L));
    final var noShares = summary(10_000L, 500L, 100L, true);

    // hard-fulfillable shares execute regardless of the soft flags
    final var hardState = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, true, 5, 30);
    assertTrue(hardState.service.hasFulfillableRedemptions(hardShares));
    assertFalse(hardState.service.hasFulfillableRedemptions(noShares));
    // soft shares need BOTH the state flag and the service flag
    assertFalse(hardState.service.hasFulfillableRedemptions(softShares));

    final var softState = harness(NoticePeriodType.Soft, TimeUnit.Second, 100L, true, 5, 30);
    assertTrue(softState.service.hasFulfillableRedemptions(softShares));
    assertFalse(softState.service.hasFulfillableRedemptions(noShares));

    final var softStateHardService = harness(NoticePeriodType.Soft, TimeUnit.Second, 100L, false, 5, 30);
    assertFalse(softStateHardService.service.hasFulfillableRedemptions(softShares));
  }

  @Test
  void softRedeemStatesSwapTheFulfillInstruction() throws InterruptedException {
    final var softShares = summary(10_000L, 500L, 100L, true, pending(1, 10L, 9_950L), pending(2, 30L, 9_000L));

    // a soft state fulfilling softly keeps the configured instructions
    final var soft = harness(NoticePeriodType.Soft, TimeUnit.Second, 100L, true, 5, 30);
    soft.ctx.processResults.add(true);
    assertTrue(soft.service.executeRedemptions(softShares));
    final var accountClient = soft.stateClient.accountClient();
    var batch = soft.ctx.processedBatches.getFirst();
    assertEquals(2, batch.size());
    assertSameInstruction(accountClient.priceSingleAssetVault(soft.ataKey, true), batch.getFirst());
    assertSameInstruction(
        accountClient.fulfill(BASE_ASSET_MINT, soft.baseAssetMintContext.tokenProgram()),
        batch.getLast()
    );

    // a soft state fulfilling hard swaps the last instruction for a counted fulfill
    final var counted = harness(NoticePeriodType.Soft, TimeUnit.Second, 100L, false, 5, 30);
    counted.ctx.processResults.add(false);
    assertFalse(counted.service.executeRedemptions(softShares));
    batch = counted.ctx.processedBatches.getFirst();
    assertEquals(2, batch.size());
    assertSameInstruction(accountClient.priceSingleAssetVault(counted.ataKey, true), batch.getFirst());
    assertSameInstruction(
        counted.stateClient.accountClient().fulfill(
            0, BASE_ASSET_MINT, counted.baseAssetMintContext.tokenProgram(),
            OptionalLong.of(softShares.fulfillable().size())
        ),
        batch.getLast()
    );

    // a hard state always keeps the configured instructions
    final var hard = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, true, 5, 30);
    hard.ctx.processResults.add(true);
    assertTrue(hard.service.executeRedemptions(softShares));
    batch = hard.ctx.processedBatches.getFirst();
    assertEquals(2, batch.size());
    assertSameInstruction(
        accountClient.fulfill(BASE_ASSET_MINT, hard.baseAssetMintContext.tokenProgram()),
        batch.getLast()
    );
  }

  @Test
  void fetchedAccountsFeedTheSummaryAndTheVaultMint() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    // the base asset ATA is deliberately missing: nulls are filtered
    harness.serveAccounts(500L, 5_000_000L, null, queueData(pending(1, 40L, 9_000L)));
    harness.service.fetchAccounts();
    assertEquals(2, harness.service.accountsNeededMap.size());

    final var vaultMint = harness.service.vaultMint();
    assertEquals(5_000_000L, vaultMint.supply());

    final var summary = harness.service.redemptionSummary(clock(500L, 10_000L));
    assertEquals(10_000L, summary.epochSeconds());
    assertEquals(500L, summary.slot());
    assertEquals(java.math.BigDecimal.valueOf(40L), summary.fulfillableShares());

    harness.ctx.clock = clock(501L, 10_001L);
    assertEquals(10_001L, harness.service.redemptionSummary().epochSeconds());

    // a refetch replaces the previous snapshot: vanished accounts drop out
    harness.ctx.accounts.remove(MINT_PDA);
    harness.service.fetchAccounts();
    assertEquals(1, harness.service.accountsNeededMap.size());
    assertFalse(harness.service.accountsNeededMap.containsKey(MINT_PDA));
  }

  @Test
  void serviceCreationRejectsUntokenizedAndMismatchedVaults() {
    final var ctx = new ScriptedContext(1L, 2L);
    final var baseAssetMintContext = MintContext.createContext(SOLANA, BASE_ASSET_MINT, 9, SOLANA.tokenProgram());
    final var vaultMintContext = MintContext.createContext(SOLANA, MINT_PDA, 6, SOLANA.tokenProgram());

    final var untokenized = stateClient(NoticePeriodType.Hard, TimeUnit.Second, 100L, PublicKey.NONE);
    final var none = assertThrows(IllegalStateException.class, () ->
        FulfillmentService.createSingleAssetService(ctx, false, untokenized, vaultMintContext, baseAssetMintContext)
    );
    assertEquals("Must be a tokenized vault", none.getMessage());

    final var tokenized = stateClient(NoticePeriodType.Hard, TimeUnit.Second, 100L, MINT_PDA);
    // the shipped client answers PublicKey.NONE for a missing mint; another may answer null
    final var withoutMint = (StateAccountClient) Proxy.newProxyInstance(
        StateAccountClient.class.getClassLoader(),
        new Class<?>[]{StateAccountClient.class},
        (_, method, args) -> method.getName().equals("mint") ? null : method.invoke(tokenized, args)
    );
    final var missing = assertThrows(IllegalStateException.class, () ->
        FulfillmentService.createSingleAssetService(ctx, false, withoutMint, vaultMintContext, baseAssetMintContext)
    );
    assertEquals("Must be a tokenized vault", missing.getMessage());

    final var mismatched = MintContext.createContext(SOLANA, BASE_ASSET_MINT, 6, SOLANA.tokenProgram());
    final var mismatch = assertThrows(IllegalStateException.class, () ->
        FulfillmentService.createSingleAssetService(ctx, false, tokenized, mismatched, baseAssetMintContext)
    );
    assertTrue(mismatch.getMessage().startsWith("Expected vault ATA to be the mint"), mismatch::getMessage);
  }

  // --- awaitChange / wakeUp -------------------------------------------------
  //
  // A wake-up is read off the condition queue, not off the clock. wakeUp() signals under
  // the service lock, and signalAll moves every waiter off the state-change condition
  // before it returns; hasWaiters reads that queue under the same lock. So straight after
  // an update, a lost wake-up (the waiter still on the queue) and a spurious one (the queue
  // empty) both read synchronously, with no wait for the waiter thread to run. Every
  // remaining wait is bounded by Workers.FIXTURE_DEADLINE_MILLIS, well inside the mutation
  // watchdog's budget, and every waiter is interrupted and joined in a finally. The floor
  // checks are the exception: their woken waiter sleeps out the floor, so they read the wake
  // through a join allowed the floor on top of the deadline, and their waits outlast that join
  // by seconds, so a lost wake-up still fails it.

  /// Starts a thread in [BaseFulfillmentService#awaitChange(long)]. It is a daemon so that a
  /// mutant which strands it in an uninterruptible lock acquire cannot hold the JVM open.
  private static Thread startWaiter(final BaseFulfillmentService service, final long delayNanos) {
    final var thread = new Thread(() -> {
      try {
        service.awaitChange(delayNanos);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }, "fulfillment-waiter"
    );
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  /// Returns once the waiter is parked on the state-change condition. awaitChange takes no
  /// timed wait before that park, so its first TIMED_WAITING is the park itself.
  private static void awaitParked(final BaseFulfillmentService service,
                                  final Thread waiter) throws InterruptedException {
    final long deadline = System.nanoTime() + MILLISECONDS.toNanos(Workers.FIXTURE_DEADLINE_MILLIS);
    while (waiter.getState() != Thread.State.TIMED_WAITING) {
      assertTrue(waiter.isAlive(), "the waiter left awaitChange before parking");
      assertTrue(System.nanoTime() < deadline, "waiter never parked");
      //noinspection BusyWait
      Thread.sleep(1L);
    }
    assertTrue(hasWaiters(service), "the parked waiter is not on the state-change condition");
  }

  /// Whether a thread waits on the state-change condition, read under the service lock. The
  /// acquire is bounded: a waiter that left awaitChange without releasing the lock must fail
  /// here, not hang the test.
  private static boolean hasWaiters(final BaseFulfillmentService service) throws InterruptedException {
    assertTrue(
        service.lock.tryLock(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS),
        "the service lock was never released"
    );
    try {
      return service.lock.hasWaiters(service.stateChange);
    } finally {
      service.lock.unlock();
    }
  }

  /// The thread that just called accept or wakeUp must hold no part of the service lock.
  private static void assertCallerReleasedTheLock(final BaseFulfillmentService service) {
    assertFalse(service.lock.isHeldByCurrentThread(), "the caller still holds the service lock");
  }

  /// A woken waiter must leave awaitChange, and once it has, nobody holds the lock.
  private static void assertLeftAwaitChange(final BaseFulfillmentService service,
                                            final Thread waiter) throws InterruptedException {
    Workers.joinWithin(waiter, "the woken waiter never left awaitChange");
    assertFalse(service.lock.isLocked(), "awaitChange returned without releasing the service lock");
  }

  /// A woken waiter sleeps out the rest of its floor before it
  /// leaves awaitChange. The join allows that floor on top of the fixture deadline, so the
  /// woken path is bounded far above what it sleeps and the floor test's lower bound is the
  /// one that judges it. A lost wake-up fails here while the waiter's own wait outlasts the
  /// join, which each caller's wait does by seconds.
  private static void assertLeftAwaitChangeAfterItsFloor(final BaseFulfillmentService service,
                                                         final Thread waiter,
                                                         final long floorMillis) throws InterruptedException {
    waiter.join(floorMillis + Workers.FIXTURE_DEADLINE_MILLIS);
    assertFalse(waiter.isAlive(), "the woken waiter never left awaitChange");
    assertFalse(service.lock.isLocked(), "awaitChange returned without releasing the service lock");
  }

  /// Ends the waiter whatever the step's outcome, so no thread outlives its step. A hold that a
  /// mutated wakeUp() leaked to this thread is released first: a signalled waiter must
  /// re-acquire the lock to leave awaitChange, and that re-acquire ignores interrupts.
  private static void stop(final BaseFulfillmentService service, final Thread waiter) throws InterruptedException {
    while (service.lock.isHeldByCurrentThread()) {
      service.lock.unlock();
    }
    waiter.interrupt();
    waiter.join(Workers.FIXTURE_DEADLINE_MILLIS);
  }

  /// The update must wake a thread parked in awaitChange.
  private static void assertWakes(final SingleAssetFulfillmentService service,
                                  final AccountInfo<byte[]> update) throws InterruptedException {
    // a hold leaked by an earlier update would keep the waiter from ever parking
    assertCallerReleasedTheLock(service);
    final var waiter = startWaiter(service, SECONDS.toNanos(30L));
    try {
      awaitParked(service, waiter);
      service.accept(update);
      assertCallerReleasedTheLock(service);
      assertFalse(hasWaiters(service), "expected the waiter to be woken");
      assertLeftAwaitChange(service, waiter);
    } finally {
      stop(service, waiter);
    }
  }

  /// The update must leave a thread parked in awaitChange, where a direct wakeUp() still
  /// reaches it.
  private static void assertStillWaiting(final SingleAssetFulfillmentService service,
                                         final AccountInfo<byte[]> update) throws InterruptedException {
    assertCallerReleasedTheLock(service);
    final var waiter = startWaiter(service, SECONDS.toNanos(30L));
    try {
      awaitParked(service, waiter);
      service.accept(update);
      assertCallerReleasedTheLock(service);
      assertTrue(hasWaiters(service), "expected the waiter to stay parked");
      service.wakeUp();
      assertCallerReleasedTheLock(service);
      assertFalse(hasWaiters(service), "wakeUp() must wake the parked waiter");
      assertLeftAwaitChange(service, waiter);
    } finally {
      stop(service, waiter);
    }
  }

  @Test
  void awaitChangeClampsTheDelayAndEnforcesTheFloor() throws InterruptedException {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 50, 90);
    final var service = harness.service;

    // a tiny delay is raised to the floor
    long start = System.nanoTime();
    service.awaitChange(1L);
    long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
    assertTrue(elapsedMillis >= 40, "slept only " + elapsedMillis + "ms");

    // a huge delay is capped at the ceiling
    start = System.nanoTime();
    service.awaitChange(SECONDS.toNanos(30L));
    elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
    assertTrue(elapsedMillis >= 70, "slept only " + elapsedMillis + "ms");
    assertTrue(elapsedMillis < 5_000, "the cap did not apply: " + elapsedMillis + "ms");

    // a wait at the ceiling woken at once still sleeps out the minimum; how much of it a
    // woken wait owes is pinned without a clock by theFloorTopUpIsWhatTheWaitLeftOfTheMinimum
    final var floor = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 300, 10_000).service;
    start = System.nanoTime();
    final var waiter = startWaiter(floor, SECONDS.toNanos(10L));
    try {
      awaitParked(floor, waiter);
      floor.wakeUp();
      assertCallerReleasedTheLock(floor);
      assertLeftAwaitChangeAfterItsFloor(floor, waiter, 300L);
    } finally {
      stop(floor, waiter);
    }
    elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
    assertTrue(elapsedMillis >= 280, "slept only " + elapsedMillis + "ms");
  }

  /// A woken wait sleeps the rest of the minimum delay: the floor less what it slept, not the
  /// floor plus it. The arithmetic is pinned here without a clock; the threaded checks bound a
  /// woken awaitChange's time from below, just under the floor.
  @Test
  void theFloorTopUpIsWhatTheWaitLeftOfTheMinimum() {
    final long floorNanos = MILLISECONDS.toNanos(300L);
    assertEquals(
        MILLISECONDS.toNanos(150L),
        BaseFulfillmentService.floorTopUpNanos(MILLISECONDS.toNanos(150L), floorNanos),
        "woken 150 ms in, the waiter owes the floor's other 150 ms"
    );
    assertEquals(floorNanos, BaseFulfillmentService.floorTopUpNanos(0L, floorNanos));
    assertEquals(1L, BaseFulfillmentService.floorTopUpNanos(floorNanos - 1L, floorNanos));
  }

  /// The parked waiter has met a floor of one nanosecond. Interrupted once it is signalled, it leaves
  /// its wait with the interrupt kept, and only a sleep after that wait would throw on it.
  @Test
  void aWaitThatMetTheFloorSleepsNoMore() throws Exception {
    final var ctx = new ScriptedContext(1L, SECONDS.toNanos(30L));
    final var service = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, ctx).service;
    final var leftInterrupted = new FutureTask<>(() -> {
      service.awaitChange();
      return Thread.currentThread().isInterrupted();
    });
    final var waiter = new Thread(leftInterrupted, "fulfillment-waiter");
    waiter.setDaemon(true);
    waiter.start();
    try {
      awaitParked(service, waiter);
      service.lock.lock();
      try {
        service.wakeUp();
        waiter.interrupt();
      } finally {
        service.lock.unlock();
      }
      assertTrue(leftInterrupted.get(Workers.FIXTURE_DEADLINE_MILLIS, MILLISECONDS));
    } finally {
      stop(service, waiter);
    }
  }

  /// The websocket's thread takes the same lock to wake the service, so a waiter that slept out its
  /// minimum delay with the lock held would block every update for as long.
  @Test
  void aWokenWaitSleepsOutTheFloorWithoutTheLock() throws InterruptedException {
    final long floorNanos = SECONDS.toNanos(30L);
    final var ctx = new ScriptedContext(floorNanos, floorNanos);
    final var service = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, ctx).service;
    final var waiter = startWaiter(service, floorNanos);
    try {
      awaitParked(service, waiter);
      service.wakeUp();
      final long deadline = System.nanoTime() + MILLISECONDS.toNanos(Workers.FIXTURE_DEADLINE_MILLIS);
      // The woken waiter owns the lock before it leaves its queue, so read in this order, neither
      // queued nor locked means that it has taken the lock and released it.
      while (service.lock.hasQueuedThread(waiter) || service.lock.isLocked()) {
        assertTrue(System.nanoTime() < deadline, "the woken waiter keeps the lock while it sleeps out the floor");
        //noinspection BusyWait
        Thread.sleep(1L);
      }
      assertFalse(hasWaiters(service), "wakeUp() must wake the parked waiter");
      assertTrue(waiter.isAlive(), "the woken waiter still owes the floor");
    } finally {
      stop(service, waiter);
    }
  }

  /// The floor holds for any wait, not only the maximum: a wait shorter than the ceiling and
  /// woken early has slept only the part of its own delay that passed. Measuring that against
  /// the ceiling instead counted the unrequested remainder of the ceiling as slept, and the
  /// waiter returned at the wake-up, so every websocket update during a pending soft
  /// redemption's countdown refetched at the update rate. A lower bound judges it, which a
  /// scheduling delay cannot break: a delay can stretch the call, never shorten a sleep.
  @Test
  void aShortWaitWokenEarlyStillSleepsOutTheFloor() throws InterruptedException {
    final var floor = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 300, 10_000).service;
    final long start = System.nanoTime();
    // shorter than the ceiling, as the property needs, and long enough to outlast the join
    final var waiter = startWaiter(floor, SECONDS.toNanos(5L));
    try {
      awaitParked(floor, waiter);
      floor.wakeUp();
      assertCallerReleasedTheLock(floor);
      assertLeftAwaitChangeAfterItsFloor(floor, waiter, 300L);
    } finally {
      stop(floor, waiter);
    }
    final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
    assertTrue(elapsedMillis >= 280, "returned at the wake-up instead of the floor: " + elapsedMillis + "ms");
  }

  // --- websocket updates ----------------------------------------------------

  private static AccountInfo<byte[]> queueAccount(final long slot, final PendingRequest... requests) {
    return account(REQUEST_QUEUE_KEY, slot, GLAM.mintProgram(), queueData(requests));
  }

  private static AccountInfo<byte[]> ataAccount(final Harness harness, final long slot, final long amount) {
    return account(harness.ataKey, slot, SOLANA.tokenProgram(), tokenAccountData(BASE_ASSET_MINT, amount));
  }

  @Test
  void aRequestQueueUpdateWakesOnAnOutstandingChange() throws InterruptedException {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30_000);
    final var service = harness.service;

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      // first sighting of outstanding shares
      assertWakes(service, queueAccount(10L, pending(1, 100L, 9_000L)));

      // a stale slot is ignored
      assertStillWaiting(service, queueAccount(10L, pending(1, 150L, 9_000L)));

      // a newer slot with the same outstanding shares is quiet
      assertStillWaiting(service, queueAccount(11L, pending(2, 100L, 9_100L)));

      // a newer slot with different outstanding shares wakes
      assertWakes(service, queueAccount(12L, pending(1, 150L, 9_000L)));

      // that change was recorded: the same shares at a newer slot are quiet
      assertStillWaiting(service, queueAccount(13L, pending(1, 150L, 9_000L)));

      // none of the above may have logged a processing failure
      assertEquals(List.of(), logs.messages());
    }
  }

  @Test
  void aBaseAssetDepositWakesOnlyWithOutstandingShares() throws InterruptedException {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30_000);
    final var service = harness.service;

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      // no summary yet: a deposit alone does not wake
      assertStillWaiting(service, ataAccount(harness, 20L, 5L));

      // outstanding shares recorded, then a balance increase wakes
      service.accept(queueAccount(10L, pending(1, 100L, 9_000L)));
      assertWakes(service, ataAccount(harness, 21L, 9L));

      // no increase: quiet
      assertStillWaiting(service, ataAccount(harness, 22L, 9L));

      // the same slot: quiet even with a bigger amount
      assertStillWaiting(service, ataAccount(harness, 22L, 50L));

      // a stale slot: quiet even with a bigger amount
      assertStillWaiting(service, ataAccount(harness, 21L, 50L));

      // neither was recorded: an increase over the last accepted amount, though below theirs, wakes
      assertWakes(service, ataAccount(harness, 23L, 20L));

      // another mint's token account is ignored
      assertStillWaiting(service, account(harness.ataKey, 24L, SOLANA.tokenProgram(), tokenAccountData(MINT_PDA, 100L)));

      assertEquals(List.of(), logs.messages());
    }
  }

  @Test
  void theFirstDepositSightingAfterOutstandingSharesWakes() throws InterruptedException {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30_000);
    final var service = harness.service;
    service.accept(queueAccount(10L, pending(1, 100L, 9_000L)));
    assertWakes(service, ataAccount(harness, 20L, 5L));
  }

  @Test
  void aDepositWithNothingOutstandingStaysQuiet() throws InterruptedException {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30_000);
    final var service = harness.service;
    service.accept(queueAccount(5L)); // an empty queue: zero outstanding shares

    assertStillWaiting(service, ataAccount(harness, 6L, 3L));
    assertStillWaiting(service, ataAccount(harness, 7L, 9L));
  }

  @Test
  void foreignAccountShapesAreIgnored() throws InterruptedException {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30_000);
    final var service = harness.service;
    // seed outstanding shares and a balance so a mistaken match would wake
    service.accept(queueAccount(10L, pending(1, 100L, 9_000L)));
    service.accept(ataAccount(harness, 20L, 5L));

    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      // token-account bytes owned by the mint program: not a queue update
      assertStillWaiting(service, account(harness.ataKey, 30L, GLAM.mintProgram(), tokenAccountData(BASE_ASSET_MINT, 99L)));

      // queue bytes owned by the token program: not a queue update either
      assertStillWaiting(service, account(REQUEST_QUEUE_KEY, 31L, SOLANA.tokenProgram(), queueData(pending(1, 500L, 9_000L))));

      // an oversized account whose head looks like the base asset ATA is not one
      assertStillWaiting(service, account(harness.ataKey, 32L, SOLANA.tokenProgram(),
              Arrays.copyOf(tokenAccountData(BASE_ASSET_MINT, 99L), 200)
          )
      );

      // the right shape under the wrong owner is ignored
      assertStillWaiting(service, account(harness.ataKey, 33L, SOLANA.systemProgram(), tokenAccountData(BASE_ASSET_MINT, 99L)));

      assertEquals(List.of(), logs.messages());
    }
  }

  @Test
  void aMalformedUpdateIsLoggedAndSwallowed() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    final byte[] truncated = Arrays.copyOf(queueData(pending(1, 100L, 9_000L)), 12);
    try (final var logs = LogCapture.attach(LOGGER_NAME)) {
      harness.service.accept(account(REQUEST_QUEUE_KEY, 10L, GLAM.mintProgram(), truncated));
      logs.assertLogged("Failed to process Glam State Change");
    }
  }

  @Test
  void subscribeRegistersTheQueueAndTheBaseAssetAccount() {
    final var harness = harness(NoticePeriodType.Hard, TimeUnit.Second, 100L, false, 5, 30);
    final var subscribed = new ArrayList<PublicKey>();
    final var websocket = (software.sava.rpc.json.http.ws.SolanaRpcWebsocket) java.lang.reflect.Proxy.newProxyInstance(
        software.sava.rpc.json.http.ws.SolanaRpcWebsocket.class.getClassLoader(),
        new Class<?>[]{software.sava.rpc.json.http.ws.SolanaRpcWebsocket.class},
        (proxy, method, args) -> {
          if (method.getName().equals("accountSubscribe")) {
            subscribed.add((PublicKey) args[0]);
            assertSame(harness.service, args[1]);
            return Boolean.TRUE;
          }
          throw new UnsupportedOperationException(method.getName());
        }
    );
    harness.service.subscribe(websocket);
    assertEquals(List.of(REQUEST_QUEUE_KEY, harness.ataKey), subscribed);
  }
}
