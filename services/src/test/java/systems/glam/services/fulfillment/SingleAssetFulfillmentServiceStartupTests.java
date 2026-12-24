package systems.glam.services.fulfillment;

import org.junit.jupiter.api.Test;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.core.accounts.sysvar.Clock;
import software.sava.core.accounts.token.TokenAccount;
import software.sava.idl.clients.spl.token.gen.types.Mint;
import software.sava.kms.core.signing.SigningService;
import software.sava.kms.core.signing.SigningServiceConfig;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.rpc.json.http.response.Context;
import software.sava.rpc.json.http.ws.SolanaRpcWebsocket;
import software.sava.services.core.net.http.NotifyClient;
import software.sava.services.solana.config.ChainItemFormatter;
import software.sava.services.solana.epoch.EpochInfoService;
import software.sava.services.solana.remote.call.RpcCaller;
import software.sava.services.solana.transactions.BaseInstructionService;
import software.sava.services.solana.transactions.InstructionService;
import software.sava.services.solana.transactions.TransactionProcessor;
import software.sava.services.solana.transactions.TxMonitorService;
import software.sava.services.solana.websocket.WebSocketManager;
import systems.glam.sdk.GlamAccounts;
import systems.glam.sdk.GlamVaultAccounts;
import systems.glam.sdk.Protocol;
import systems.glam.sdk.idl.programs.glam.mint.gen.GlamMintConstants;
import systems.glam.sdk.idl.programs.glam.staging.protocol.gen.types.*;
import systems.glam.services.ServiceContext;
import systems.glam.services.config.DelegateServiceConfig;
import systems.glam.services.execution.DryRunInstructionService;
import systems.glam.services.execution.ExecutionServiceContext;
import systems.glam.services.execution.InstructionProcessor;
import systems.glam.services.fulfillment.config.FulfillmentServiceConfig;
import systems.glam.services.mints.MintContext;
import systems.glam.services.tests.LogCapture;
import systems.glam.services.tests.RpcCallers;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.logging.Level;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;
import static software.sava.core.accounts.PublicKey.fromBase58Encoded;

/// Starts the service over a configuration whose every product is a stand-in, and over accounts
/// served from a map: what it asks the cluster for, what it refuses to start on, and what it wires.
final class SingleAssetFulfillmentServiceStartupTests {

  private static final String LOGGER_NAME = SingleAssetFulfillmentServiceEntrypoint.class.getName();
  private static final SolanaAccounts SOLANA = SolanaAccounts.MAIN_NET;
  private static final GlamAccounts GLAM = GlamAccounts.MAIN_NET_STAGING;
  private static final PublicKey SERVICE_KEY = fromBase58Encoded("EMou4Rxje9ddgFubx92Grg3doP2vvKrxJiGdyiv6jxQY");
  private static final PublicKey OWNER = fromBase58Encoded("yuru1ARL4bcmSFpufUCdCrF4joamZRui9CawdgE4ZCW");
  private static final PublicKey STATE_KEY = fromBase58Encoded("9fkan2jCsS7Xq3fLqgxgZT5pDCbj2MhQ5MAoEKSHrcAT");
  private static final PublicKey BASE_ASSET_MINT = fromBase58Encoded("So11111111111111111111111111111111111111112");
  private static final GlamVaultAccounts VAULT = GlamVaultAccounts.createAccounts(GLAM, SERVICE_KEY, STATE_KEY);
  private static final PublicKey SHARE_MINT = VAULT.mintPDA().publicKey();
  private static final PublicKey CLOCK_KEY = SOLANA.clockSysVar();
  private static final long NOW = 1_650_000_000L;

  private static final String NO_GRANT = "Service key " + SERVICE_KEY + " holds no unexpired grant of the required permissions.";

  private static AccountInfo<byte[]> account(final PublicKey key, final PublicKey owner, final byte[] data) {
    return new AccountInfo<>(key, new Context(500L, null), false, 0, owner, BigInteger.ZERO, 0, data);
  }

  private static AccountInfo<byte[]> mint(final PublicKey key, final int decimals) {
    final byte[] data = new byte[Mint.BYTES];
    new Mint(key, null, 4_000_000L, decimals, true, null).write(data, 0);
    return account(key, SOLANA.tokenProgram(), data);
  }

