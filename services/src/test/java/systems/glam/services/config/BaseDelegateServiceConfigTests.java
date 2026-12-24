package systems.glam.services.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.sava.core.accounts.PublicKey;
import software.sava.core.util.LamportDecimal;
import software.sava.kms.core.signing.SigningService;
import software.sava.rpc.json.http.request.Commitment;
import software.sava.services.solana.epoch.EpochInfoService;
import software.sava.services.solana.transactions.InstructionService;
import software.sava.services.solana.transactions.TransactionProcessor;
import software.sava.services.solana.websocket.WebSocketManager;
import systems.comodal.jsoniter.JsonIterator;
import systems.glam.sdk.GlamAccounts;
import systems.glam.services.ServiceContext;
import systems.glam.services.execution.InstructionProcessor;
import systems.glam.services.tests.RecordingHeartbeat;
import systems.glam.services.tests.Workers;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class BaseDelegateServiceConfigTests {

  private static final String RPC_ENDPOINT = "https://api.mainnet-beta.solana.com";
  private static final String WS_ENDPOINT = "wss://api.mainnet-beta.solana.com";
  private static final PublicKey SERVICE_KEY = PublicKey.fromBase58Encoded("F1oQY1jbdiJyxxeeuMBF2NsUckboyWo6TSXNqzJbrhxs");
  /// More ticks than the configured fetcher's run takes.
  private static final int TICK_BUDGET = 16;

  private static DelegateServiceConfig parseJson(final String json) {
    try (final var httpClient = HttpClient.newHttpClient()) {
      final var parser = new BaseDelegateServiceConfig.ConfigParser(
          Executors.newVirtualThreadPerTaskExecutor(), httpClient
      );
      final var ji = JsonIterator.parse(json);
      ji.testObject(parser);
      return parser.createBaseConfig();
    }
  }

  private static DelegateServiceConfig parseProperties(final Properties properties) {
    return parseProperties("", properties);
  }

  /// Parses every one of `files`, in order, with one parser.
  private static DelegateServiceConfig parseProperties(final String prefix, final Properties... files) {
    try (final var httpClient = HttpClient.newHttpClient()) {
      final var parser = new BaseDelegateServiceConfig.ConfigParser(
          Executors.newVirtualThreadPerTaskExecutor(), httpClient
      );
      for (final var properties : files) {
        parser.parseProperties(prefix, properties);
      }
      return parser.createBaseConfig();
    }
  }

  private static Properties minimalRpcProperties(final String prefix) {
    final var properties = new Properties();
    properties.setProperty(prefix + "rpc.endpoints.0.url", RPC_ENDPOINT);
    properties.setProperty(prefix + "websocket.endpoint", WS_ENDPOINT);
    return properties;
  }

  private static String minimalRpcJson() {
    return """
        "rpc": {
          "endpoints": [
            {"url": "%s"}
          ]
        },
        "websocket": {
          "endpoint": "%s"
        }
        """.formatted(RPC_ENDPOINT, WS_ENDPOINT);
  }

  /// A stand-in whose every call fails: what is built over one below is never run.
  private static <T> T refusing(final Class<T> type) {
    return type.cast(Proxy.newProxyInstance(
        type.getClassLoader(),
        new Class<?>[]{type},
        (proxy, method, args) -> {
          throw new UnsupportedOperationException(method.getName());
        }
    ));
  }

  @Test
  void theInstructionProcessorServesTheDeploymentItIsGiven() {
    // values away from the parser's defaults, so a factory that ignored the config would show
    final var config = parseJson("""
        {
          %s,
          "maxSOLPriorityFee": 0.001,
          "defaultCuBudgetMultiplier": 1.5,
          "maxTransactionRetries": 5
        }
        """.formatted(minimalRpcJson()));
    final var transactionProcessor = refusing(TransactionProcessor.class);
    final var instructionService = refusing(InstructionService.class);

    final var processor = config.createInstructionProcessor(
        transactionProcessor, instructionService, GlamAccounts.MAIN_NET_STAGING
    );
    assertEquals(GlamAccounts.MAIN_NET_STAGING.mintProgram(), processor.mintProgram());
    assertSame(transactionProcessor, processor.transactionProcessor());
    assertSame(instructionService, processor.instructionService());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.001")), processor.maxLamportPriorityFee());
    assertSame(config.notifyClient(), processor.notifyClient());
    assertEquals(1.5, processor.cuBudgetMultiplier(), 0.001);
    assertEquals(5, processor.maxRetries());
  }

  @Test
  void theTransactionServicesCarryTheConfiguration() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("formatter.sig", "sig=%s");
    properties.setProperty("formatter.address", "addr=%s");
    properties.setProperty("rpcCallWeights.getProgramAccounts", "7");
    properties.setProperty("epochService.defaultMillisPerSlot", "417");
    properties.setProperty("txMonitor.minSleepBetweenSigStatusPolling", "PT3S");
    final var config = parseProperties(properties);
    final var webSocketManager = refusing(WebSocketManager.class);

    final var processor = config.createTransactionProcessor(
        refusing(ExecutorService.class), refusing(SigningService.class), SERVICE_KEY, webSocketManager
    );
    assertEquals(SERVICE_KEY, processor.feePayer());
    assertEquals("sig=%s", processor.formatter().sigFormat());
    assertSame(config.formatter(), processor.formatter());
    assertEquals(7, processor.callWeights().getProgramAccounts());
    assertSame(config.rpcCaller().callWeights(), processor.callWeights());
    assertSame(config.solanaAccounts(), processor.solanaAccounts());
    assertSame(webSocketManager, processor.webSocketManager());

    final var epochInfoService = config.createEpochInfoService();
    assertEquals(417, epochInfoService.defaultMillisPerSlot());

    // a monitor answers none of what it was built from
    final var txMonitor = config.createTxMonitorService(epochInfoService, webSocketManager, processor);
    assertNotNull(txMonitor);
    assertFalse(txMonitor.stopped());
  }

  @Test
  void theExecutionContextDelegatesToWhatItIsGiven() {
    final var config = parseProperties(minimalRpcProperties(""));
    final var epochInfoService = refusing(EpochInfoService.class);
    final var instructionProcessor = refusing(InstructionProcessor.class);

    final var context = config.createExecutionServiceContext(
        refusing(ServiceContext.class), epochInfoService, instructionProcessor
    );
    assertSame(epochInfoService, context.epochInfoService());
    assertSame(instructionProcessor, context.instructionProcessor());
    // the refusal is the service context's own, so the call reached it
    final var refusal = assertThrows(UnsupportedOperationException.class, context::feePayerBalanceLow);
    assertEquals("feePayerBalanceLow", refusal.getMessage());
  }

  @Test
  void testJsonDefaults() {
    final var json = """
        {
          %s
        }
        """.formatted(minimalRpcJson());
    final var config = parseJson(json);

    assertEquals(PublicKey.NONE, config.glamStateKey());
    assertNull(config.signingServiceConfig());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.00042")), config.maxLamportPriorityFee());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.05")).toBigInteger(), config.warnFeePayerBalance());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.01")).toBigInteger(), config.minFeePayerBalance());
    assertEquals(Duration.ofSeconds(15), config.minCheckStateDelay());
    assertEquals(Duration.ofMinutes(5), config.maxCheckStateDelay());
    assertEquals(1.13, config.defaultCuBudgetMultiplier(), 0.001);
    assertEquals(3, config.maxTransactionRetries());
    // batching is on unless configured off, at sava-rpc's ceiling, with no budget declared
    assertEquals(4_096, config.websocketSubscribeBatchBytes());
    assertEquals(0, config.websocketSingleSubscribeBudget());
    assertEquals(List.of(), config.hikariPropertiesFiles());
    assertNull(config.epochServiceConfig());
    assertNull(config.txMonitorConfig());
    assertNotNull(config.accountFetcherConfig());
    assertNotNull(config.defensivePollingConfig());
  }

  @Test
  void testPropertiesDefaults() {
    final var properties = minimalRpcProperties("");
    final var config = parseProperties(properties);

    assertEquals(PublicKey.NONE, config.glamStateKey());
    assertNull(config.signingServiceConfig());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.00042")), config.maxLamportPriorityFee());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.05")).toBigInteger(), config.warnFeePayerBalance());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.01")).toBigInteger(), config.minFeePayerBalance());
    assertEquals(Duration.ofSeconds(15), config.minCheckStateDelay());
    assertEquals(Duration.ofMinutes(5), config.maxCheckStateDelay());
    assertEquals(1.13, config.defaultCuBudgetMultiplier(), 0.001);
    assertEquals(3, config.maxTransactionRetries());
    // batching is on unless configured off, at sava-rpc's ceiling, with no budget declared
    assertEquals(4_096, config.websocketSubscribeBatchBytes());
    assertEquals(0, config.websocketSingleSubscribeBudget());
    assertEquals(List.of(), config.hikariPropertiesFiles());
    assertNull(config.epochServiceConfig());
    assertNull(config.txMonitorConfig());
    assertNotNull(config.accountFetcherConfig());
    assertNotNull(config.defensivePollingConfig());
    // absent sections with no synthesized default stay null
    assertNull(config.formatter());
    assertNull(config.feeProviders());
  }

  @Test
  void theConfiguredAccountFetcherCarriesTheSupervisorsHeartbeat() throws InterruptedException {
    final var properties = minimalRpcProperties("");
    // the polling floor, so the idle fetcher's own sleeps stay negligible
    properties.setProperty("accountFetcher.fetchDelay", "PT0.001S");
    final var config = parseProperties(properties);
    // the original overload still builds a fetcher, backed by the NONE heartbeat
    assertNotNull(config.createAccountFetcher(Set.of()));

    // an idle polling fetcher touches no RPC: it only sleeps and ticks, and the
    // second tick interrupts it, so the heartbeat must have reached the loop
    final var heartbeat = new RecordingHeartbeat(2);
    final var fetcher = config.createAccountFetcher(Set.of(), () -> {
          heartbeat.tick();
          // a loop that lost its sleep reads no interrupt: this throw ends it on its own thread
          if (heartbeat.ticks() > TICK_BUDGET) {
            throw new AssertionError("the configured fetcher ticked on past its interrupt: tick " + heartbeat.ticks());
          }
        }
    );
    final var run = new FutureTask<Void>(fetcher::run, null);
    final var worker = new Thread(run, "configured-account-fetcher");
    worker.start();
    Workers.joinWithin(worker, "the configured fetcher never ticked the supplied heartbeat");
    assertDoesNotThrow(() -> run.get(), "run() threw");
    assertEquals(2, heartbeat.ticks());
  }

  @Test
  void anAbsentRpcSectionLeavesTheBalancerUnbuilt() {
    final var properties = new Properties();
    properties.setProperty("websocket.endpoint", WS_ENDPOINT);
    final var config = parseProperties(properties);
    // no rpc section: nothing may be parsed from the empty prefix
    assertNull(config.rpcCaller().rpcClients());
    assertNull(config.sendClients());
  }

  @Test
  void aSigningServiceSectionIsParsed() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("signingService.factoryClass", "software.sava.kms.core.signing.MemorySignerFactory");
    properties.setProperty("signingService.config.encoding", "base58PrivateKey");
    properties.setProperty("signingService.config.secret", "So11111111111111111111111111111111111111112");
    final var config = parseProperties(properties);
    final var signingServiceConfig = config.signingServiceConfig();
    assertNotNull(signingServiceConfig);
    assertNotNull(signingServiceConfig.signingService());
  }

  @Test
  void aNotificationHooksSectionBuildsARealNotifyClient() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("notificationHooks.0.endpoint", "http://localhost:9/hook");
    properties.setProperty("notificationHooks.0.bodyFormat", "{\"text\":\"%s\"}");
    final var config = parseProperties(properties);
    // one webhook => one pending post per notification; the noop default posts none
    assertEquals(1, config.notifyClient().postMsg("glam-test").size());
  }

  @Test
  void aHeliusSectionBuildsFeeProviders() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("helius.url", "https://mainnet.helius-rpc.com/?api-key=test");
    properties.setProperty("helius.capacity.maxCapacity", "2");
    properties.setProperty("helius.capacity.resetDuration", "PT1S");
    properties.setProperty("helius.capacity.minCapacityDuration", "PT13S");
    final var config = parseProperties(properties);
    assertNotNull(config.feeProviders());
  }

  @Test
  void aDefensivePollingJsonSectionParsesEveryField() {
    final var json = """
        {
          %s,
          "defensivePolling": {
            "globalConfig": "PT1M30S",
            "glamStateAccounts": "PT2M",
            "stakePools": "PT4M",
            "kaminoScope": "PT5M"
          }
        }
        """.formatted(minimalRpcJson());
    final var config = parseJson(json);
    final var polling = config.defensivePollingConfig();
    assertEquals(Duration.ofSeconds(90), polling.globalConfig());
    assertEquals(Duration.ofMinutes(2), polling.glamStateAccounts());
    assertEquals(Duration.ofMinutes(4), polling.stakePools());
    assertEquals(Duration.ofMinutes(5), polling.kaminoScope());
  }

  @Test
  void anUnknownDefensivePollingFieldIsAnError() {
    final var json = """
        {
          %s,
          "defensivePolling": {
            "globalConfig": "PT1M30S",
            "globalCfg": "PT9M"
          }
        }
        """.formatted(minimalRpcJson());
    // a misspelled field must fail loudly, not silently land in another slot
    final var error = assertThrows(IllegalStateException.class, () -> parseJson(json));
    assertTrue(error.getMessage().contains("globalCfg"), error.getMessage());
  }

  @Test
  void anAbsentWebsocketSectionStaysNull() {
    // every other test supplies a websocket, so its absent direction needs its
    // own case; the rpc balancer, by contrast, must always be built
    final var properties = new Properties();
    properties.setProperty("rpc.endpoints.0.url", RPC_ENDPOINT);
    final var config = parseProperties(properties);
    assertNull(config.websocketConfig());
    assertNotNull(config.rpcCaller().rpcClients());
  }

  @Test
  void testPropertiesOptionalSections() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("glamStateKey", "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");
    properties.setProperty("minCheckStateDelay", "PT30S");
    properties.setProperty("maxCheckStateDelay", "PT10M");
    properties.setProperty("serviceBackoff.strategy", "single");
    properties.setProperty("serviceBackoff.initialRetryDelay", "PT2S");
    properties.setProperty("formatter.sig", "sig=%s");
    properties.setProperty("formatter.address", "addr=%s");
    properties.setProperty("rpcCallWeights.getProgramAccounts", "7");
    properties.setProperty("rpcCallWeights.getTransaction", "3");
    properties.setProperty("rpcCallWeights.sendTransaction", "5");
    properties.setProperty("sendRPC.endpoints.0.url", RPC_ENDPOINT);
    properties.setProperty("defensivePolling.globalConfig", "PT7M");

    final var config = parseProperties(properties);

    // each optional section must have been parsed, not skipped
    assertEquals(PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"), config.glamStateKey());
    assertEquals(Duration.ofSeconds(30), config.minCheckStateDelay());
    assertEquals(Duration.ofMinutes(10), config.maxCheckStateDelay());
    final var backoff = config.serviceBackoff();
    assertNotNull(backoff);
    // single strategy: a constant delay, unlike the fibonacci default
    assertEquals(2_000L, backoff.delay(1, java.util.concurrent.TimeUnit.MILLISECONDS));
    assertEquals(2_000L, backoff.delay(5, java.util.concurrent.TimeUnit.MILLISECONDS));

    assertEquals("sig=%s", config.formatter().sigFormat());
    assertEquals("addr=%s", config.formatter().addressFormat());
    assertEquals(7, config.rpcCaller().callWeights().getProgramAccounts());
    assertEquals(3, config.rpcCaller().callWeights().getTransaction());
    assertEquals(5, config.rpcCaller().callWeights().sendTransaction());
    // a configured sendRPC is its own balancer, not the rpc fallback
    assertNotNull(config.sendClients());
    assertNotSame(config.rpcCaller().rpcClients(), config.sendClients());
    // the websocket endpoint must survive the round trip, not just be non-null
    assertNotNull(config.websocketConfig());
    assertEquals(WS_ENDPOINT, config.websocketConfig().endpoint().toString());
    // a configured defensive-polling value beats its default
    assertEquals(Duration.ofMinutes(7), config.defensivePollingConfig().globalConfig());
  }

  @Test
  void testJsonOptionalSections() {
    final var json = """
        {
          %s,
          "rpcCallWeights": {
            "getProgramAccounts": 7,
            "getTransaction": 3,
            "sendTransaction": 5
          },
          "sendRPC": {
            "endpoints": [
              {"url": "%s"}
            ]
          },
          "helius": {
            "url": "https://mainnet.helius-rpc.com/?api-key=test"
          }
        }
        """.formatted(minimalRpcJson(), RPC_ENDPOINT);
    final var config = parseJson(json);

    // each section must reach its own parser
    assertEquals(7, config.rpcCaller().callWeights().getProgramAccounts());
    assertEquals(3, config.rpcCaller().callWeights().getTransaction());
    assertEquals(5, config.rpcCaller().callWeights().sendTransaction());
    // a configured sendRPC is its own balancer, not the rpc fallback
    assertNotNull(config.sendClients());
    assertNotSame(config.rpcCaller().rpcClients(), config.sendClients());
    assertNotNull(config.feeProviders());
  }

  @Test
  void aTableCacheSectionIsAnError() {
    // lookup tables are no longer supported: a config that still carries the
    // section must fail loudly at startup, not be silently ignored
    final var json = """
        {
          %s,
          "tableCache": {
            "initialCapacity": 64
          }
        }
        """.formatted(minimalRpcJson());
    final var error = assertThrows(IllegalStateException.class, () -> parseJson(json));
    assertTrue(error.getMessage().contains("tableCache"), error.getMessage());
  }

  @Test
  void testPropertiesOptionalSectionsAbsent() {
    final var config = parseProperties(minimalRpcProperties(""));
    // absent sections must be left null/default, not parsed from nothing;
    // serviceBackoff falls back to a FIBONACCI default — an accidentally
    // parsed empty section would default to exponential, whose sequence
    // diverges at the third step (3s vs 4s)
    assertNotNull(config.serviceBackoff());
    assertEquals(3L, config.serviceBackoff().delay(3, java.util.concurrent.TimeUnit.SECONDS));
    assertNull(config.rpcCaller().callWeights());
    // sendRPC falls back to the primary rpc balancer
    assertSame(config.rpcCaller().rpcClients(), config.sendClients());
    // absent hooks produce a no-op notify client rather than null
    assertEquals(List.of(), config.notifyClient().postMsg("glam-test"));
  }

  /// One parser may be fed several files. A section or a top-level setting that a later one does
  /// not name stays.
  @Test
  void aLaterFileKeepsWhatItLeavesOut() {
    final var first = minimalRpcProperties("");
    first.setProperty("notificationHooks.0.endpoint", "http://localhost:9/hook");
    first.setProperty("notificationHooks.0.bodyFormat", "{\"text\":\"%s\"}");
    first.setProperty("accountFetcher.fetchDelay", "PT9S");
    first.setProperty("defensivePolling.globalConfig", "PT7M");
    first.setProperty("minCheckStateDelay", "PT31S");
    first.setProperty("maxCheckStateDelay", "PT11M");
    first.setProperty("maxTransactionRetries", "5");
    // not empty: a file without any key matches no section prefix whatever the parser asks of it
    final var second = new Properties();
    second.setProperty("maxTransactionRetries", "7");

    final var config = parseProperties("", first, second);

    assertEquals(7, config.maxTransactionRetries());
    assertEquals(1, config.notifyClient().postMsg("glam-test").size());
    assertEquals(Duration.ofSeconds(9), config.accountFetcherConfig().fetchDelay());
    assertEquals(Duration.ofMinutes(7), config.defensivePollingConfig().globalConfig());
    assertEquals(Duration.ofSeconds(31), config.minCheckStateDelay());
    assertEquals(Duration.ofMinutes(11), config.maxCheckStateDelay());
  }

  @Test
  void testJsonScalarFields() {
    final var glamKey = "11111111111111111111111111111111";
    final var json = """
        {
          %s,
          "glamStateKey": "%s",
          "cacheDirectory": "/tmp/test-cache",
          "maxSOLPriorityFee": 0.001,
          "warnFeePayerBalance": 0.1,
          "minFeePayerBalance": 0.02,
          "minCheckStateDelay": "PT30S",
          "maxCheckStateDelay": "PT10M",
          "defaultCuBudgetMultiplier": 1.5,
          "maxTransactionRetries": 5,
          "websocketSubscribeBatchBytes": 2048,
          "websocketSingleSubscribeBudget": 100,
          "hikariPropertiesFiles": ["db1.properties", "db2.properties"]
        }
        """.formatted(minimalRpcJson(), glamKey);
    final var config = parseJson(json);

    assertEquals(PublicKey.fromBase58Encoded(glamKey), config.glamStateKey());
    assertEquals(Path.of("/tmp/test-cache"), config.cacheDirectory());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.001")), config.maxLamportPriorityFee());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.1")).toBigInteger(), config.warnFeePayerBalance());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.02")).toBigInteger(), config.minFeePayerBalance());
    assertEquals(Duration.ofSeconds(30), config.minCheckStateDelay());
    assertEquals(Duration.ofMinutes(10), config.maxCheckStateDelay());
    assertEquals(1.5, config.defaultCuBudgetMultiplier(), 0.001);
    assertEquals(5, config.maxTransactionRetries());
    assertEquals(2_048, config.websocketSubscribeBatchBytes());
    assertEquals(100, config.websocketSingleSubscribeBudget());
    assertEquals(List.of("db1.properties", "db2.properties"), config.hikariPropertiesFiles());
  }

  @Test
  void testPropertiesScalarFields() {
    final var glamKey = "11111111111111111111111111111111";
    final var properties = minimalRpcProperties("");
    properties.setProperty("glamStateKey", glamKey);
    properties.setProperty("cacheDirectory", "/tmp/test-cache");
    properties.setProperty("maxSOLPriorityFee", "0.001");
    properties.setProperty("warnFeePayerBalance", "0.1");
    properties.setProperty("minFeePayerBalance", "0.02");
    properties.setProperty("minCheckStateDelay", "PT30S");
    properties.setProperty("maxCheckStateDelay", "PT10M");
    properties.setProperty("defaultCuBudgetMultiplier", "1.5");
    properties.setProperty("maxTransactionRetries", "5");
    properties.setProperty("websocketSubscribeBatchBytes", "2048");
    properties.setProperty("websocketSingleSubscribeBudget", "100");
    properties.setProperty("hikariPropertiesFiles", "db1.properties,db2.properties");

    final var config = parseProperties(properties);

    assertEquals(PublicKey.fromBase58Encoded(glamKey), config.glamStateKey());
    assertEquals(Path.of("/tmp/test-cache"), config.cacheDirectory());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.001")), config.maxLamportPriorityFee());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.1")).toBigInteger(), config.warnFeePayerBalance());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.02")).toBigInteger(), config.minFeePayerBalance());
    assertEquals(Duration.ofSeconds(30), config.minCheckStateDelay());
    assertEquals(Duration.ofMinutes(10), config.maxCheckStateDelay());
    assertEquals(1.5, config.defaultCuBudgetMultiplier(), 0.001);
    assertEquals(5, config.maxTransactionRetries());
    assertEquals(2_048, config.websocketSubscribeBatchBytes());
    assertEquals(100, config.websocketSingleSubscribeBudget());
    assertEquals(List.of("db1.properties", "db2.properties"), config.hikariPropertiesFiles());
  }

  @Test
  void testPropertiesWithPrefix() {
    final var glamKey = "11111111111111111111111111111111";
    final var properties = minimalRpcProperties("svc.");
    properties.setProperty("svc.glamStateKey", glamKey);
    properties.setProperty("svc.cacheDirectory", "/tmp/prefix-cache");
    properties.setProperty("svc.maxSOLPriorityFee", "0.002");
    properties.setProperty("svc.defaultCuBudgetMultiplier", "2.0");
    properties.setProperty("svc.maxTransactionRetries", "7");
    properties.setProperty("svc.websocketSubscribeBatchBytes", "1024");
    properties.setProperty("svc.websocketSingleSubscribeBudget", "50");

    final var config = parseProperties("svc", properties);

    assertEquals(PublicKey.fromBase58Encoded(glamKey), config.glamStateKey());
    assertEquals(Path.of("/tmp/prefix-cache"), config.cacheDirectory());
    assertEquals(LamportDecimal.fromBigDecimal(new BigDecimal("0.002")), config.maxLamportPriorityFee());
    assertEquals(2.0, config.defaultCuBudgetMultiplier(), 0.001);
    assertEquals(7, config.maxTransactionRetries());
    assertEquals(1_024, config.websocketSubscribeBatchBytes());
    assertEquals(50, config.websocketSingleSubscribeBudget());
  }

  @Test
  void testJsonEpochServiceConfig() {
    final var json = """
        {
          %s,
          "epochService": {
            "defaultMillisPerSlot": 500,
            "minMillisPerSlot": 380,
            "maxMillisPerSlot": 600,
            "slotSampleWindow": "PT30M",
            "fetchSlotSamplesDelay": "PT10M",
            "fetchEpochInfoAfterEndDelay": "PT2S"
          }
        }
        """.formatted(minimalRpcJson());
    final var config = parseJson(json);
    final var epoch = config.epochServiceConfig();

    assertEquals(500, epoch.defaultMillisPerSlot());
    assertEquals(380, epoch.minMillisPerSlot());
    assertEquals(600, epoch.maxMillisPerSlot());
    assertEquals(Duration.ofMinutes(30), epoch.slotSampleWindow());
    assertEquals(Duration.ofMinutes(10), epoch.fetchSlotSamplesDelay());
    assertEquals(Duration.ofSeconds(2), epoch.fetchEpochInfoAfterEndDelay());
  }

  @Test
  void testPropertiesEpochServiceConfig() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("epochService.defaultMillisPerSlot", "500");
    properties.setProperty("epochService.minMillisPerSlot", "380");
    properties.setProperty("epochService.maxMillisPerSlot", "600");
    properties.setProperty("epochService.slotSampleWindow", "PT30M");
    properties.setProperty("epochService.fetchSlotSamplesDelay", "PT10M");
    properties.setProperty("epochService.fetchEpochInfoAfterEndDelay", "PT2S");

    final var config = parseProperties(properties);
    final var epoch = config.epochServiceConfig();

    assertEquals(500, epoch.defaultMillisPerSlot());
    assertEquals(380, epoch.minMillisPerSlot());
    assertEquals(600, epoch.maxMillisPerSlot());
    assertEquals(Duration.ofMinutes(30), epoch.slotSampleWindow());
    assertEquals(Duration.ofMinutes(10), epoch.fetchSlotSamplesDelay());
    assertEquals(Duration.ofSeconds(2), epoch.fetchEpochInfoAfterEndDelay());
  }

  @Test
  void testJsonTxMonitorConfig() {
    final var json = """
        {
          %s,
          "txMonitor": {
            "minSleepBetweenSigStatusPolling": "PT3S",
            "webSocketConfirmationTimeout": "PT45S",
            "retrySendDelay": "PT5S",
            "minBlocksRemainingToResend": 10
          }
        }
        """.formatted(minimalRpcJson());
    final var config = parseJson(json);
    final var txMonitor = config.txMonitorConfig();

    assertEquals(Duration.ofSeconds(3), txMonitor.minSleepBetweenSigStatusPolling());
    assertEquals(Duration.ofSeconds(45), txMonitor.webSocketConfirmationTimeout());
    assertEquals(Duration.ofSeconds(5), txMonitor.retrySendDelay());
    assertEquals(10, txMonitor.minBlocksRemainingToResend());
  }

  @Test
  void testPropertiesTxMonitorConfig() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("txMonitor.minSleepBetweenSigStatusPolling", "PT3S");
    properties.setProperty("txMonitor.webSocketConfirmationTimeout", "PT45S");
    properties.setProperty("txMonitor.retrySendDelay", "PT5S");
    properties.setProperty("txMonitor.minBlocksRemainingToResend", "10");

    final var config = parseProperties(properties);
    final var txMonitor = config.txMonitorConfig();

    assertEquals(Duration.ofSeconds(3), txMonitor.minSleepBetweenSigStatusPolling());
    assertEquals(Duration.ofSeconds(45), txMonitor.webSocketConfirmationTimeout());
    assertEquals(Duration.ofSeconds(5), txMonitor.retrySendDelay());
    assertEquals(10, txMonitor.minBlocksRemainingToResend());
  }

  @Test
  void testJsonAccountFetcherConfig() {
    final var json = """
        {
          %s,
          "accountFetcher": {
            "fetchDelay": "PT10S",
            "reactive": true
          }
        }
        """.formatted(minimalRpcJson());
    final var config = parseJson(json);
    final var fetcher = config.accountFetcherConfig();

    assertEquals(Duration.ofSeconds(10), fetcher.fetchDelay());
    assertTrue(fetcher.reactive());
  }

  @Test
  void testPropertiesAccountFetcherConfig() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("accountFetcher.fetchDelay", "PT10S");
    properties.setProperty("accountFetcher.reactive", "true");

    final var config = parseProperties(properties);
    final var fetcher = config.accountFetcherConfig();

    assertEquals(Duration.ofSeconds(10), fetcher.fetchDelay());
    assertTrue(fetcher.reactive());
  }

  @Test
  void testJsonDefensivePollingConfig() {
    final var json = """
        {
          %s,
          "defensivePolling": {
            "globalConfig": "PT2M",
            "glamStateAccounts": "PT4H",
            "stakePools": "PT6H",
            "kaminoScope": "PT3H"
          }
        }
        """.formatted(minimalRpcJson());
    final var config = parseJson(json);
    final var polling = config.defensivePollingConfig();

    assertEquals(Duration.ofMinutes(2), polling.globalConfig());
    assertEquals(Duration.ofHours(4), polling.glamStateAccounts());
    assertEquals(Duration.ofHours(6), polling.stakePools());
    assertEquals(Duration.ofHours(3), polling.kaminoScope());
  }

  @Test
  void testPropertiesDefensivePollingConfig() {
    final var properties = minimalRpcProperties("");
    properties.setProperty("defensivePolling.globalConfig", "PT2M");
    properties.setProperty("defensivePolling.glamStateAccounts", "PT4H");
    properties.setProperty("defensivePolling.stakePools", "PT6H");
    properties.setProperty("defensivePolling.kaminoScope", "PT3H");

    final var config = parseProperties(properties);
    final var polling = config.defensivePollingConfig();

    assertEquals(Duration.ofMinutes(2), polling.globalConfig());
    assertEquals(Duration.ofHours(4), polling.glamStateAccounts());
    assertEquals(Duration.ofHours(6), polling.stakePools());
    assertEquals(Duration.ofHours(3), polling.kaminoScope());
  }

  @Test
  void testJsonAndPropertiesProduceSameConfig() {
    final var glamKey = "11111111111111111111111111111111";
    final var json = """
        {
          %s,
          "glamStateKey": "%s",
          "cacheDirectory": "/tmp/test-cache",
          "maxSOLPriorityFee": 0.001,
          "warnFeePayerBalance": 0.1,
          "minFeePayerBalance": 0.02,
          "minCheckStateDelay": "PT30S",
          "maxCheckStateDelay": "PT10M",
          "defaultCuBudgetMultiplier": 1.5,
          "maxTransactionRetries": 5,
          "websocketSubscribeBatchBytes": 2048,
          "websocketSingleSubscribeBudget": 100,
          "epochService": {
            "defaultMillisPerSlot": 500,
            "slotSampleWindow": "PT30M",
            "fetchSlotSamplesDelay": "PT10M",
            "fetchEpochInfoAfterEndDelay": "PT2S"
          },
          "txMonitor": {
            "minSleepBetweenSigStatusPolling": "PT3S",
            "webSocketConfirmationTimeout": "PT45S",
            "retrySendDelay": "PT5S",
            "minBlocksRemainingToResend": 10
          },
          "accountFetcher": {
            "fetchDelay": "PT10S",
            "reactive": true
          },
          "defensivePolling": {
            "globalConfig": "PT2M",
            "glamStateAccounts": "PT4H"
          }
        }
        """.formatted(minimalRpcJson(), glamKey);

    final var properties = minimalRpcProperties("");
    properties.setProperty("glamStateKey", glamKey);
    properties.setProperty("cacheDirectory", "/tmp/test-cache");
    properties.setProperty("maxSOLPriorityFee", "0.001");
    properties.setProperty("warnFeePayerBalance", "0.1");
    properties.setProperty("minFeePayerBalance", "0.02");
    properties.setProperty("minCheckStateDelay", "PT30S");
    properties.setProperty("maxCheckStateDelay", "PT10M");
    properties.setProperty("defaultCuBudgetMultiplier", "1.5");
    properties.setProperty("maxTransactionRetries", "5");
    properties.setProperty("websocketSubscribeBatchBytes", "2048");
    properties.setProperty("websocketSingleSubscribeBudget", "100");
    properties.setProperty("epochService.defaultMillisPerSlot", "500");
    properties.setProperty("epochService.slotSampleWindow", "PT30M");
    properties.setProperty("epochService.fetchSlotSamplesDelay", "PT10M");
    properties.setProperty("epochService.fetchEpochInfoAfterEndDelay", "PT2S");
    properties.setProperty("txMonitor.minSleepBetweenSigStatusPolling", "PT3S");
    properties.setProperty("txMonitor.webSocketConfirmationTimeout", "PT45S");
    properties.setProperty("txMonitor.retrySendDelay", "PT5S");
    properties.setProperty("txMonitor.minBlocksRemainingToResend", "10");
    properties.setProperty("accountFetcher.fetchDelay", "PT10S");
    properties.setProperty("accountFetcher.reactive", "true");
    properties.setProperty("defensivePolling.globalConfig", "PT2M");
    properties.setProperty("defensivePolling.glamStateAccounts", "PT4H");

    final var jsonConfig = parseJson(json);
    final var propsConfig = parseProperties(properties);

    assertEquals(jsonConfig.glamStateKey(), propsConfig.glamStateKey());
    assertEquals(jsonConfig.cacheDirectory(), propsConfig.cacheDirectory());
    assertEquals(jsonConfig.maxLamportPriorityFee(), propsConfig.maxLamportPriorityFee());
    assertEquals(jsonConfig.warnFeePayerBalance(), propsConfig.warnFeePayerBalance());
    assertEquals(jsonConfig.minFeePayerBalance(), propsConfig.minFeePayerBalance());
    assertEquals(jsonConfig.minCheckStateDelay(), propsConfig.minCheckStateDelay());
    assertEquals(jsonConfig.maxCheckStateDelay(), propsConfig.maxCheckStateDelay());
    assertEquals(jsonConfig.defaultCuBudgetMultiplier(), propsConfig.defaultCuBudgetMultiplier(), 0.001);
    assertEquals(jsonConfig.maxTransactionRetries(), propsConfig.maxTransactionRetries());
    assertEquals(jsonConfig.websocketSubscribeBatchBytes(), propsConfig.websocketSubscribeBatchBytes());
    assertEquals(jsonConfig.websocketSingleSubscribeBudget(), propsConfig.websocketSingleSubscribeBudget());

    final var jsonEpoch = jsonConfig.epochServiceConfig();
    final var propsEpoch = propsConfig.epochServiceConfig();
    assertEquals(jsonEpoch.defaultMillisPerSlot(), propsEpoch.defaultMillisPerSlot());
    assertEquals(jsonEpoch.slotSampleWindow(), propsEpoch.slotSampleWindow());
    assertEquals(jsonEpoch.fetchSlotSamplesDelay(), propsEpoch.fetchSlotSamplesDelay());
    assertEquals(jsonEpoch.fetchEpochInfoAfterEndDelay(), propsEpoch.fetchEpochInfoAfterEndDelay());

    final var jsonTx = jsonConfig.txMonitorConfig();
    final var propsTx = propsConfig.txMonitorConfig();
    assertEquals(jsonTx.minSleepBetweenSigStatusPolling(), propsTx.minSleepBetweenSigStatusPolling());
    assertEquals(jsonTx.webSocketConfirmationTimeout(), propsTx.webSocketConfirmationTimeout());
    assertEquals(jsonTx.retrySendDelay(), propsTx.retrySendDelay());
    assertEquals(jsonTx.minBlocksRemainingToResend(), propsTx.minBlocksRemainingToResend());

    final var jsonFetcher = jsonConfig.accountFetcherConfig();
    final var propsFetcher = propsConfig.accountFetcherConfig();
    assertEquals(jsonFetcher.fetchDelay(), propsFetcher.fetchDelay());
    assertEquals(jsonFetcher.reactive(), propsFetcher.reactive());

    final var jsonPolling = jsonConfig.defensivePollingConfig();
    final var propsPolling = propsConfig.defensivePollingConfig();
    assertEquals(jsonPolling.globalConfig(), propsPolling.globalConfig());
    assertEquals(jsonPolling.glamStateAccounts(), propsPolling.glamStateAccounts());
  }

  /// `WS_ENDPOINT` is the public Agave endpoint, one known to read a batch, so the prototype
  /// keeps the batching the configuration names; the test after the next holds the other case.
  @Test
  void theWebSocketPrototypeCarriesTheEndpointTheTransportAndTheConfiguredBatching() {
    final var properties = minimalRpcProperties("");
    // away from the parser's defaults (4,096 and 0), from sava-rpc's (0 and 0) and from each other
    properties.setProperty("websocketSubscribeBatchBytes", "1024");
    properties.setProperty("websocketSingleSubscribeBudget", "100");
    final var config = parseProperties(properties);
    // a client of this test's own: the parse helper closes the one it parses with
    try (final var wsHttpClient = HttpClient.newHttpClient()) {
      final var transport = wsHttpClient.newWebSocketBuilder();
      final var prototype = config.createWebSocketPrototype(transport);
      assertEquals(WS_ENDPOINT, prototype.wsUri().toString());
      assertSame(transport, prototype.webSocketBuilder());
      // the prototype sets no commitment: this holds the one a sava-rpc builder starts with, so
      // a change of that default fails here instead of moving every subscription
      assertEquals(Commitment.FINALIZED, prototype.commitment());
      assertEquals(1_024, prototype.subscribeBatchBytes());
      assertEquals(100, prototype.singleSubscribeBudget());
      // a manager consumes the builder it is given, so every call answers its own, over a
      // transport of its own
      assertNotSame(prototype, config.createWebSocketPrototype(wsHttpClient.newWebSocketBuilder()));
    }
  }

  @Test
  void aConfigThatNamesNoCapBatchesAtTheCeilingAndZeroTurnsBatchingOff() {
    final var byDefault = parseJson("""
        {
          %s
        }
        """.formatted(minimalRpcJson()));
    final var turnedOff = parseJson("""
        {
          %s,
          "websocketSubscribeBatchBytes": 0
        }
        """.formatted(minimalRpcJson()));
    assertEquals(0, turnedOff.websocketSubscribeBatchBytes());
    try (final var wsHttpClient = HttpClient.newHttpClient()) {
      final var batching = byDefault.createWebSocketPrototype(wsHttpClient.newWebSocketBuilder());
      assertEquals(4_096, batching.subscribeBatchBytes());
      assertEquals(0, batching.singleSubscribeBudget());
      // 0 is sava-rpc's own "off", and also what its builder starts with: this leg holds the off
      // switch as the behaviour it documents, and the legs above hold the call that sets the cap
      assertEquals(0, turnedOff.createWebSocketPrototype(wsHttpClient.newWebSocketBuilder()).subscribeBatchBytes());
    }
  }

  /// At an endpoint not known to read a batch, Helius' standard websocket here, the prototype
  /// batches nothing: under the parser's default cap, and under a cap the configuration names,
  /// which cannot turn batching on there. The accessors still answer what the configuration
  /// names, and the budget, which sava-rpc reads only while batching is on, is passed through.
  @Test
  void atAnEndpointNotKnownToReadABatchThePrototypeBatchesNothingWhateverIsConfigured() {
    final var endpoint = "wss://mainnet.helius-rpc.com/?api-key=config-test";
    final var byDefault = minimalRpcProperties("");
    byDefault.setProperty("websocket.endpoint", endpoint);
    final var defaultConfig = parseProperties(byDefault);
    assertEquals(4_096, defaultConfig.websocketSubscribeBatchBytes());

    final var named = minimalRpcProperties("");
    named.setProperty("websocket.endpoint", endpoint);
    named.setProperty("websocketSubscribeBatchBytes", "1024");
    named.setProperty("websocketSingleSubscribeBudget", "100");
    final var namedConfig = parseProperties(named);
    assertEquals(1_024, namedConfig.websocketSubscribeBatchBytes());
    assertEquals(100, namedConfig.websocketSingleSubscribeBudget());

    try (final var wsHttpClient = HttpClient.newHttpClient()) {
      final var unbatched = defaultConfig.createWebSocketPrototype(wsHttpClient.newWebSocketBuilder());
      assertEquals(endpoint, unbatched.wsUri().toString());
      assertEquals(0, unbatched.subscribeBatchBytes());

      final var transport = wsHttpClient.newWebSocketBuilder();
      final var stillUnbatched = namedConfig.createWebSocketPrototype(transport);
      assertEquals(endpoint, stillUnbatched.wsUri().toString());
      assertSame(transport, stillUnbatched.webSocketBuilder());
      assertEquals(Commitment.FINALIZED, stillUnbatched.commitment());
      assertEquals(0, stillUnbatched.subscribeBatchBytes());
      assertEquals(100, stillUnbatched.singleSubscribeBudget());
    }
  }

  @Test
  void aSubscribeBatchCapOutsideSavaRpcsBoundsIsRefusedWhenTheConfigIsBuilt() {
    // one byte over the ceiling, in JSON: refused by createBaseConfig, in sava-rpc's words, and
    // not left for the first prototype to refuse
    final var over = assertThrows(IllegalArgumentException.class, () -> parseJson("""
        {
          %s,
          "websocketSubscribeBatchBytes": 4097
        }
        """.formatted(minimalRpcJson()))
    );
    assertTrue(over.getMessage().contains("subscribeBatchBytes"), over.getMessage());
    assertTrue(over.getMessage().contains("4097"), over.getMessage());

    final var properties = minimalRpcProperties("");
    properties.setProperty("websocketSubscribeBatchBytes", "-1");
    final var negative = assertThrows(IllegalArgumentException.class, () -> parseProperties(properties));
    assertTrue(negative.getMessage().contains("subscribeBatchBytes"), negative.getMessage());
  }

  @Test
  void aNegativeSingleSubscribeBudgetIsRefusedWhenTheConfigIsBuilt() {
    // the cap stays at its valid default, so the refusal is the budget's own
    final var properties = minimalRpcProperties("");
    properties.setProperty("websocketSingleSubscribeBudget", "-1");
    final var error = assertThrows(IllegalArgumentException.class, () -> parseProperties(properties));
    assertTrue(error.getMessage().contains("singleSubscribeBudget"), error.getMessage());
  }

  @Test
  void aPrototypeAndAManagerAreRefusedByNameWithoutAWebsocketSection() {
    // an rpc-only configuration is legal and leaves websocketConfig null
    final var properties = new Properties();
    properties.setProperty("rpc.endpoints.0.url", RPC_ENDPOINT);
    final var config = parseProperties(properties);
    try (final var wsHttpClient = HttpClient.newHttpClient()) {
      final var transport = wsHttpClient.newWebSocketBuilder();
      final var noPrototype = assertThrows(NullPointerException.class, () -> config.createWebSocketPrototype(transport));
      assertTrue(noPrototype.getMessage().contains("no websocket section"), noPrototype.getMessage());
      // the factory builds its prototype before it reads anything else of the section
      final var noManager = assertThrows(
          NullPointerException.class, () -> config.createWebSocketManager(wsHttpClient, List.of())
      );
      assertTrue(noManager.getMessage().contains("no websocket section"), noManager.getMessage());
    }
  }

  @Test
  void theConfigBuildsTheServiceContextAndMintCache(@TempDir final Path tempDir) throws Exception {
    final var properties = minimalRpcProperties("");
    properties.setProperty("cacheDirectory", tempDir.toString());
    final var config = parseProperties(properties);

    final var context = config.createServiceContext(
        Executors.newVirtualThreadPerTaskExecutor(), SERVICE_KEY,
        systems.glam.sdk.GlamAccounts.MAIN_NET, systems.glam.sdk.GlamAccounts.MAIN_NET_STAGING
    );
    assertEquals(SERVICE_KEY, context.serviceKey());
    assertEquals(tempDir, context.cacheDirectory());
    assertEquals(Duration.ofSeconds(15).toNanos(), context.minCheckStateDelayNanos());
    assertEquals(Duration.ofMinutes(5).toNanos(), context.maxCheckStateDelayNanos());
    assertSame(systems.glam.sdk.GlamAccounts.MAIN_NET, context.glamAccounts());
    assertSame(systems.glam.sdk.GlamAccounts.MAIN_NET_STAGING, context.glamStagingAccounts());
    // no hikari properties files: no datasource is built
    assertNull(context.primaryDatasource());
    assertNotNull(context.rpcCaller());

    try (final var mintCache = config.createMintCache()) {
      assertNotNull(mintCache);
      assertTrue(Files.exists(tempDir.resolve("mints.bin")));
    }
  }

  @Test
  void hikariPropertiesFilesBuildTheDatasource(@TempDir final Path tempDir) throws Exception {
    // a negative initializationFailTimeout skips the pool's first connection attempt
    final var base = Files.writeString(tempDir.resolve("base.properties"), """
        dataSourceClassName=%s
        initializationFailTimeout=-1
        minimumIdle=0
        poolName=first
        """.formatted(UnconnectedDataSource.class.getName())
    );
    final var override = Files.writeString(tempDir.resolve("override.properties"), "poolName=glam-test-pool\n");
    final var properties = minimalRpcProperties("");
    properties.setProperty("cacheDirectory", tempDir.toString());
    properties.setProperty("hikariPropertiesFiles", base + "," + override);
    final var config = parseProperties(properties);

    final var context = config.createServiceContext(
        refusing(ExecutorService.class), SERVICE_KEY, GlamAccounts.MAIN_NET, GlamAccounts.MAIN_NET_STAGING
    );
    try (final var dataSource = assertInstanceOf(HikariDataSource.class, context.primaryDatasource())) {
      assertEquals("glam-test-pool", dataSource.getPoolName());
      assertEquals(UnconnectedDataSource.class.getName(), dataSource.getDataSourceClassName());
    }
  }

  @Test
  void aNullHikariListBuildsNoDatasource(@TempDir final Path tempDir) {
    final var properties = minimalRpcProperties("");
    properties.setProperty("cacheDirectory", tempDir.toString());
    final var parsed = parseProperties(properties);
    // the parser answers an empty list for an absent one, so only a direct construction holds null
    final var config = new BaseDelegateServiceConfig(
        parsed.glamStateKey(), parsed.signingServiceConfig(), parsed.solanaAccounts(),
        parsed.formatter(), parsed.notifyClient(), parsed.cacheDirectory(),
        parsed.rpcCaller(), parsed.sendClients(), parsed.feeProviders(),
        parsed.websocketConfig(), parsed.websocketSubscribeBatchBytes(), parsed.websocketSingleSubscribeBudget(),
        parsed.epochServiceConfig(), parsed.txMonitorConfig(),
        parsed.accountFetcherConfig(), parsed.defensivePollingConfig(),
        parsed.maxLamportPriorityFee(), parsed.warnFeePayerBalance(), parsed.minFeePayerBalance(),
        parsed.minCheckStateDelay(), parsed.maxCheckStateDelay(), parsed.serviceBackoff(),
        parsed.defaultCuBudgetMultiplier(), parsed.maxTransactionRetries(),
        null
    );

    final var context = config.createServiceContext(
        refusing(ExecutorService.class), SERVICE_KEY, GlamAccounts.MAIN_NET, GlamAccounts.MAIN_NET_STAGING
    );
    assertNull(context.primaryDatasource());
  }

  /// Named by the properties file above. HikariCP instantiates it by reflection, so it is public
  /// and sits in an exported package.
  public static final class UnconnectedDataSource implements DataSource {

    @Override
    public Connection getConnection() throws SQLException {
      throw new SQLException("no connection may be attempted");
    }

    @Override
    public Connection getConnection(final String username, final String password) throws SQLException {
      return getConnection();
    }

    @Override
    public PrintWriter getLogWriter() {
      return null;
    }

    @Override
    public void setLogWriter(final PrintWriter out) {
    }

    @Override
    public void setLoginTimeout(final int seconds) {
    }

    @Override
    public int getLoginTimeout() {
      return 0;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
      throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(final Class<T> type) throws SQLException {
      throw new SQLException("wraps nothing");
    }

    @Override
    public boolean isWrapperFor(final Class<?> type) {
      return false;
    }
  }
}