  private static AccountInfo<byte[]> state(final DelegateAcl... delegateAcls) {
    final var notifyAndSettle = new NotifyAndSettle(
        ValuationModel.Continuous, false,
        NoticePeriodType.Hard, 11L, 12L, 13L,
        NoticePeriodType.Hard, 21L, 22L, 23L,
        TimeUnit.Second, new byte[NotifyAndSettle.PADDING_LEN]
    );
    final byte[] name = Arrays.copyOf("Startup".getBytes(US_ASCII), StateAccount.NAME_LEN);
    return account(STATE_KEY, GLAM.protocolProgram(), new StateAccount(
            STATE_KEY, StateAccount.DISCRIMINATOR, AccountType.TokenizedVault, true,
            VAULT.vaultPublicKey(), OWNER, name, new CreatedModel(new byte[8], OWNER, 1_640_000_000L),
            BASE_ASSET_MINT, 9, 0,
            name, 0L, 0L,
            SHARE_MINT, new PublicKey[]{BASE_ASSET_MINT},
            new IntegrationAcl[0], delegateAcls, new PublicKey[0], new PricedProtocol[0],
            new EngineField[][]{{
                new EngineField(EngineFieldName.NotifyAndSettle, new EngineFieldValue.NotifyAndSettle(notifyAndSettle))
            }}
        ).write()
    );
  }

  private static DelegateAcl fulfillGrant(final long expiresAt) {
    return new DelegateAcl(SERVICE_KEY, new IntegrationPermissions[]{
        new IntegrationPermissions(GLAM.mintIntegrationProgram(), new ProtocolPermissions[]{
            new ProtocolPermissions(Protocol.MINT.protocolBitFlag(), GlamMintConstants.PROTO_MINT_PERM_FULFILL)
        }
        )
    }, expiresAt
    );
  }

  /// A `type` that answers its identity and fails the test on every other call but `answer`'s.
  private static <T> T stub(final Class<T> type, final RpcCallers.Answer answer) {
    return type.cast(Proxy.newProxyInstance(
        type.getClassLoader(),
        new Class<?>[]{type},
        (proxy, method, args) -> switch (method.getName()) {
          case "toString" -> type.getSimpleName();
          case "hashCode" -> System.identityHashCode(proxy);
          case "equals" -> proxy == args[0];
          default -> answer.answer(method.getName(), args);
        }
    ));
  }

  private static <T> T unused(final Class<T> type) {
    return stub(type, (method, _) -> {
          throw new AssertionError(type.getSimpleName() + "." + method + " was called");
        }
    );
  }

  private static final class Startup implements AutoCloseable {

    final Map<PublicKey, AccountInfo<byte[]>> accounts = new HashMap<>();
    /// Each fetch of several accounts, as the set of keys it asked for, and each of one account.
    final List<Set<PublicKey>> fetchedTogether = new CopyOnWriteArrayList<>();
    final List<PublicKey> fetchedAlone = new CopyOnWriteArrayList<>();
    final List<String> pages = new ArrayList<>();
    /// What each factory of the configuration was given, by its name.
    final Map<String, List<Object>> made = new HashMap<>();
    int connectionChecks;
    /// The accounts the services had subscribed to once the first connection check was over.
    final List<PublicKey> subscribed = new ArrayList<>();

    final ExecutorService taskExecutor = Executors.newVirtualThreadPerTaskExecutor();
    final HttpClient wsHttpClient = HttpClient.newHttpClient();
    final SigningService signingService = stub(SigningService.class, (method, _) -> {
          assertEquals("publicKeyWithRetries", method);
          return CompletableFuture.completedFuture(SERVICE_KEY);
        }
    );
    final TransactionProcessor transactionProcessor = unused(TransactionProcessor.class);
    final EpochInfoService epochInfoService = unused(EpochInfoService.class);
    final TxMonitorService txMonitorService = unused(TxMonitorService.class);
    final InstructionProcessor instructionProcessor = unused(InstructionProcessor.class);
    final ServiceContext serviceContext = unused(ServiceContext.class);
    final ExecutionServiceContext executionServiceContext = unused(ExecutionServiceContext.class);
    final WebSocketManager webSocketManager = stub(WebSocketManager.class, (method, _) -> {
          assertEquals("checkConnection", method);
          ++connectionChecks;
          connect();
          return null;
        }
    );
    final NotifyClient notifyClient = msg -> {
      pages.add(msg);
      return List.of();
    };
    final RpcCaller rpcCaller = RpcCallers.answering(taskExecutor, (method, args) -> switch (method) {
          case "getAccounts" -> {
            @SuppressWarnings("unchecked") final var keys = (List<PublicKey>) args[0];
            fetchedTogether.add(Set.copyOf(keys));
            final var found = new ArrayList<AccountInfo<byte[]>>();
            keys.forEach(key -> found.add(accounts.get(key)));
            yield found;
          }
          case "getAccountInfo" -> {
            fetchedAlone.add((PublicKey) args[0]);
            yield accounts.get((PublicKey) args[0]);
          }
          default -> throw new AssertionError(method);
        }
    );

    Startup() {
      for (final var account : List.of(state(fulfillGrant(NOW + 1)), mint(SHARE_MINT, 6), mint(BASE_ASSET_MINT, 9))) {
        accounts.put(account.pubKey(), account);
      }
      // no other field reaches the expiry of a grant that is over
      final byte[] clock = new byte[Clock.BYTES];
      new Clock(CLOCK_KEY, 130_000_000L, NOW - 100_000L, 300L, 301L, NOW).write(clock, 0);
      accounts.put(CLOCK_KEY, account(CLOCK_KEY, SOLANA.systemProgram(), clock));
    }

    /// Hands a new websocket to each registered consumer, as the manager does before it connects one.
    @SuppressWarnings("unchecked")
    private void connect() {
      final var websocket = stub(SolanaRpcWebsocket.class, (method, args) -> {
            assertEquals("accountSubscribe", method);
            subscribed.add((PublicKey) args[0]);
            return true;
          }
      );
      final var consumers = (Collection<Consumer<SolanaRpcWebsocket>>) made.get("createWebSocketManager").getLast();
      consumers.forEach(consumer -> consumer.accept(websocket));
    }

    private Object made(final String factory, final Object[] args, final Object product) {
      made.put(factory, List.of(args));
      return product;
    }

    SingleAssetFulfillmentServiceEntrypoint start(final boolean dryRun) throws InterruptedException {
      final var config = stub(DelegateServiceConfig.class, (method, args) -> switch (method) {
            case "glamStateKey" -> STATE_KEY;
            case "signingServiceConfig" -> new SigningServiceConfig(null, signingService);
            case "solanaAccounts" -> SOLANA;
            case "formatter" -> ChainItemFormatter.createDefault();
            case "notifyClient" -> notifyClient;
            case "rpcCaller" -> rpcCaller;
            case "maxLamportPriorityFee" -> BigDecimal.valueOf(42_000);
            case "minCheckStateDelay" -> Duration.ofSeconds(7);
            case "maxCheckStateDelay" -> Duration.ofMinutes(3);
            case "createWebSocketManager" -> made(method, args, webSocketManager);
            case "createTransactionProcessor" -> made(method, args, transactionProcessor);
            case "createEpochInfoService" -> epochInfoService;
            case "createTxMonitorService" -> made(method, args, txMonitorService);
            case "createInstructionProcessor" -> made(method, args, instructionProcessor);
            case "createServiceContext" -> made(method, args, serviceContext);
            case "createExecutionServiceContext" -> made(method, args, executionServiceContext);
            default -> throw new AssertionError(method);
          }
      );
      return SingleAssetFulfillmentServiceEntrypoint.createService(
          new FulfillmentServiceConfig(config, true), taskExecutor, wsHttpClient, dryRun
      );
    }

    InstructionService instructionService() {
      return (InstructionService) made.get("createInstructionProcessor").get(1);
    }

    @Override
    public void close() {
      taskExecutor.close();
      wsHttpClient.close();
    }
  }

  @Test
  void aGrantedServiceKeyStartsTheServices() throws InterruptedException {
    try (final var startup = new Startup(); final var log = LogCapture.attach(LOGGER_NAME)) {
      final var service = startup.start(false);

      assertSame(startup.webSocketManager, service.webSocketManager());
      assertSame(startup.epochInfoService, service.epochInfoService());
      assertSame(startup.txMonitorService, service.txMonitorService());
      assertInstanceOf(SingleAssetFulfillmentService.class, service.fulfillmentService());

      // the Clock an expiry is held against is as old as the state account that names the expiry
      assertEquals(List.of(Set.of(STATE_KEY, SHARE_MINT, CLOCK_KEY)), startup.fetchedTogether);
      assertEquals(List.of(BASE_ASSET_MINT), startup.fetchedAlone);

      // the service was registered by the time the first websocket could be created
      assertEquals(1, startup.connectionChecks);
      final var baseAssetAccount = MintContext.createContext(SOLANA, BASE_ASSET_MINT, 9, SOLANA.tokenProgram())
          .ata(SOLANA.associatedTokenAccountProgram(), VAULT.vaultPublicKey());
      assertEquals(List.of(GLAM.requestQueuePDA(SHARE_MINT).publicKey(), baseAssetAccount), startup.subscribed);

      assertSame(startup.wsHttpClient, startup.made.get("createWebSocketManager").getFirst());
      assertEquals(
          List.of(startup.taskExecutor, startup.signingService, SERVICE_KEY, startup.webSocketManager),
          startup.made.get("createTransactionProcessor")
      );
      assertEquals(
          List.of(startup.epochInfoService, startup.webSocketManager, startup.transactionProcessor),
          startup.made.get("createTxMonitorService")
      );
      assertEquals(
          List.of(startup.transactionProcessor, startup.instructionService(), GLAM),
          startup.made.get("createInstructionProcessor")
      );
      assertEquals(List.of(startup.taskExecutor, SERVICE_KEY, GLAM, GLAM), startup.made.get("createServiceContext"));
      assertEquals(
          List.of(startup.serviceContext, startup.epochInfoService, startup.instructionProcessor),
          startup.made.get("createExecutionServiceContext")
      );

      log.assertLogged(Level.INFO, "at most every 7S and at least every 3M.");
      assertEquals(1, log.messages().size(), () -> log.messages().toString());
      assertEquals(List.of(), startup.pages);
    }
  }

  @Test
  void aRealRunSendsThroughRavinasService() throws InterruptedException {
    try (final var startup = new Startup(); final var _ = LogCapture.attach(LOGGER_NAME)) {
      startup.start(false);
      final var service = assertInstanceOf(BaseInstructionService.class, startup.instructionService());
      assertSame(startup.rpcCaller, service.rpcCaller());
      assertSame(startup.transactionProcessor, service.transactionProcessor());
      assertNotNull(service.splClient());
      assertSame(startup.epochInfoService, service.epochInfoService());
      assertSame(startup.txMonitorService, service.txMonitorService());
    }
  }

  /// `DryRunInstructionServiceTests` holds that service to neither signing nor sending.
  @Test
  void aDryRunIsWiredToTheServiceThatOnlySimulates() throws InterruptedException {
    try (final var startup = new Startup(); final var _ = LogCapture.attach(LOGGER_NAME)) {
      assertNotNull(startup.start(true));
      assertEquals(new DryRunInstructionService(startup.transactionProcessor), startup.instructionService());
      assertEquals(1, startup.connectionChecks);
    }
  }

  /// Refuses to start with one page and its ERROR record, before anything is built or connected.
  private static void assertRefused(final Startup startup, final String refusal) throws InterruptedException {
    try (startup; final var log = LogCapture.attach(LOGGER_NAME)) {
      assertNull(startup.start(false));
      assertEquals(1, startup.pages.size(), startup.pages::toString);
      assertTrue(startup.pages.getFirst().startsWith(refusal), startup.pages::toString);
      log.assertLogged(Level.SEVERE, refusal);
      assertEquals(Map.of(), startup.made);
      assertEquals(0, startup.connectionChecks);
    }
  }

  @Test
  void aMissingStateAccountIsRefused() throws InterruptedException {
    final var startup = new Startup();
    startup.accounts.remove(STATE_KEY);
    assertRefused(startup, "Glam account does not exist, exiting.");
  }

  @Test
  void anAccountThatIsNoStateAccountIsRefused() throws InterruptedException {
    final var startup = new Startup();
    startup.accounts.put(STATE_KEY, account(STATE_KEY, SOLANA.tokenProgram(), new byte[TokenAccount.BYTES]));
    assertRefused(startup, "The account at " + STATE_KEY + " is not a Glam state account: IllegalArgumentException");
  }

  @Test
  void aServiceKeyWithoutAnUnexpiredGrantIsRefused() throws InterruptedException {
    for (final var state : List.of(state(), state(fulfillGrant(NOW)))) {
      final var startup = new Startup();
      startup.accounts.put(STATE_KEY, state);
      assertRefused(startup, NO_GRANT);
    }
  }

  @Test
  void aMissingShareMintIsRefused() throws InterruptedException {
    final var startup = new Startup();
    startup.accounts.remove(SHARE_MINT);
    assertRefused(startup, "Glam state " + STATE_KEY + " has no share mint at " + SHARE_MINT + ", exiting.");
  }
}
