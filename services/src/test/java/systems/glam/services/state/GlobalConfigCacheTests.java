package systems.glam.services.state;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.core.encoding.ByteUtil;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.rpc.json.http.response.Context;
import software.sava.services.solana.remote.call.RpcCaller;
import systems.glam.sdk.GlamAccounts;
import systems.glam.sdk.idl.programs.glam.config.gen.types.AssetMeta;
import systems.glam.sdk.idl.programs.glam.config.gen.types.GlobalConfig;
import systems.glam.sdk.idl.programs.glam.config.gen.types.OracleSource;
import systems.glam.services.io.FileUtils;
import systems.glam.services.mints.AssetMetaContext;
import systems.glam.services.mints.MintCache;
import systems.glam.services.mints.MintContext;
import systems.glam.services.rpc.AccountConsumer;
import systems.glam.services.tests.RecordingHeartbeat;
import systems.glam.services.tests.ResourceUtil;
import systems.glam.services.tests.StrictJson;
import systems.glam.services.tests.Workers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

final class GlobalConfigCacheTests {

  private static final PublicKey GLOBAL_CONFIG_KEY = GlamAccounts.MAIN_NET.globalConfigPDA().publicKey();
  private static final MintCache NULL_MINT_CACHE = new MintCache() {

    @Override
    public MintContext get(final PublicKey mintPubkey) {
      return null;
    }

    @Override
    public MintContext setGet(final MintContext mintContext) {
      return null;
    }

    @Override
    public MintContext delete(final PublicKey mintPubkey) {
      return null;
    }

    @Override
    public void close() {

    }
  };

  private static final PublicKey USDC = PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");

  private static class InMemoryMintCache implements MintCache {

    private final Map<PublicKey, MintContext> mints = new HashMap<>();

    @Override
    public MintContext get(final PublicKey mintPubkey) {
      return mints.get(mintPubkey);
    }

    @Override
    public MintContext setGet(final MintContext mintContext) {
      mints.put(mintContext.mint(), mintContext);
      return mintContext;
    }

    @Override
    public MintContext delete(final PublicKey mintPubkey) {
      return mints.remove(mintPubkey);
    }

    @Override
    public void close() {
    }
  }

  private static byte[] globalConfigData;

  /// Every rejection path in this cache logs before it returns null or throws.
  /// Capturing the stream keeps the console quiet while pinning the contract
  /// that a rejected config is never silent -- otherwise a dropped
  /// `logger.log` is invisible to every assertion.
  private static final class CapturingHandler extends Handler {

    /// The run loop logs from its own thread while the test thread reads: a plain
    /// `ArrayList` can drop or corrupt a record published concurrently, and under PIT
    /// that reads as a mutant surviving rather than as a broken fixture.
    private final List<LogRecord> records = new CopyOnWriteArrayList<>();

    @Override
    public void publish(final LogRecord record) {
      records.add(record);
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }
  }

  private static final CapturingHandler LOG_RECORDS = new CapturingHandler();

  @BeforeEach
  void clearLog() {
    LOG_RECORDS.records.clear();
  }

  /// Log events are read by machines: each one that any test here causes must be a JSON object.
  @AfterEach
  void everyLoggedEventIsJson() {
    for (final var record : LOG_RECORDS.records) {
      final var message = record.getMessage();
      if (message != null && message.stripLeading().startsWith("{")) {
        final var event = assertDoesNotThrow(() -> StrictJson.parseObject(message), message);
        assertNotNull(event.get("event"), message);
      }
    }
  }

  private static void assertLogged(final String event) {
    assertTrue(
        LOG_RECORDS.records.stream().anyMatch(r -> r.getMessage() != null && r.getMessage().contains(event)),
        () -> "expected a log record naming \"" + event + "\", got "
            + LOG_RECORDS.records.stream().map(LogRecord::getMessage).toList()
    );
  }

  // a STRONG reference: java.util.logging holds loggers weakly, so without
  // this the logger (and our handler with it) can be garbage collected mid-run
  private static Logger capturedLogger;

  @BeforeAll
  static void beforeAll() throws IOException {
    capturedLogger = Logger.getLogger(GlobalConfigCache.class.getName());
    capturedLogger.setLevel(Level.ALL);
    capturedLogger.setUseParentHandlers(false);
    capturedLogger.addHandler(LOG_RECORDS);
    globalConfigData = ResourceUtil.readResource("accounts/glam/global/" + GLOBAL_CONFIG_KEY + ".json.gz");
  }

  /// A mutation run launches each test on its own in one JVM, `beforeAll` included: a handler left
  /// behind would record every event once more with each launch.
  @AfterAll
  static void afterAll() {
    capturedLogger.removeHandler(LOG_RECORDS);
  }

  private static GlobalConfigCacheImpl createCache(final Path tempDir) {
    return createCache(tempDir, NULL_MINT_CACHE);
  }

  private static GlobalConfigCacheImpl createCache(final Path tempDir, final MintCache mintCache) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    try {
      FileUtils.writeCompressedAccountData(tempDir, GLOBAL_CONFIG_KEY, globalConfigData);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }

    final var cacheFuture = GlobalConfigCache.initCache(
        globalConfigFile,
        GlamAccounts.MAIN_NET.configProgram(),
        GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET,
        mintCache,
        null,
        recordingFetcher(new ArrayList<>()),
        Duration.ofSeconds(1)
    );

    final var cache = (GlobalConfigCacheImpl) cacheFuture.join();
    assertNotNull(cache);
    return cache;
  }

  @Test
  void testInitCacheFromDisk(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);

    final var globalConfigUpdate = cache.globalConfigUpdate();
    final var globalConfig = GlobalConfig.read(globalConfigUpdate.data(), 0);
    assertEquals(
        PublicKey.fromBase58Encoded("9oWi2MjrAujYNTUXXNBLk1ugioaF1mJHc7EoamX4eQLZ"),
        globalConfig.admin()
    );
    assertEquals(
        PublicKey.fromBase58Encoded("9oWi2MjrAujYNTUXXNBLk1ugioaF1mJHc7EoamX4eQLZ"),
        globalConfig.feeAuthority()
    );
    assertEquals(
        PublicKey.fromBase58Encoded("GLAMrG37ZqioqvzBNQGCfCUueDz3tsr7MwMFyRk9PS89"),
        globalConfig.referrer()
    );
    assertEquals(1, globalConfig.baseFeeBps());
    assertEquals(0, globalConfig.flowFeeBps());

    // Verify USDC
    final var usdc = PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");
    final var usdcMeta = cache.topPriorityForMint(usdc);
    assertNotNull(usdcMeta);
    assertEquals(usdc, usdcMeta.asset());
    assertEquals(6, usdcMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("9VCioxmni2gDLv11qufWzT3RDERhQE4iY5Gf7NTfYyAV"), usdcMeta.oracle());
    assertEquals(OracleSource.PythLazerStableCoin, usdcMeta.oracleSource());
    assertEquals(30, usdcMeta.maxAgeSeconds());
    assertEquals(0, usdcMeta.priority());

    // Verify SOL
    final var sol = PublicKey.fromBase58Encoded("So11111111111111111111111111111111111111112");
    final var solMeta = cache.topPriorityForMint(sol);
    assertNotNull(solMeta);
    assertEquals(sol, solMeta.asset());
    assertEquals(9, solMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("3m6i4RFWEDw2Ft4tFHPJtYgmpPe21k56M3FHeWYrgGBz"), solMeta.oracle());
    assertEquals(OracleSource.PythLazer, solMeta.oracleSource());
    assertEquals(30, solMeta.maxAgeSeconds());
    assertEquals(0, solMeta.priority());

    // Verify mSOL
    final var msol = PublicKey.fromBase58Encoded("mSoLzYCxHdYgdzU16g5QSh3i5K3z3KZK7ytfqcJm7So");
    final var msolMeta = cache.topPriorityForMint(msol);
    assertNotNull(msolMeta);
    assertEquals(msol, msolMeta.asset());
    assertEquals(9, msolMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("FY2JMi1vYz1uayVT2GJ96ysZgpagjhdPRG2upNPtSZsC"), msolMeta.oracle());
    assertEquals(OracleSource.PythLazer, msolMeta.oracleSource());
    assertEquals(30, msolMeta.maxAgeSeconds());
    assertEquals(0, msolMeta.priority());

    // Verify WBTC (3NZ9...)
    final var wbtc = PublicKey.fromBase58Encoded("3NZ9JMVBmGAqocybic2c7LQCJScmgsAZ6vQqTDzcqmJh");
    final var wbtcMeta = cache.topPriorityForMint(wbtc);
    assertNotNull(wbtcMeta);
    assertEquals(wbtc, wbtcMeta.asset());
    assertEquals(8, wbtcMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("fqPfDa6uQr9ndMvwaFp4mUBeUrHmLop8Jxfb1XJNmVm"), wbtcMeta.oracle());
    assertEquals(OracleSource.PythLazer, wbtcMeta.oracleSource());
    assertEquals(30, wbtcMeta.maxAgeSeconds());
    assertEquals(0, wbtcMeta.priority());

    // Verify ETH (7vfCXTUXx5WJV5JADk17DUJ4ksgau7utNKj4b963voxs) - uses PythPull
    final var eth = PublicKey.fromBase58Encoded("7vfCXTUXx5WJV5JADk17DUJ4ksgau7utNKj4b963voxs");
    final var ethMeta = cache.topPriorityForMint(eth);
    assertNotNull(ethMeta);
    assertEquals(eth, ethMeta.asset());
    assertEquals(8, ethMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("6bEp2MiyoiiiDxcVqE8rUHQWwHirXUXtKfAEATTVqNzT"), ethMeta.oracle());
    assertEquals(OracleSource.PythPull, ethMeta.oracleSource());
    assertEquals(30, ethMeta.maxAgeSeconds());
    assertEquals(0, ethMeta.priority());

    // Verify USDT
    final var usdt = PublicKey.fromBase58Encoded("Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB");
    final var usdtMeta = cache.topPriorityForMint(usdt);
    assertNotNull(usdtMeta);
    assertEquals(usdt, usdtMeta.asset());
    assertEquals(6, usdtMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("JDKJSkxjasBGL3ce1pkrN6tqDzuVUZPWzzkGuyX8m9yN"), usdtMeta.oracle());
    assertEquals(OracleSource.PythLazerStableCoin, usdtMeta.oracleSource());
    assertEquals(30, usdtMeta.maxAgeSeconds());
    assertEquals(0, usdtMeta.priority());

    // Verify JitoSOL
    final var jitosol = PublicKey.fromBase58Encoded("J1toso1uCk3RLmjorhTtrVwY9HJ7X8V9yYac6Y7kGCPn");
    final var jitosolMeta = cache.topPriorityForMint(jitosol);
    assertNotNull(jitosolMeta);
    assertEquals(jitosol, jitosolMeta.asset());
    assertEquals(9, jitosolMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("2cHCtAkMnttMh3bNKSCgSKSP5D4yN3p8bfnMdS3VZsDf"), jitosolMeta.oracle());
    assertEquals(OracleSource.PythLazer, jitosolMeta.oracleSource());
    assertEquals(30, jitosolMeta.maxAgeSeconds());
    assertEquals(0, jitosolMeta.priority());

    // Verify PYUSD
    final var pyusd = PublicKey.fromBase58Encoded("2b1kV6DkPAnxd5ixfnxCpjxmKwqjjaYmCZfHsFu24GXo");
    final var pyusdMeta = cache.topPriorityForMint(pyusd);
    assertNotNull(pyusdMeta);
    assertEquals(pyusd, pyusdMeta.asset());
    assertEquals(6, pyusdMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("5QZMnsyndmphvZF4BNgoMHwVZaREXeE2rpBoCPMxgCCd"), pyusdMeta.oracle());
    assertEquals(OracleSource.PythLazerStableCoin, pyusdMeta.oracleSource());
    assertEquals(30, pyusdMeta.maxAgeSeconds());
    assertEquals(0, pyusdMeta.priority());

    // Verify META (METADDFL6wWMWEoKTFJwcThTbUmtarRJZjRpzUvkxhr) - uses SwitchboardOnDemand
    final var meta = PublicKey.fromBase58Encoded("METADDFL6wWMWEoKTFJwcThTbUmtarRJZjRpzUvkxhr");
    final var metaMeta = cache.topPriorityForMint(meta);
    assertNotNull(metaMeta);
    assertEquals(meta, metaMeta.asset());
    assertEquals(9, metaMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("DwYF1yveo8XTF1oqfsqykj332rjSxAd7bR6Gu6i4iUET"), metaMeta.oracle());
    assertEquals(OracleSource.SwitchboardOnDemand, metaMeta.oracleSource());
    assertEquals(30, metaMeta.maxAgeSeconds());
    assertEquals(0, metaMeta.priority());

    // Verify ChainlinkRWA oracle source (XsCPL9dNWBMvFtTmwcCA5v3xWPSMEBCszbQdiLLq6aN)
    final var xsCpl = PublicKey.fromBase58Encoded("XsCPL9dNWBMvFtTmwcCA5v3xWPSMEBCszbQdiLLq6aN");
    final var xsCplMeta = cache.topPriorityForMint(xsCpl);
    assertNotNull(xsCplMeta);
    assertEquals(xsCpl, xsCplMeta.asset());
    assertEquals(8, xsCplMeta.decimals());
    assertEquals(PublicKey.fromBase58Encoded("18BUkzs6x4C3mK1W1NPHxdZZvnvFaQ5QXkX5Zx5ggBz"), xsCplMeta.oracle());
    assertEquals(OracleSource.ChainlinkRWA, xsCplMeta.oracleSource());
    assertEquals(30, xsCplMeta.maxAgeSeconds());
    assertEquals(0, xsCplMeta.priority());

    final var firstAsset = cache.getByIndex(0);
    assertNotNull(firstAsset);
    assertEquals(usdc, firstAsset.asset());

    final var secondAsset = cache.getByIndex(1);
    assertNotNull(secondAsset);
    assertEquals(sol, secondAsset.asset());

    final int lastIndex = globalConfigUpdate.assetMetaContexts().length - 1;
    final var lastAsset = cache.getByIndex(lastIndex);
    assertNotNull(lastAsset);
    assertEquals(PublicKey.fromBase58Encoded("XsDoVfqeBukxuZHWhdvWHBhgEHjGNst4MLodqsJHzoB"), lastAsset.asset());
    assertEquals(8, lastAsset.decimals());
    assertEquals(PublicKey.fromBase58Encoded("18MAcEvgzQoAktRTsNhPo4Cb6Gtp7L2X5hAEeiYtD13"), lastAsset.oracle());
    assertEquals(OracleSource.ChainlinkRWA, lastAsset.oracleSource());
    assertEquals(30, lastAsset.maxAgeSeconds());
    assertEquals(0, lastAsset.priority());

    // Verify out-of-bounds index returns null
    assertNull(cache.getByIndex(lastIndex + 1));
    assertNull(cache.getByIndex(Integer.MAX_VALUE));
    assertNull(cache.topPriorityForMint(PublicKey.NONE));
    assertUnlocked(cache);
  }

  @Test
  void testCreateMapCheckedReturnsNullWhenOracleRemoved(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);

    final var previousGlobalConfigUpdate = cache.globalConfigUpdate();
    final var previousGlobalConfig = GlobalConfig.read(previousGlobalConfigUpdate.data(), 0);
    final var previousAssetMetas = previousGlobalConfig.assetMetas();
    assertTrue(previousAssetMetas.length > 1);
    assertEquals(previousAssetMetas.length, previousGlobalConfigUpdate.assetMetaContexts().length);

    // Create an invalid GlobalConfig with fewer asset metas (simulating oracle removal)
    final var reducedAssetMetas = Arrays.copyOf(previousAssetMetas, previousAssetMetas.length - 1);
    final var invalidGlobalConfig = new GlobalConfig(
        previousGlobalConfig._address(),
        previousGlobalConfig.discriminator(),
        previousGlobalConfig.admin(),
        previousGlobalConfig.feeAuthority(),
        previousGlobalConfig.referrer(),
        previousGlobalConfig.baseFeeBps(),
        previousGlobalConfig.flowFeeBps(),
        reducedAssetMetas
    );

    // Call createMapChecked with the invalid config - should return null
    final var called = new AtomicReference<String>();
    final var listener = new TestGlobalConfigListener(called);
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L,
        previousGlobalConfigUpdate.assetMetaContexts(),
        cache.assetMetaMap,
        AssetMetaContext.mapAssetMetas(invalidGlobalConfig),
        NULL_MINT_CACHE,
        Set.of(listener)
    );
    assertNotNull(result);
    // assertNull(result); // TODO: Update once v2 is deployed to production.
    assertEquals("onAssetMetaRemoved", called.get());
    assertLogged("GlobalConfig Oracle Removed");
  }

  @Test
  void testCreateMapCheckedReturnsNullWhenEntryChangedWithoutNegativePriority(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);

    final var previousGlobalConfigUpdate = cache.globalConfigUpdate();
    final var previousGlobalConfig = GlobalConfig.read(previousGlobalConfigUpdate.data(), 0);
    final var previousAssetMetas = previousGlobalConfig.assetMetas();
    assertTrue(previousAssetMetas.length > 1);

    final var originalMeta = previousAssetMetas[0];
    final var differentPubKey = PublicKey.NONE;

    // Case 1: Same asset but different oracle (without negative priority)
    final var oracleChangedMetas = Arrays.copyOf(previousAssetMetas, previousAssetMetas.length);
    oracleChangedMetas[0] = new AssetMeta(
        originalMeta.asset(),       // same asset
        originalMeta.decimals(),
        differentPubKey,            // different oracle
        originalMeta.oracleSource(),
        originalMeta.maxAgeSeconds(),
        originalMeta.priority(),    // priority is 0 (not negative)
        originalMeta.padding()
    );

    final var oracleChangedConfig = new GlobalConfig(
        previousGlobalConfig._address(),
        previousGlobalConfig.discriminator(),
        previousGlobalConfig.admin(),
        previousGlobalConfig.feeAuthority(),
        previousGlobalConfig.referrer(),
        previousGlobalConfig.baseFeeBps(),
        previousGlobalConfig.flowFeeBps(),
        oracleChangedMetas
    );

    final var called = new AtomicReference<String>();
    final var listener = new TestGlobalConfigListener(called);
    var globalConfigCache = GlobalConfigCacheImpl.createMapChecked(
        1L,
        previousGlobalConfigUpdate.assetMetaContexts(),
        cache.assetMetaMap,
        AssetMetaContext.mapAssetMetas(oracleChangedConfig),
        NULL_MINT_CACHE,
        Set.of(listener)
    );
    assertNotNull(globalConfigCache);
    // assertNull(globalConfigCache); TODO: Update once v2 is deployed to production.
    assertEquals("onUnexpectedOracleChange", called.get());

    // Case 2: Different asset (without negative priority)
    final var assetChangedMetas = Arrays.copyOf(previousAssetMetas, previousAssetMetas.length);
    assetChangedMetas[0] = new AssetMeta(
        differentPubKey,            // different asset
        originalMeta.decimals(),
        originalMeta.oracle(),      // same oracle
        originalMeta.oracleSource(),
        originalMeta.maxAgeSeconds(),
        originalMeta.priority(),    // priority is 0 (not negative)
        originalMeta.padding()
    );

    final var assetChangedConfig = new GlobalConfig(
        previousGlobalConfig._address(),
        previousGlobalConfig.discriminator(),
        previousGlobalConfig.admin(),
        previousGlobalConfig.feeAuthority(),
        previousGlobalConfig.referrer(),
        previousGlobalConfig.baseFeeBps(),
        previousGlobalConfig.flowFeeBps(),
        assetChangedMetas
    );

    called.set(null);
    globalConfigCache = GlobalConfigCacheImpl.createMapChecked(
        1L,
        previousGlobalConfigUpdate.assetMetaContexts(),
        cache.assetMetaMap,
        AssetMetaContext.mapAssetMetas(assetChangedConfig),
        NULL_MINT_CACHE,
        Set.of(listener)
    );
    assertNotNull(globalConfigCache);
    // assertNull(globalConfigCache); TODO: Update once v2 is deployed to production.
    assertEquals("onUnexpectedOracleChange", called.get());
  }

  @Test
  void testCreateMapCheckedReturnsNullWhenSameOracleDifferentSourceWithinConfig(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);

    final var previousGlobalConfigUpdate = cache.globalConfigUpdate();
    final var previousGlobalConfig = GlobalConfig.read(previousGlobalConfigUpdate.data(), 0);
    final var previousAssetMetas = previousGlobalConfig.assetMetas();
    assertTrue(previousAssetMetas.length > 1);

    final var firstMeta = previousAssetMetas[0];
    assertEquals(OracleSource.PythLazerStableCoin, firstMeta.oracleSource());

    final var modifiedMetas = Arrays.copyOf(previousAssetMetas, previousAssetMetas.length + 1);

    modifiedMetas[previousAssetMetas.length] = new AssetMeta(
        firstMeta.asset(),
        firstMeta.decimals(),
        firstMeta.oracle(),
        OracleSource.PythLazer,
        firstMeta.maxAgeSeconds(),
        1,
        firstMeta.padding()
    );

    final var invalidConfig = new GlobalConfig(
        previousGlobalConfig._address(),
        previousGlobalConfig.discriminator(),
        previousGlobalConfig.admin(),
        previousGlobalConfig.feeAuthority(),
        previousGlobalConfig.referrer(),
        previousGlobalConfig.baseFeeBps(),
        previousGlobalConfig.flowFeeBps(),
        modifiedMetas
    );

    final var called = new AtomicReference<String>();
    final var listener = new TestGlobalConfigListener(called);
    final var result = GlobalConfigCacheImpl.createMapChecked(1L, AssetMetaContext.mapAssetMetas(invalidConfig), Map.of(), NULL_MINT_CACHE, Set.of(listener));
    assertNull(result);
    assertEquals("onInconsistentOracleSourceWithinConfig", called.get());
    assertLogged("Inconsistent OracleSource Within GlobalConfig");
  }

  @Test
  void testCreateMapCheckedReturnsNullWhenOracleSourceChangedAcrossConfigs(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);

    final var previousGlobalConfigUpdate = cache.globalConfigUpdate();
    final var previousGlobalConfig = GlobalConfig.read(previousGlobalConfigUpdate.data(), 0);
    final var previousAssetMetas = previousGlobalConfig.assetMetas();
    assertTrue(previousAssetMetas.length > 1);

    final var firstMeta = previousAssetMetas[0];
    assertEquals(OracleSource.PythLazerStableCoin, firstMeta.oracleSource());

    final var modifiedMetas = Arrays.copyOf(previousAssetMetas, previousAssetMetas.length);
    modifiedMetas[0] = new AssetMeta(
        firstMeta.asset(),
        firstMeta.decimals(),
        firstMeta.oracle(),
        OracleSource.PythPull,
        firstMeta.maxAgeSeconds(),
        firstMeta.priority(),
        firstMeta.padding()
    );

    final var newGlobalConfig = new GlobalConfig(
        previousGlobalConfig._address(),
        previousGlobalConfig.discriminator(),
        previousGlobalConfig.admin(),
        previousGlobalConfig.feeAuthority(),
        previousGlobalConfig.referrer(),
        previousGlobalConfig.baseFeeBps(),
        previousGlobalConfig.flowFeeBps(),
        modifiedMetas
    );

    final var called = new AtomicReference<String>();
    final var listener = new TestGlobalConfigListener(called);
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L,
        previousGlobalConfigUpdate.assetMetaContexts(),
        cache.assetMetaMap,
        AssetMetaContext.mapAssetMetas(newGlobalConfig),
        NULL_MINT_CACHE,
        Set.of(listener)
    );
    assertNull(result);
    assertEquals("onInconsistentOracleSource", called.get());
    assertLogged("Inconsistent Asset OracleSource Across GlobalConfig's");
  }

  @Test
  void testCreateMapCheckedReturnsNullWhenDuplicateOracleForAsset(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);

    final var previousGlobalConfigUpdate = cache.globalConfigUpdate();
    final var previousGlobalConfig = GlobalConfig.read(previousGlobalConfigUpdate.data(), 0);
    final var previousAssetMetas = previousGlobalConfig.assetMetas();
    assertTrue(previousAssetMetas.length > 0);

    final var firstMeta = previousAssetMetas[0];
    final var duplicatedMetas = Arrays.copyOf(previousAssetMetas, previousAssetMetas.length + 1);
    duplicatedMetas[previousAssetMetas.length] = firstMeta;

    final var invalidConfig = new GlobalConfig(
        previousGlobalConfig._address(),
        previousGlobalConfig.discriminator(),
        previousGlobalConfig.admin(),
        previousGlobalConfig.feeAuthority(),
        previousGlobalConfig.referrer(),
        previousGlobalConfig.baseFeeBps(),
        previousGlobalConfig.flowFeeBps(),
        duplicatedMetas
    );

    final var called = new AtomicReference<String>();
    final var listener = new TestGlobalConfigListener(called);
    final var result = GlobalConfigCacheImpl.createMapChecked(1L, AssetMetaContext.mapAssetMetas(invalidConfig), Map.of(), NULL_MINT_CACHE, Set.of(listener));
    assertNull(result);
    assertEquals("onDuplicateOracleForAsset", called.get());
    assertLogged("Duplicate Oracle For Asset");
  }

  @Test
  void testCreateMapCheckedReturnsNullWhenInconsistentDecimalsForAsset(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);

    final var previousGlobalConfigUpdate = cache.globalConfigUpdate();
    final var previousGlobalConfig = GlobalConfig.read(previousGlobalConfigUpdate.data(), 0);
    final var previousAssetMetas = previousGlobalConfig.assetMetas();
    assertTrue(previousAssetMetas.length > 0);

    final var firstMeta = previousAssetMetas[0];
    assertEquals(OracleSource.PythLazerStableCoin, firstMeta.oracleSource());

    final var newEntryWithWrongDecimals = new AssetMeta(
        firstMeta.asset(),
        firstMeta.decimals() + 1,
        PublicKey.NONE,
        OracleSource.PythPull,
        firstMeta.maxAgeSeconds(),
        1,
        firstMeta.padding()
    );

    final var modifiedMetas = Arrays.copyOf(previousAssetMetas, previousAssetMetas.length + 1);
    modifiedMetas[previousAssetMetas.length] = newEntryWithWrongDecimals;

    final var invalidConfig = new GlobalConfig(
        previousGlobalConfig._address(),
        previousGlobalConfig.discriminator(),
        previousGlobalConfig.admin(),
        previousGlobalConfig.feeAuthority(),
        previousGlobalConfig.referrer(),
        previousGlobalConfig.baseFeeBps(),
        previousGlobalConfig.flowFeeBps(),
        modifiedMetas
    );

    final var called = new AtomicReference<String>();
    final var listener = new TestGlobalConfigListener(called);
    final var result = GlobalConfigCacheImpl.createMapChecked(1L, AssetMetaContext.mapAssetMetas(invalidConfig), Map.of(), NULL_MINT_CACHE, Set.of(listener));
    assertNull(result);
    assertEquals("onInconsistentDecimalsWithinConfig", called.get());
    assertLogged("Inconsistent Asset Decimals Within Config");
  }

  @Test
  void testCreateMapCheckedReturnsNullWhenDecimalsChangedForExistingEntry(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);

    final var previousGlobalConfigUpdate = cache.globalConfigUpdate();
    final var previousGlobalConfig = GlobalConfig.read(previousGlobalConfigUpdate.data(), 0);
    final var previousAssetMetas = previousGlobalConfig.assetMetas();
    assertTrue(previousAssetMetas.length > 0);

    final var firstMeta = previousAssetMetas[0];

    final var modifiedMetas = Arrays.copyOf(previousAssetMetas, previousAssetMetas.length);
    modifiedMetas[0] = new AssetMeta(
        firstMeta.asset(),
        firstMeta.decimals() + 1,  // different decimals - this is invalid
        firstMeta.oracle(),         // same oracle
        firstMeta.oracleSource(),
        firstMeta.maxAgeSeconds(),
        firstMeta.priority(),
        firstMeta.padding()
    );

    final var invalidConfig = new GlobalConfig(
        previousGlobalConfig._address(),
        previousGlobalConfig.discriminator(),
        previousGlobalConfig.admin(),
        previousGlobalConfig.feeAuthority(),
        previousGlobalConfig.referrer(),
        previousGlobalConfig.baseFeeBps(),
        previousGlobalConfig.flowFeeBps(),
        modifiedMetas
    );

    final var called = new AtomicReference<String>();
    final var listener = new TestGlobalConfigListener(called);
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L,
        previousGlobalConfigUpdate.assetMetaContexts(),
        cache.assetMetaMap,
        AssetMetaContext.mapAssetMetas(invalidConfig),
        NULL_MINT_CACHE,
        Set.of(listener)
    );
    assertNull(result);
    assertEquals("onDecimalsChange", called.get());
    assertLogged("Inconsistent Asset Decimals Across GlobalConfig");
  }

  @Test
  void checkAccountValidatesOwnerAndDiscriminator() {
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    assertTrue(GlobalConfigCacheImpl.checkAccount(
        configProgram, configProgram, 1L, GLOBAL_CONFIG_KEY, globalConfigData
    ));
    // wrong owner
    assertFalse(GlobalConfigCacheImpl.checkAccount(
        configProgram, PublicKey.NONE, 1L, GLOBAL_CONFIG_KEY, globalConfigData
    ));
    // wrong discriminator
    final var corrupted = Arrays.copyOf(globalConfigData, globalConfigData.length);
    corrupted[0] ^= 1;
    assertFalse(GlobalConfigCacheImpl.checkAccount(
        configProgram, configProgram, 1L, GLOBAL_CONFIG_KEY, corrupted
    ));
    // a rejected account is never silent
    assertLogged("Unexpected GlobalConfig Account");
  }

  /// Every entry point takes a read or write lock in a try/finally. A leaked
  /// lock blocks every other caller and no result assertion can see it.
  private static void assertUnlocked(final GlobalConfigCacheImpl cache) {
    assertFalse(cache.lock.isWriteLocked());
    assertEquals(0, cache.lock.getReadLockCount());
  }

  /// For a test whose other thread takes the write lock as soon as this one releases it, where
  /// [#assertUnlocked] would race that thread. A write lock this thread kept is one the other
  /// can never take, and every bounded join on it then runs out in turn.
  private static void assertReleasedByThisThread(final GlobalConfigCacheImpl cache) {
    assertFalse(cache.lock.isWriteLockedByCurrentThread(), "accept must release the write lock");
  }

  /// A write lock this thread still holds would block the worker it is about to join for good:
  /// waiting for the lock ignores an interrupt.
  private static void releaseWriteLock(final GlobalConfigCacheImpl cache) {
    while (cache.lock.isWriteLockedByCurrentThread()) {
      cache.lock.writeLock().unlock();
    }
  }

  @Test
  void queryHelpers(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var usdc = PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");
    assertTrue(cache.hasAssetMetaForMint(usdc));
    assertFalse(cache.hasAssetMetaForMint(PublicKey.NONE));

    final var solMeta = cache.solAssetMeta();
    assertNotNull(solMeta);
    assertEquals(SolanaAccounts.MAIN_NET.wrappedSolTokenMint(), solMeta.asset());
    assertEquals(9, solMeta.decimals());
    assertSame(cache.topPriorityForMint(SolanaAccounts.MAIN_NET.wrappedSolTokenMint()), solMeta);

    // an unknown mint has no mint context, so the checked lookup yields null
    assertNull(cache.topPriorityForMintChecked(usdc));
    assertUnlocked(cache);
    // and a mint context for a mint the config does not carry yields null too
    final var strange = PublicKey.fromBase58Encoded("So11111111111111111111111111111111111111111");
    assertNull(cache.topPriorityForMintChecked(
        MintContext.createContext(SolanaAccounts.MAIN_NET, strange, 6, 0)
    ));
    assertUnlocked(cache);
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

  private static RpcCaller rpcCaller(final AccountInfo<byte[]> accountInfo) {
    final var client = (software.sava.rpc.json.http.client.SolanaRpcClient) java.lang.reflect.Proxy.newProxyInstance(
        software.sava.rpc.json.http.client.SolanaRpcClient.class.getClassLoader(),
        new Class<?>[]{software.sava.rpc.json.http.client.SolanaRpcClient.class},
        (proxy, method, args) -> {
          if (method.getName().equals("getAccountInfo")) {
            return java.util.concurrent.CompletableFuture.completedFuture(accountInfo);
          }
          throw new UnsupportedOperationException(method.getName());
        }
    );
    final var resetDuration = Duration.ofSeconds(1);
    final var config = new software.sava.services.core.request_capacity.CapacityConfig(
        0, 1_000, resetDuration, 8, resetDuration, resetDuration, resetDuration, resetDuration);
    final var monitor = config.createMonitor("test", NoopTracker::new);
    final var item = software.sava.services.core.remote.load_balance.BalancedItem.createItem(
        client, monitor, software.sava.services.core.remote.call.Backoff.single(java.util.concurrent.TimeUnit.MILLISECONDS, 0));
    return new RpcCaller(
        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor(),
        software.sava.services.core.remote.load_balance.LoadBalancer.createBalancer(item),
        software.sava.services.solana.remote.call.CallWeights.createDefault()
    );
  }

  private static systems.glam.services.rpc.AccountFetcher recordingFetcher(final List<List<PublicKey>> queued) {
    return recordingFetcher(queued, new ArrayList<>());
  }

  private static systems.glam.services.rpc.AccountFetcher recordingFetcher(final List<List<PublicKey>> queued,
                                                                           final List<AccountConsumer> consumers) {
    return (systems.glam.services.rpc.AccountFetcher) java.lang.reflect.Proxy.newProxyInstance(
        systems.glam.services.rpc.AccountFetcher.class.getClassLoader(),
        new Class<?>[]{systems.glam.services.rpc.AccountFetcher.class},
        (proxy, method, args) -> {
          if (method.getName().equals("priorityQueueBatchable")) {
            @SuppressWarnings("unchecked") final var keys = (List<PublicKey>) args[0];
            queued.add(List.copyOf(keys));
            consumers.add((AccountConsumer) args[1]);
            return null;
          }
          throw new UnsupportedOperationException(method.getName());
        }
    );
  }

  @Test
  void initCacheFetchesWhenTheFileIsMissing(@TempDir final Path tempDir) {
    // a nested path: the missing parent directories must be created too
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir.resolve("fresh"), GLOBAL_CONFIG_KEY);
    final var queued = new ArrayList<List<PublicKey>>();
    final var cacheFuture = GlobalConfigCache.initCache(
        globalConfigFile,
        GlamAccounts.MAIN_NET.configProgram(),
        GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET,
        NULL_MINT_CACHE,
        rpcCaller(accountInfo(7L, GlamAccounts.MAIN_NET.configProgram(), globalConfigData)),
        recordingFetcher(queued),
        Duration.ofSeconds(1)
    );
    final var cache = (GlobalConfigCacheImpl) cacheFuture.join();

    assertEquals(7L, cache.globalConfigUpdate().slot());
    // the fetched config was persisted for the next start
    assertTrue(Files.exists(globalConfigFile));
    assertArrayEquals(globalConfigData, FileUtils.readAccountData(globalConfigFile).data());
    // every asset mint is unknown to the null cache, so all were queued
    final var config = GlobalConfig.read(cache.globalConfigUpdate().data(), 0);
    assertEquals(1, queued.size());
    assertEquals(config.assetMetas().length, queued.getFirst().size());
    // the fetched config was actually indexed, not just stored
    assertNotNull(cache.assetMetaMap.get(config.assetMetas()[0].asset()));
    assertUnlocked(cache);
  }

  @Test
  void initCacheSkipsTheMintFetchWhenEveryMintIsCached(@TempDir final Path tempDir) {
    final var config = GlobalConfig.read(globalConfigData, 0);
    final var decimalsByMint = new java.util.HashMap<PublicKey, Integer>();
    for (final var meta : config.assetMetas()) {
      decimalsByMint.putIfAbsent(meta.asset(), (int) meta.decimals());
    }
    final var agreeing = new MintCache() {
      @Override
      public MintContext get(final PublicKey mintPubkey) {
        final var decimals = decimalsByMint.get(mintPubkey);
        return decimals == null
            ? null
            : MintContext.createContext(SolanaAccounts.MAIN_NET, mintPubkey, decimals, 0);
      }

      @Override
      public MintContext setGet(final MintContext mintContext) {
        return mintContext;
      }

      @Override
      public MintContext delete(final PublicKey mintPubkey) {
        return null;
      }

      @Override
      public void close() {
      }
    };
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir.resolve("fresh"), GLOBAL_CONFIG_KEY);
    final var queued = new ArrayList<List<PublicKey>>();
    final var cache = (GlobalConfigCacheImpl) GlobalConfigCache.initCache(
        globalConfigFile,
        GlamAccounts.MAIN_NET.configProgram(),
        GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET,
        agreeing,
        rpcCaller(accountInfo(7L, GlamAccounts.MAIN_NET.configProgram(), globalConfigData)),
        recordingFetcher(queued),
        Duration.ofSeconds(1)
    ).join();

    assertEquals(7L, cache.globalConfigUpdate().slot());
    // nothing was missing, so no mint fetch may be queued -- not even an empty one
    assertEquals(List.of(), queued);
  }

  @Test
  void aStartFromDiskFetchesTheMintsTheMintCacheIsMissing(@TempDir final Path tempDir) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    GlobalConfigCacheImpl.persistGlobalConfig(globalConfigFile, globalConfigData);
    final var assetMetas = GlobalConfig.read(GLOBAL_CONFIG_KEY, globalConfigData).assetMetas();
    final var queued = new ArrayList<List<PublicKey>>();
    final var consumers = new ArrayList<AccountConsumer>();
    try (final var mintCache = MintCache.createCache(SolanaAccounts.MAIN_NET, tempDir.resolve("mints.bin"))) {
      final var cache = GlobalConfigCache.initCache(
          globalConfigFile,
          GlamAccounts.MAIN_NET.configProgram(),
          GLOBAL_CONFIG_KEY,
          SolanaAccounts.MAIN_NET,
          mintCache,
          null,
          recordingFetcher(queued, consumers),
          Duration.ofSeconds(1)
      ).join();
      assertEquals(List.of(Arrays.stream(assetMetas).map(AssetMeta::asset).toList()), queued);

      final var mintAccounts = Arrays.stream(assetMetas)
          .map(assetMeta -> mintAccount(assetMeta.asset(), assetMeta.decimals()))
          .toList();
      consumers.getFirst().accept(mintAccounts, Map.of());
      for (final var assetMeta : assetMetas) {
        assertEquals(assetMeta.asset(), cache.topPriorityForMintChecked(assetMeta.asset()).asset());
      }
    }
  }

  @Test
  void initCacheRejectsAForeignOwnerOnFetch(@TempDir final Path tempDir) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir.resolve("fresh"), GLOBAL_CONFIG_KEY);
    final var cacheFuture = GlobalConfigCache.initCache(
        globalConfigFile,
        GlamAccounts.MAIN_NET.configProgram(),
        GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET,
        NULL_MINT_CACHE,
        rpcCaller(accountInfo(7L, PublicKey.NONE, globalConfigData)),
        recordingFetcher(new ArrayList<>()),
        Duration.ofSeconds(1)
    );
    final var failure = assertThrows(java.util.concurrent.CompletionException.class, cacheFuture::join);
    assertInstanceOf(IllegalStateException.class, failure.getCause());
    assertTrue(failure.getCause().getMessage().contains("Unexpected GlobalConfig Account"), failure.getCause().getMessage());
  }

  private static MintCache usdcMintCache(final int decimals) {
    final var mintCache = new InMemoryMintCache();
    mintCache.setGet(MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, decimals, 0));
    return mintCache;
  }

  private static CompletableFuture<GlobalConfigCache> start(final Path globalConfigFile,
                                                            final MintCache mintCache,
                                                            final RpcCaller rpcCaller,
                                                            final List<List<PublicKey>> queued) {
    return GlobalConfigCache.initCache(
        globalConfigFile,
        GlamAccounts.MAIN_NET.configProgram(),
        GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET,
        mintCache,
        rpcCaller,
        recordingFetcher(queued),
        Duration.ofSeconds(1)
    );
  }

  private static void assertRefusesToStart(final CompletableFuture<GlobalConfigCache> cacheFuture, final long slot) {
    final var failure = assertThrows(CompletionException.class, cacheFuture::join);
    assertInstanceOf(IllegalStateException.class, failure.getCause());
    final var message = failure.getCause().getMessage();
    assertTrue(message.contains(Long.toUnsignedString(slot)), message);
  }

  private static LogRecord assertWarnedOf(final Path globalConfigFile, final String reason) {
    final var warnings = LOG_RECORDS.records.stream().filter(r -> r.getLevel() == Level.WARNING).toList();
    assertEquals(1, warnings.size());
    final var warning = warnings.getFirst();
    assertTrue(warning.getMessage().contains(globalConfigFile.toString()), warning::getMessage);
    assertTrue(warning.getMessage().contains(reason), warning::getMessage);
    return warning;
  }

  @Test
  void aRejectedFetchedConfigFailsTheStartAndIsNotWritten(@TempDir final Path tempDir) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var queued = new ArrayList<List<PublicKey>>();

    final long slot = -7L; // slots are unsigned
    assertRefusesToStart(start(
            globalConfigFile, usdcMintCache(9), rpcCaller(accountInfo(slot, configProgram, globalConfigData)), queued
        ), slot
    );
    assertLogged("GlobalConfig Asset Decimals Does Not Match Mint");
    assertFalse(Files.exists(globalConfigFile), "a rejected config must not be written");
    assertEquals(List.of(), queued);
  }

  private static byte[] withFirstOracleSource(final OracleSource oracleSource) {
    final var globalConfig = GlobalConfig.read(globalConfigData, 0);
    final var metas = globalConfig.assetMetas().clone();
    final var first = metas[0];
    metas[0] = new AssetMeta(
        first.asset(), first.decimals(), first.oracle(),
        oracleSource, first.maxAgeSeconds(), first.priority(), first.padding()
    );
    return new GlobalConfig(
        globalConfig._address(), globalConfig.discriminator(),
        globalConfig.admin(), globalConfig.feeAuthority(), globalConfig.referrer(),
        globalConfig.baseFeeBps(), globalConfig.flowFeeBps(),
        metas
    ).write();
  }

  private static void assertFetchedInsteadOf(final Path tempDir,
                                             final byte[] fileContents,
                                             final MintCache mintCache,
                                             final String reason) throws IOException {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    Files.write(globalConfigFile, fileContents);

    final var cache = start(
        globalConfigFile, mintCache,
        rpcCaller(accountInfo(7L, GlamAccounts.MAIN_NET.configProgram(), globalConfigData)), new ArrayList<>()
    ).join();

    assertEquals(7L, cache.globalConfig().slot());
    assertEquals(6, cache.topPriorityForMint(USDC).decimals());
    assertWarnedOf(globalConfigFile, reason);
    assertArrayEquals(globalConfigData, FileUtils.readAccountData(globalConfigFile).data());
  }

  @Test
  void aFileThatDisagreesWithAMintIsFetchedAgain(@TempDir final Path tempDir) throws IOException {
    assertFetchedInsteadOf(tempDir, compress(withFirstAssetDecimalsBumped()), usdcMintCache(6), "it was rejected");
  }

  @Test
  void aFileWithAnInvalidOracleSourceIsFetchedAgain(@TempDir final Path tempDir) throws IOException {
    assertFetchedInsteadOf(tempDir, compress(withFirstOracleSource(OracleSource.Pyth)), NULL_MINT_CACHE, "it was rejected");
  }

  /// A source that a newer program added reads as null.
  private static byte[] withUnknownFirstOracleSource() {
    final byte[] unknown = globalConfigData.clone();
    unknown[GlobalConfig.ASSET_METAS_OFFSET + Integer.BYTES + AssetMeta.ORACLE_SOURCE_OFFSET] = (byte) 200;
    assertNull(GlobalConfig.read(unknown, 0).assetMetas()[0].oracleSource());
    return unknown;
  }

  @Test
  void aFileWithAnUnknownOracleSourceIsFetchedAgain(@TempDir final Path tempDir) throws IOException {
    assertFetchedInsteadOf(tempDir, compress(withUnknownFirstOracleSource()), NULL_MINT_CACHE, "it was rejected");
    assertLogged("GlobalConfig Unknown Oracle Source");
  }

  @Test
  void aFetchedConfigWithAnUnknownOracleSourceFailsTheStart(@TempDir final Path tempDir) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    final var queued = new ArrayList<List<PublicKey>>();
    assertRefusesToStart(start(
            globalConfigFile, NULL_MINT_CACHE,
            rpcCaller(accountInfo(7_654_321L, GlamAccounts.MAIN_NET.configProgram(), withUnknownFirstOracleSource())), queued
        ), 7_654_321L
    );
    assertLogged("GlobalConfig Unknown Oracle Source");
    assertFalse(Files.exists(globalConfigFile), "a rejected config must not be written");
    assertEquals(List.of(), queued);
  }

  @Test
  void aFileOfAnotherAccountTypeIsFetchedAgain(@TempDir final Path tempDir) throws IOException {
    final byte[] foreign = globalConfigData.clone();
    foreign[0] ^= 1;
    assertFetchedInsteadOf(tempDir, compress(foreign), NULL_MINT_CACHE, "it does not hold a config");
  }

  @Test
  void aFileCutShortIsFetchedAgain(@TempDir final Path tempDir) throws IOException {
    final byte[] cutShort = Arrays.copyOf(globalConfigData, globalConfigData.length / 2);
    assertFetchedInsteadOf(tempDir, compress(cutShort), NULL_MINT_CACHE, "it does not hold a config");
  }

  @Test
  void aFileWithAnImpossibleAssetCountIsFetchedAgain(@TempDir final Path tempDir) throws IOException {
    final byte[] impossibleCount = globalConfigData.clone();
    ByteUtil.putInt32LE(impossibleCount, GlobalConfig.ASSET_METAS_OFFSET, Integer.MAX_VALUE);
    assertFetchedInsteadOf(tempDir, compress(impossibleCount), NULL_MINT_CACHE, "it does not hold a config");
  }

  @Test
  void anEmptyFileIsFetchedAgain(@TempDir final Path tempDir) throws IOException {
    assertFetchedInsteadOf(tempDir, compress(new byte[0]), NULL_MINT_CACHE, "it holds no data");
  }

  @Test
  void aFileThatIsNotCompressedIsFetchedAgain(@TempDir final Path tempDir) throws IOException {
    assertFetchedInsteadOf(tempDir, globalConfigData, NULL_MINT_CACHE, "it holds no data");
  }

  private static byte[] compress(final byte[] data) throws IOException {
    final var out = new ByteArrayOutputStream();
    try (final var gzip = new GZIPOutputStream(out)) {
      gzip.write(data);
    }
    return out.toByteArray();
  }

  @Test
  void aFileWhoseNameIsNotAKeyIsFetchedAgain(@TempDir final Path tempDir) {
    final var globalConfigFile = tempDir.resolve("global_config" + FileUtils.COMPRESSED_ACCOUNT_FILE_EXTENSION);
    GlobalConfigCacheImpl.persistGlobalConfig(globalConfigFile, globalConfigData);

    final var cache = start(
        globalConfigFile, NULL_MINT_CACHE,
        rpcCaller(accountInfo(7L, GlamAccounts.MAIN_NET.configProgram(), globalConfigData)), new ArrayList<>()
    ).join();

    assertEquals(7L, cache.globalConfig().slot());
    final var warning = assertWarnedOf(globalConfigFile, "it does not hold a config");
    assertInstanceOf(IllegalArgumentException.class, warning.getThrown());
  }

  @Test
  void aRejectedFileIsNoFallbackForARejectedFetch(@TempDir final Path tempDir) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    final byte[] rejected = withFirstAssetDecimalsBumped();
    GlobalConfigCacheImpl.persistGlobalConfig(globalConfigFile, rejected);
    final var queued = new ArrayList<List<PublicKey>>();

    assertRefusesToStart(start(
            globalConfigFile, usdcMintCache(6),
            rpcCaller(accountInfo(7_654_321L, GlamAccounts.MAIN_NET.configProgram(), rejected)), queued
        ), 7_654_321L
    );
    assertEquals(List.of(), queued);
  }

  /// The mint cache is the only source of a mint's decimals at the start, so a mint it does not
  /// hold is no reason to refuse the file. The mint is fetched, and its account decides.
  @Test
  void aFileIsServedUntilAMintTheStartCouldNotCheckDisagrees(@TempDir final Path tempDir) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    GlobalConfigCacheImpl.persistGlobalConfig(globalConfigFile, withFirstAssetDecimalsBumped());
    final var mintCache = new InMemoryMintCache();
    final var queued = new ArrayList<List<PublicKey>>();

    // no RPC caller: the file alone must do
    final var cache = (GlobalConfigCacheImpl) start(globalConfigFile, mintCache, null, queued).join();
    assertEquals(7, cache.topPriorityForMint(USDC).decimals());
    assertEquals(1, queued.size());
    assertTrue(queued.getFirst().contains(USDC));
    assertEquals(List.of(), LOG_RECORDS.records);

    assertThrows(IllegalStateException.class, () -> cache.accept(List.of(mintAccount(USDC, 6)), Map.of()));
    assertNull(cache.globalConfig());
    assertUnlocked(cache);

    // the next start knows the mint, and refuses the file
    final var restarted = start(
        globalConfigFile, mintCache,
        rpcCaller(accountInfo(7L, GlamAccounts.MAIN_NET.configProgram(), globalConfigData)), queued
    ).join();
    assertEquals(7L, restarted.globalConfig().slot());
    assertEquals(6, restarted.topPriorityForMint(USDC).decimals());
  }

  /// The mint cache is shared, so another consumer may store the mint before its account arrives.
  @Test
  void aMintThatAnotherConsumerStoredFirstIsStillChecked(@TempDir final Path tempDir) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    GlobalConfigCacheImpl.persistGlobalConfig(globalConfigFile, withFirstAssetDecimalsBumped());
    final var mintCache = new InMemoryMintCache();
    final var cache = (GlobalConfigCacheImpl) start(globalConfigFile, mintCache, null, new ArrayList<>()).join();
    mintCache.setGet(MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, 6, 0));

    assertThrows(IllegalStateException.class, () -> cache.accept(List.of(mintAccount(USDC, 6)), Map.of()));
    assertNull(cache.globalConfig());
    assertUnlocked(cache);
  }

  /// Another consumer stores the mint right after it was missed for the given time.
  private static MintCache storedAfterMisses(final MintContext mintContext, final int misses) {
    return new InMemoryMintCache() {

      private int missesLeft = misses;

      @Override
      public MintContext get(final PublicKey mintPubkey) {
        final var stored = super.get(mintPubkey);
        if (stored == null && mintPubkey.equals(mintContext.mint()) && --missesLeft == 0) {
          setGet(mintContext);
        }
        return stored;
      }
    };
  }

  @Test
  void aMintStoredWhileAFileIsLoadedIsStillChecked(@TempDir final Path tempDir) {
    final var usdc = MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, 6, 0);
    final var fetchedConfig = accountInfo(7L, GlamAccounts.MAIN_NET.configProgram(), globalConfigData);
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    int refused = 0;
    int served = 0;
    // wherever the start is when the mint is stored: past its last look, the mint stays missing
    for (int misses = 1; misses <= 5; ++misses) {
      GlobalConfigCacheImpl.persistGlobalConfig(globalConfigFile, withFirstAssetDecimalsBumped());
      final var queued = new ArrayList<List<PublicKey>>();
      final var cache = (GlobalConfigCacheImpl) start(
          globalConfigFile, storedAfterMisses(usdc, misses), rpcCaller(fetchedConfig), queued
      ).join();
      if (cache.topPriorityForMint(USDC).decimals() == 6) {
        ++refused;
      } else {
        ++served;
        assertTrue(queued.getFirst().contains(USDC), "stored after miss " + misses + " and never compared");
        assertThrows(IllegalStateException.class, () -> cache.accept(List.of(mintAccount(USDC, 6)), Map.of()));
        assertNull(cache.globalConfig());
      }
    }
    assertTrue(refused > 0 && served > 0, refused + " refused, " + served + " served");
  }

  @Test
  void aMintStoredWhileAFetchedConfigIsCheckedIsStillChecked(@TempDir final Path tempDir) {
    final var usdc = MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, 6, 0);
    final var fetchedConfig = accountInfo(7L, GlamAccounts.MAIN_NET.configProgram(), withFirstAssetDecimalsBumped());
    int refused = 0;
    int served = 0;
    for (int misses = 1; misses <= 5; ++misses) {
      final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir.resolve(misses + ""), GLOBAL_CONFIG_KEY);
      final var queued = new ArrayList<List<PublicKey>>();
      final var started = start(globalConfigFile, storedAfterMisses(usdc, misses), rpcCaller(fetchedConfig), queued);
      final var cache = (GlobalConfigCacheImpl) started.exceptionally(_ -> null).join();
      if (cache == null) {
        ++refused;
        assertRefusesToStart(started, 7L);
      } else {
        ++served;
        assertTrue(queued.getFirst().contains(USDC), "stored after miss " + misses + " and never compared");
        assertThrows(IllegalStateException.class, () -> cache.accept(List.of(mintAccount(USDC, 6)), Map.of()));
        assertNull(cache.globalConfig());
      }
    }
    assertTrue(refused > 0 && served > 0, refused + " refused, " + served + " served");
  }

  @Test
  void aNewMintStoredWhileAnUpdateIsCheckedIsStillChecked(@TempDir final Path tempDir) {
    final var newMint = newKey(61);
    final var metas = GlobalConfig.read(globalConfigData, 0).assetMetas();
    final var extended = Arrays.copyOf(metas, metas.length + 1);
    extended[metas.length] = new AssetMeta(newMint, 5, newKey(62), OracleSource.PythLazer, 30, 0, metas[0].padding());
    final var mintContext = MintContext.createContext(SolanaAccounts.MAIN_NET, newMint, 6, 0);
    int refused = 0;
    int served = 0;
    for (int misses = 1; misses <= 5; ++misses) {
      final var queued = new ArrayList<List<PublicKey>>();
      final var cache = createCache(
          tempDir, storedAfterMisses(mintContext, misses), recordingFetcher(queued), Duration.ofSeconds(30)
      );
      queued.clear();
      cache.accept(accountInfo(
          cache.globalConfigUpdate().slot() + 1, GlamAccounts.MAIN_NET.configProgram(), withAssetMetas(extended)
      ));
      if (cache.globalConfig() == null) {
        ++refused;
      } else {
        ++served;
        assertEquals(List.of(List.of(newMint)), queued, "stored after miss " + misses + " and never compared");
        assertThrows(IllegalStateException.class, () -> cache.accept(List.of(mintAccount(newMint, 6)), Map.of()));
        assertNull(cache.globalConfig());
      }
      assertUnlocked(cache);
    }
    assertTrue(refused > 0 && served > 0, refused + " refused, " + served + " served");
  }

  private static byte[] withAssetMetas(final AssetMeta... assetMetas) {
    final var config = GlobalConfig.read(globalConfigData, 0);
    return new GlobalConfig(
        config._address(), config.discriminator(), config.admin(), config.feeAuthority(),
        config.referrer(), config.baseFeeBps(), config.flowFeeBps(), assetMetas
    ).write();
  }

  private static PublicKey newKey(final int id) {
    final byte[] key = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    key[0] = (byte) id;
    return PublicKey.createPubKey(key);
  }

  @Test
  void aNewAssetWithTwoOraclesIsFetchedOnce(@TempDir final Path tempDir) {
    final var metas = GlobalConfig.read(globalConfigData, 0).assetMetas();
    final var newMint = newKey(81);
    final var extended = Arrays.copyOf(metas, metas.length + 2);
    extended[metas.length] = new AssetMeta(newMint, 5, newKey(82), OracleSource.PythLazer, 30, 0, metas[0].padding());
    extended[metas.length + 1] = new AssetMeta(newMint, 5, newKey(83), OracleSource.PythPull, 30, 1, metas[0].padding());

    final var queued = new ArrayList<List<PublicKey>>();
    final var cache = createCache(tempDir, NULL_MINT_CACHE, recordingFetcher(queued), Duration.ofSeconds(30));
    queued.clear();
    cache.accept(accountInfo(
        cache.globalConfigUpdate().slot() + 1, GlamAccounts.MAIN_NET.configProgram(), withAssetMetas(extended)
    ));
    assertEquals(List.of(List.of(newMint)), queued);
  }

  private record ListenerCall(String name, List<Object> args) {

  }

  /// Keeps every call in order: a refusal must be the only thing a listener hears of.
  private static GlobalConfigListener recordingListener(final List<ListenerCall> calls) {
    return (GlobalConfigListener) java.lang.reflect.Proxy.newProxyInstance(
        GlobalConfigListener.class.getClassLoader(),
        new Class<?>[]{GlobalConfigListener.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "hashCode" -> System.identityHashCode(proxy);
          case "equals" -> proxy == args[0];
          default -> {
            calls.add(new ListenerCall(method.getName(), List.of(args)));
            yield null;
          }
        }
    );
  }

  private static List<String> names(final List<ListenerCall> calls) {
    return calls.stream().map(ListenerCall::name).toList();
  }

  private static byte[] withUnknownOracleSource(final int index, final AssetMeta... assetMetas) {
    final byte[] unknown = withAssetMetas(assetMetas);
    unknown[GlobalConfig.ASSET_METAS_OFFSET + Integer.BYTES + (index * AssetMeta.BYTES) + AssetMeta.ORACLE_SOURCE_OFFSET] = (byte) 200;
    assertNull(GlobalConfig.read(unknown, 0).assetMetas()[index].oracleSource());
    return unknown;
  }

  /// An entry that moved to an unknown source, one that was added with it, and one that took the
  /// place of another.
  private static Map<byte[], Integer> updatesWithAnUnknownOracleSource() {
    final var metas = GlobalConfig.read(globalConfigData, 0).assetMetas();
    final int last = metas.length - 1;
    final var other = new AssetMeta(newKey(71), 5, newKey(72), OracleSource.PythLazer, 30, 0, metas[0].padding());
    final var appended = Arrays.copyOf(metas, metas.length + 1);
    appended[metas.length] = other;
    final var replaced = metas.clone();
    replaced[last] = other;
    return Map.of(
        withUnknownOracleSource(last, metas), last,
        withUnknownOracleSource(metas.length, appended), metas.length,
        withUnknownOracleSource(last, replaced), last
    );
  }

  private static long unknownSourceLogs() {
    return LOG_RECORDS.records.stream()
        .filter(r -> r.getMessage().contains("GlobalConfig Unknown Oracle Source"))
        .count();
  }

  @Test
  void anUpdateWithAnUnknownOracleSourceIsRefusedAndTheConfigKept(@TempDir final Path tempDir) throws IOException {
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    for (final var update : updatesWithAnUnknownOracleSource().entrySet()) {
      for (final boolean fetched : new boolean[]{false, true}) {
        LOG_RECORDS.records.clear();
        final var mintCache = new InMemoryMintCache();
        final var queued = new ArrayList<List<PublicKey>>();
        final var cache = createCache(tempDir, mintCache, recordingFetcher(queued), Duration.ofSeconds(30));
        queued.clear();
        final var calls = new ArrayList<ListenerCall>();
        cache.subscribe(recordingListener(calls));
        final var before = cache.globalConfigUpdate();
        final var assetMetaMap = cache.assetMetaMap;
        final byte[] file = Files.readAllBytes(globalConfigFile);

        // the second time as a later poll of the same account
        for (final long slot : new long[]{before.slot() + 10, before.slot() + 20}) {
          final var account = accountInfo(slot, configProgram, update.getKey());
          if (fetched) {
            cache.accept(List.of(account, mintAccount(USDC, 6)), Map.of(GLOBAL_CONFIG_KEY, account));
            assertEquals(6, mintCache.get(USDC).decimals(), "the rest of the delivery still counts");
          } else {
            cache.accept(account);
          }
          assertSame(before, cache.globalConfigUpdate());
          assertSame(assetMetaMap, cache.assetMetaMap);
          assertArrayEquals(file, Files.readAllBytes(globalConfigFile));
          assertEquals(List.of(), queued);
          assertUnlocked(cache);

          assertEquals(List.of("onUnknownOracleSource"), names(calls));
          assertEquals(1, unknownSourceLogs());
        }
        assertEquals(before.slot() + 10, calls.getFirst().args().getFirst());
        final var refused = (AssetMetaContext) calls.getFirst().args().getLast();
        final var expected = GlobalConfig.read(update.getKey(), 0).assetMetas()[update.getValue()];
        assertEquals(expected.asset(), refused.asset());
        assertEquals(expected.oracle(), refused.oracle());
        assertNull(refused.oracleSource());

        // a config from before the refused one is not held back, and the refused one is news again after it
        cache.accept(accountInfo(before.slot() + 5, configProgram, withBaseFeeBumped(1)));
        assertEquals(before.slot() + 5, cache.globalConfigUpdate().slot());
        cache.accept(accountInfo(before.slot() + 30, configProgram, update.getKey()));
        assertEquals(before.slot() + 5, cache.globalConfigUpdate().slot());
        assertEquals(List.of("onUnknownOracleSource", "onUnknownOracleSource"), names(calls));

        // as it is once the account held the current config again
        cache.accept(accountInfo(before.slot() + 40, configProgram, withBaseFeeBumped(1)));
        cache.accept(accountInfo(before.slot() + 50, configProgram, update.getKey()));
        assertEquals(3, calls.size());

        cache.accept(accountInfo(before.slot() + 60, configProgram, withBaseFeeBumped(2)));
        assertEquals(before.slot() + 60, cache.globalConfigUpdate().slot());
        assertEquals(3, calls.size());
      }
    }
  }

  /// The refusal is reported once, so a listener that fails must not cost another one its call, nor
  /// the delivery its other accounts.
  @Test
  void aRefusedUpdateReachesEveryListenerThoughEachThrows(@TempDir final Path tempDir) {
    final var mintCache = new InMemoryMintCache();
    final var cache = createCache(tempDir, mintCache, recordingFetcher(new ArrayList<>()), Duration.ofSeconds(30));
    final var before = cache.globalConfigUpdate();
    final var called = new ArrayList<Integer>();
    for (int i = 0; i < 2; ++i) {
      final int id = i;
      cache.subscribe(new GlobalConfigListener() {
        @Override
        public void onUnknownOracleSource(final long slot, final AssetMetaContext assetMeta) {
          called.add(id);
          throw new IllegalStateException("listener " + id);
        }
      });
    }

    for (int i = 1; i <= 2; ++i) {
      final var refused = accountInfo(
          before.slot() + i, GlamAccounts.MAIN_NET.configProgram(), withUnknownFirstOracleSource()
      );
      cache.accept(List.of(refused, mintAccount(USDC, 6)), Map.of(GLOBAL_CONFIG_KEY, refused));
      assertEquals(Set.of(0, 1), Set.copyOf(called));
      assertEquals(2, called.size());
      assertEquals(6, mintCache.get(USDC).decimals());
      assertSame(before, cache.globalConfigUpdate());
      assertUnlocked(cache);
    }
    final var thrown = LOG_RECORDS.records.stream().map(LogRecord::getThrown).filter(Objects::nonNull).map(Throwable::getMessage);
    assertEquals(Set.of("listener 0", "listener 1"), thrown.collect(Collectors.toSet()));
  }

  @Test
  void anOracleSourceChangeBehindARemovedEntryIsRejected(@TempDir final Path tempDir) {
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var metas = GlobalConfig.read(globalConfigData, 0).assetMetas();
    final var last = metas[metas.length - 1];
    assertEquals(1, Arrays.stream(metas).filter(meta -> meta.oracle().equals(last.oracle())).count());
    final var otherSource = last.oracleSource() == OracleSource.PythLazer ? OracleSource.PythPull : OracleSource.PythLazer;
    // the last entry moves down to an index that the shorter config still has
    final var shorter = Arrays.copyOfRange(metas, 1, metas.length);

    final var accepting = createCache(tempDir);
    accepting.accept(accountInfo(accepting.globalConfigUpdate().slot() + 1, configProgram, withAssetMetas(shorter)));
    assertEquals(shorter.length, accepting.globalConfigUpdate().assetMetaContexts().length);

    final var changed = shorter.clone();
    changed[changed.length - 1] = new AssetMeta(
        last.asset(), last.decimals(), last.oracle(), otherSource, last.maxAgeSeconds(), last.priority(), last.padding()
    );
    final var cache = createCache(tempDir);
    final var calls = new ArrayList<ListenerCall>();
    cache.subscribe(recordingListener(calls));
    final long slot = cache.globalConfigUpdate().slot() + 1;
    cache.accept(accountInfo(slot, configProgram, withAssetMetas(changed)));
    assertNull(cache.globalConfig());
    assertUnlocked(cache);
    final var rejection = calls.getLast();
    assertEquals("onInconsistentOracleSourceAcrossConfigs", rejection.name());
    assertEquals(slot, rejection.args().getFirst());
    assertEquals(last.oracleSource(), rejection.args().get(1));
    assertEquals(last.oracle(), ((AssetMetaContext) rejection.args().getLast()).oracle());
  }

  @Test
  void aFileLoadedConfigSortsMultipleOraclesPerAsset(@TempDir final Path tempDir) {
    final var config = GlobalConfig.read(globalConfigData, 0);
    final var metas = config.assetMetas();
    final var first = metas[0];
    // demote the existing entry in place and append a BETTER priority under a
    // new oracle: only the load-path per-asset sort can serve the appended first
    final var extended = Arrays.copyOf(metas, metas.length + 1);
    extended[0] = withPriority(first, first.priority() + 5);
    extended[metas.length] = new AssetMeta(first.asset(), first.decimals(), PublicKey.NONE,
        first.oracleSource(), first.maxAgeSeconds(), first.priority(), first.padding()
    );
    final var modified = new GlobalConfig(
        config._address(), config.discriminator(), config.admin(), config.feeAuthority(),
        config.referrer(), config.baseFeeBps(), config.flowFeeBps(), extended
    );
    final byte[] data = new byte[modified.l()];
    modified.write(data, 0);

    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    GlobalConfigCacheImpl.persistGlobalConfig(globalConfigFile, data);
    final var cache = (GlobalConfigCacheImpl) GlobalConfigCache.initCache(
        globalConfigFile,
        GlamAccounts.MAIN_NET.configProgram(),
        GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET,
        NULL_MINT_CACHE,
        null,
        recordingFetcher(new ArrayList<>()),
        Duration.ofSeconds(1)
    ).join();

    final var entries = cache.assetMetaMap.get(first.asset());
    assertEquals(2, entries.length, "both oracles for the asset must be indexed");
    assertEquals(PublicKey.NONE, entries[0].oracle(), "the better priority entry is served first");
    assertEquals(first.priority(), entries[0].priority());
    assertEquals(first.priority() + 5, entries[1].priority());
  }

  private static AccountInfo<byte[]> accountInfo(final long slot, final PublicKey owner, final byte[] data) {
    return new AccountInfo<>(
        GLOBAL_CONFIG_KEY, new Context(slot, null), false, 0, owner,
        BigInteger.ZERO, 0, data
    );
  }

  @Test
  void acceptIgnoresUnchangedOlderAndForeignAccounts(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var before = cache.globalConfigUpdate();
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();

    // identical data: no update regardless of slot
    cache.accept(accountInfo(before.slot() + 10, configProgram, globalConfigData));
    assertSame(before, cache.globalConfigUpdate());

    final var globalConfig = GlobalConfig.read(globalConfigData, 0);
    final var changed = new GlobalConfig(
        globalConfig._address(), globalConfig.discriminator(),
        globalConfig.admin(), globalConfig.feeAuthority(), globalConfig.referrer(),
        globalConfig.baseFeeBps() + 1, globalConfig.flowFeeBps(),
        globalConfig.assetMetas()
    ).write();

    // changed data but not a newer slot: ignored
    cache.accept(accountInfo(before.slot(), configProgram, changed));
    assertSame(before, cache.globalConfigUpdate());
    // changed data from the wrong owner: ignored
    cache.accept(accountInfo(before.slot() + 20, PublicKey.NONE, changed));
    assertSame(before, cache.globalConfigUpdate());
  }

  @Test
  void aConfigSeenAgainIsNotReplacedByAnOlderOne(@TempDir final Path tempDir) throws IOException {
    final var cache = createCache(tempDir);
    final var before = cache.globalConfigUpdate();
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var persistedPath = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    Files.delete(persistedPath);

    // the same config at a newer slot is no new config: same update, nothing persisted
    cache.accept(accountInfo(before.slot() + 10, configProgram, globalConfigData));
    assertSame(before, cache.globalConfigUpdate());
    assertFalse(Files.exists(persistedPath), "an unchanged config must not be persisted again");
    assertUnlocked(cache);

    // a late delivery from before that slot, or from that slot, cannot replace it
    for (final long slot : new long[]{before.slot() + 5, before.slot() + 10}) {
      cache.accept(accountInfo(slot, configProgram, withBaseFeeBumped(1)));
      assertSame(before, cache.globalConfigUpdate());
    }

    // a change after it is accepted
    cache.accept(accountInfo(before.slot() + 11, configProgram, withBaseFeeBumped(2)));
    assertEquals(before.slot() + 11, cache.globalConfigUpdate().slot());
    assertArrayEquals(withBaseFeeBumped(2), cache.globalConfigUpdate().data());
  }

  /// An account can arrive after a newer read of it. What it holds is old news then: no listener
  /// hears of it, and nothing is logged.
  @Test
  void aLateDeliveryIsNoNews(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final long slot = cache.globalConfigUpdate().slot() + 10;
    final byte[] current = withBaseFeeBumped(1);
    cache.accept(accountInfo(slot, configProgram, current));
    final var installed = cache.globalConfigUpdate();
    assertEquals(slot, installed.slot());
    final var calls = new ArrayList<ListenerCall>();
    cache.subscribe(recordingListener(calls));
    LOG_RECORDS.records.clear();

    // the current config comes last: seen again late, it must not reopen the slots before the newest
    final var deliveries = List.of(
        withAdded(meta(newKey(91), 5, newKey(93), OracleSource.PythLazer)),
        withFirstAssetDecimalsBumped(),
        withUnknownFirstOracleSource(),
        current
    );
    for (final long late : new long[]{slot - 1, slot}) {
      for (final byte[] data : deliveries) {
        cache.accept(accountInfo(late, configProgram, data));
        assertSame(installed, cache.globalConfigUpdate());
        assertEquals(List.of(), names(calls));
        assertEquals(List.of(), LOG_RECORDS.records);
        assertUnlocked(cache);
      }
    }
  }

  @Test
  void aConfigThatCannotBeReadDoesNotHoldBackAnUpdate(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final long slot = cache.globalConfigUpdate().slot();
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    cache.accept(accountInfo(slot + 10, configProgram, withBaseFeeBumped(1)));

    final byte[] cutShort = Arrays.copyOf(withBaseFeeBumped(3), globalConfigData.length / 2);
    assertThrows(RuntimeException.class, () -> cache.accept(accountInfo(slot + 30, configProgram, cutShort)));
    assertEquals(slot + 10, cache.globalConfigUpdate().slot());
    assertUnlocked(cache);

    // neither a config from before that slot nor a readable one from that slot is held back
    cache.accept(accountInfo(slot + 20, configProgram, withBaseFeeBumped(2)));
    assertEquals(slot + 20, cache.globalConfigUpdate().slot());
    cache.accept(accountInfo(slot + 30, configProgram, withBaseFeeBumped(3)));
    assertEquals(slot + 30, cache.globalConfigUpdate().slot());

    // which holds back what is older than itself
    cache.accept(accountInfo(slot + 25, configProgram, withBaseFeeBumped(4)));
    assertEquals(slot + 30, cache.globalConfigUpdate().slot());
  }

  @Test
  void aForeignCopyOfTheConfigDoesNotHoldBackAnUpdate(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var before = cache.globalConfigUpdate();

    cache.accept(accountInfo(before.slot() + 10, PublicKey.NONE, globalConfigData));
    assertSame(before, cache.globalConfigUpdate());

    cache.accept(accountInfo(before.slot() + 5, GlamAccounts.MAIN_NET.configProgram(), withBaseFeeBumped(1)));
    assertEquals(before.slot() + 5, cache.globalConfigUpdate().slot());
  }

  /// The delivery that waits carries the bytes the cache held when it arrived, and a change from
  /// an older slot is installed ahead of it: the cache must end on the newer slot's config.
  @Test
  void theNewestSlotWinsWhateverIsInstalledWhileItWaits(@TempDir final Path tempDir) throws Exception {
    final var cache = createCache(tempDir);
    final var before = cache.globalConfigUpdate();
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var delivery = new FutureTask<Void>(
        () -> cache.accept(accountInfo(before.slot() + 10, configProgram, globalConfigData)), null
    );
    final var worker = new Thread(delivery, "global-config-delivery");
    cache.lock.writeLock().lock();
    try {
      worker.start();
      awaitTrue("the delivery waits for the lock or is done", () -> cache.lock.hasQueuedThread(worker) || delivery.isDone());
      cache.accept(accountInfo(before.slot() + 5, configProgram, withBaseFeeBumped(1)));
      assertEquals(before.slot() + 5, cache.globalConfigUpdate().slot());
      assertEquals(1, cache.lock.getWriteHoldCount(), "accept must release its own hold");
    } finally {
      releaseWriteLock(cache);
      Workers.joinWithin(worker, "the delivery must return once the lock is free");
    }
    assertDoesNotThrow(() -> delivery.get(), "accept threw");

    assertArrayEquals(globalConfigData, cache.globalConfigUpdate().data());
    assertEquals(before.slot() + 10, cache.globalConfigUpdate().slot());
  }

  @Test
  void acceptValidNewerConfigReplacesPersistsAndSignals(@TempDir final Path tempDir) throws Exception {
    final var cache = createCache(tempDir);
    final var before = cache.globalConfigUpdate();
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();

    final var globalConfig = GlobalConfig.read(globalConfigData, 0);
    final byte[] changed = new GlobalConfig(
        globalConfig._address(), globalConfig.discriminator(),
        globalConfig.admin(), globalConfig.feeAuthority(), globalConfig.referrer(),
        globalConfig.baseFeeBps() + 1, globalConfig.flowFeeBps(),
        globalConfig.assetMetas()
    ).write();

    final long newSlot = before.slot() + 42;
    cache.accept(accountInfo(newSlot, configProgram, changed));

    final var after = cache.globalConfigUpdate();
    assertNotSame(before, after);
    assertEquals(newSlot, after.slot());
    assertArrayEquals(changed, after.data());
    // asset metas were re-validated and survive intact
    assertNotNull(cache.topPriorityForMint(SolanaAccounts.MAIN_NET.wrappedSolTokenMint()));

    // a caller holding the previous update sees the new one without waiting
    assertSame(after, cache.awaitNewGlobalConfig(before, 1L));
    assertUnlocked(cache);

    // and the update was persisted for the next restart
    final var persistedPath = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    try (final var in = new GZIPInputStream(Files.newInputStream(persistedPath))) {
      assertArrayEquals(changed, in.readAllBytes());
    }
  }

  @Test
  void acceptInvalidNewerConfigInvalidatesTheCache(@TempDir final Path tempDir) throws Exception {
    final var cache = createCache(tempDir);
    final var before = cache.globalConfigUpdate();
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var called = new AtomicReference<String>();
    cache.subscribe(new TestGlobalConfigListener(called));

    final byte[] invalid = withFirstAssetDecimalsBumped();

    cache.accept(accountInfo(before.slot() + 1, configProgram, invalid));

    assertNull(cache.globalConfig());
    assertEquals("onDecimalsChange", called.get());
    assertLogged("Inconsistent Asset Decimals Across GlobalConfig");
    // a waiter learns the config is gone rather than blocking
    assertNull(cache.awaitNewGlobalConfig(before, 1L));
    // and so do checked lookups after the invalidation
    assertNull(cache.topPriorityForMintChecked(
        MintContext.createContext(SolanaAccounts.MAIN_NET,
            PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"), 6, 0
        )
    ));
    // which release their read lock on the invalidated miss as on any other
    assertUnlocked(cache);

    // updates keep arriving after an invalidation, and do not bring the cache back
    cache.accept(accountInfo(before.slot() + 2, configProgram, withBaseFeeBumped(1)));
    assertNull(cache.globalConfig());
    assertUnlocked(cache);
  }

  @Test
  void topPriorityForMintCheckedValidatesDecimals(@TempDir final Path tempDir) {
    final var usdc = PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");

    final var matching = createCache(tempDir, new MintCache() {
          @Override
          public MintContext get(final PublicKey mintPubkey) {
            return mintPubkey.equals(usdc)
                ? MintContext.createContext(SolanaAccounts.MAIN_NET, usdc, 6, 0)
                : null;
          }

          @Override
          public MintContext setGet(final MintContext mintContext) {
            return mintContext;
          }

          @Override
          public MintContext delete(final PublicKey mintPubkey) {
            return null;
          }

          @Override
          public void close() {
          }
        }
    );
    final var meta = matching.topPriorityForMintChecked(usdc);
    assertNotNull(meta);
    assertEquals(usdc, meta.asset());
    assertSame(meta, matching.topPriorityForMintChecked(MintContext.createContext(SolanaAccounts.MAIN_NET, usdc, 6, 0)));
    // both agreeing lookups released their read lock. A leaked hold is invisible to the
    // answers, and the mismatch below would leak its own and then park this thread on the
    // write lock -- a read hold cannot be upgraded -- so the leak has to fail here
    assertUnlocked(matching);
    assertNotNull(matching.globalConfig());

    // the mint arrives after the start, which would refuse a file that disagrees with it
    final var mintCache = new InMemoryMintCache();
    final var mismatched = createCache(tempDir, mintCache);
    mintCache.setGet(MintContext.createContext(SolanaAccounts.MAIN_NET, usdc, 9, 0));
    final var called = new AtomicReference<String>();
    mismatched.subscribe(new TestGlobalConfigListener(called));
    final var invalidated = new AtomicReference<GlobalConfigUpdate>();
    mismatched.subscribe(new GlobalConfigListener() {
                           @Override
                           public void onInvalidDecimals(final PublicKey mint,
                                                         final int mintDecimals,
                                                         final AssetMetaContext assetMeta,
                                                         final GlobalConfigUpdate globalConfigUpdate) {
                             invalidated.set(globalConfigUpdate);
                           }
                         }
    );
    final var before = mismatched.globalConfig();
    // decimals disagreement is unrecoverable: throw and drop the cached config
    assertThrows(IllegalStateException.class, () -> mismatched.topPriorityForMintChecked(usdc));
    // the write lock is released even on the throwing path
    assertUnlocked(mismatched);
    assertEquals("onInvalidDecimals", called.get());
    assertSame(before, invalidated.get());
    assertLogged("GlobalConfig decimals for Asset does not match Mint");
    assertNull(mismatched.globalConfig());
  }

  @Test
  void aLookupThatLosesTheInvalidationRaceIsAMiss(@TempDir final Path tempDir) throws Exception {
    final var cache = createCache(tempDir);
    final var called = new AtomicReference<String>();
    cache.subscribe(new TestGlobalConfigListener(called));
    final var mismatched = MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, 9, 0);
    final var lookup = new FutureTask<>(() -> cache.topPriorityForMintChecked(mismatched));
    final var worker = new Thread(lookup, "global-config-lookup");
    final var readLock = cache.lock.readLock();
    readLock.lock();
    try {
      worker.start();
      awaitTrue("the lookup waits to invalidate or is done", () -> cache.lock.hasQueuedThread(worker) || lookup.isDone());
      assertFalse(lookup.isDone(), "the lookup must wait for the write lock");
      cache.globalConfigUpdate = null;
      cache.assetMetaMap = null;
    } finally {
      readLock.unlock();
    }
    Workers.joinWithin(worker, "the lookup must return once the lock is free");

    assertNull(lookup.get());
    assertNull(called.get(), "an invalidation is reported once, by whoever made it");
    assertEquals(List.of(), LOG_RECORDS.records);
    assertUnlocked(cache);
  }

  /// The mismatch was seen against a config that a newer one has replaced before the lookup got the
  /// write lock: only the newer one may be judged.
  @Test
  void aLookupIsJudgedByTheConfigInstalledWhileItWaited(@TempDir final Path tempDir) throws Exception {
    final var metas = GlobalConfig.read(globalConfigData, 0).assetMetas();
    assertEquals(USDC, metas[0].asset());
    assertEquals(1, Arrays.stream(metas).filter(meta -> meta.asset().equals(USDC)).count());
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var nineDecimals = MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, 9, 0);

    // the newer config no longer has the mint, agrees with it, or disagrees with it as well
    for (final int newerDecimals : new int[]{-1, 9, 7}) {
      final var newerMetas = newerDecimals < 0 ? Arrays.copyOfRange(metas, 1, metas.length) : metas.clone();
      if (newerDecimals >= 0) {
        final var usdc = metas[0];
        newerMetas[0] = new AssetMeta(USDC, newerDecimals, usdc.oracle(), usdc.oracleSource(),
            usdc.maxAgeSeconds(), usdc.priority(), usdc.padding()
        );
      }
      final var newerFile = FileUtils.resolveCompressedAccountPath(tempDir.resolve(newerDecimals + ""), GLOBAL_CONFIG_KEY);
      final var newer = (GlobalConfigCacheImpl) start(
          newerFile, NULL_MINT_CACHE, rpcCaller(accountInfo(7L, configProgram, withAssetMetas(newerMetas))), new ArrayList<>()
      ).join();
      final var newerUpdate = newer.globalConfigUpdate();

      final var cache = createCache(tempDir);
      final var calls = new ArrayList<ListenerCall>();
      cache.subscribe(recordingListener(calls));
      final var lookup = new FutureTask<>(() -> cache.topPriorityForMintChecked(nineDecimals));
      final var worker = new Thread(lookup, "global-config-lookup");
      final var readLock = cache.lock.readLock();
      readLock.lock();
      try {
        worker.start();
        awaitTrue("the lookup waits to invalidate or is done", () -> cache.lock.hasQueuedThread(worker) || lookup.isDone());
        assertFalse(lookup.isDone(), "the lookup must wait for the write lock");
        cache.globalConfigUpdate = newerUpdate;
        cache.assetMetaMap = newer.assetMetaMap;
      } finally {
        readLock.unlock();
        Workers.joinWithin(worker, "the lookup must return once the lock is free");
      }

      if (newerDecimals == 7) {
        assertInstanceOf(IllegalStateException.class, assertThrows(ExecutionException.class, lookup::get).getCause());
        assertNull(cache.globalConfig());
        assertEquals(List.of("onInvalidDecimals"), names(calls));
        assertEquals(7, ((AssetMetaContext) calls.getFirst().args().get(2)).decimals());
        assertSame(newerUpdate, calls.getFirst().args().getLast());
      } else {
        assertSame(newerDecimals < 0 ? null : newer.topPriorityForMint(USDC), lookup.get());
        assertSame(newerUpdate, cache.globalConfig());
        assertEquals(List.of(), calls);
      }
      assertUnlocked(cache);
    }
  }

  private static GlobalConfigListener throwingListener(final List<ListenerCall> calls) {
    final var recording = recordingListener(calls);
    return (GlobalConfigListener) java.lang.reflect.Proxy.newProxyInstance(
        GlobalConfigListener.class.getClassLoader(),
        new Class<?>[]{GlobalConfigListener.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "hashCode" -> System.identityHashCode(proxy);
          case "equals" -> proxy == args[0];
          default -> {
            method.invoke(recording, args);
            throw new UnsupportedOperationException("listener failed in " + method.getName());
          }
        }
    );
  }

  private static byte[] withAdded(final AssetMeta... added) {
    final var metas = GlobalConfig.read(globalConfigData, 0).assetMetas();
    final var extended = Arrays.copyOf(metas, metas.length + added.length);
    System.arraycopy(added, 0, extended, metas.length, added.length);
    return withAssetMetas(extended);
  }

  private static AssetMeta meta(final PublicKey asset,
                                final int decimals,
                                final PublicKey oracle,
                                final OracleSource source) {
    return new AssetMeta(asset, decimals, oracle, source, 30, 0, GlobalConfig.read(globalConfigData, 0).assetMetas()[0].padding());
  }

  private static byte[] withLast(final AssetMeta last) {
    final var metas = GlobalConfig.read(globalConfigData, 0).assetMetas();
    metas[metas.length - 1] = last;
    return withAssetMetas(metas);
  }

  /// Whatever its listeners do, a cache drops the config that it rejects, installs the one that it
  /// accepts, and tells every listener.
  @Test
  void aFailingListenerDoesNotDecideWhatBecomesOfAConfig(@TempDir final Path tempDir) {
    final var metas = GlobalConfig.read(globalConfigData, 0).assetMetas();
    final var first = metas[0];
    final var last = metas[metas.length - 1];
    assertEquals(1, Arrays.stream(metas).filter(meta -> meta.asset().equals(last.asset())).count());
    final PublicKey mint = newKey(91), otherMint = newKey(92), oracle = newKey(93), otherOracle = newKey(94), knownMint = newKey(95);
    final var lazer = OracleSource.PythLazer;
    final var pull = OracleSource.PythPull;

    final var rejected = Map.of(
        "onDecimalsChange", withFirstAssetDecimalsBumped(),
        "onInconsistentOracleSource", withFirstOracleSource(pull),
        "onInvalidOracleSource", withAdded(meta(mint, 5, oracle, OracleSource.Pyth)),
        "onInconsistentOracleSourceAcrossConfigs", withAdded(meta(mint, 5, first.oracle(), pull)),
        "onInconsistentOracleSourceWithinConfig", withAdded(meta(mint, 5, oracle, lazer), meta(otherMint, 5, oracle, pull)),
        "onDuplicateOracleForAsset", withAdded(meta(mint, 5, oracle, lazer), meta(mint, 5, oracle, lazer)),
        "onInconsistentDecimalsWithinConfig", withAdded(meta(mint, 5, oracle, lazer), meta(mint, 6, otherOracle, lazer)),
        "onInconsistentDecimals", withLast(meta(last.asset(), last.decimals() + 1, oracle, lazer)),
        "onDecimalsDoNotMatchMint", withAdded(meta(knownMint, 5, oracle, lazer))
    );
    final var updates = new HashMap<>(rejected);
    updates.putAll(Map.of(
        "onAssetMetaRemoved", withAssetMetas(Arrays.copyOf(metas, metas.length - 1)),
        "onAssetMetaAdded", withAdded(meta(mint, 5, oracle, lazer)),
        "onOracleConfigurationChange", withLast(withPriority(last, last.priority() + 1)),
        "onUnexpectedOracleChange", withLast(meta(mint, 5, oracle, lazer))
    ));

    for (final var entry : updates.entrySet()) {
      final var name = entry.getKey();
      final var mintCache = new InMemoryMintCache();
      mintCache.setGet(MintContext.createContext(SolanaAccounts.MAIN_NET, knownMint, 6, 0));
      final var cache = createCache(tempDir, mintCache, recordingFetcher(new ArrayList<>()), Duration.ofSeconds(30));
      final var calls = List.of(new ArrayList<ListenerCall>(), new ArrayList<ListenerCall>());
      calls.forEach(each -> cache.subscribe(throwingListener(each)));
      final long slot = cache.globalConfigUpdate().slot() + 1;
      final var account = accountInfo(slot, GlamAccounts.MAIN_NET.configProgram(), entry.getValue());
      assertDoesNotThrow(() -> cache.accept(account), name);
      calls.forEach(each -> assertEquals(name, each.getLast().name()));
      assertEquals(names(calls.getFirst()), names(calls.getLast()));
      if (rejected.containsKey(name)) {
        assertNull(cache.globalConfig(), name);
        assertNull(cache.assetMetaMap, name);
      } else {
        assertEquals(slot, cache.globalConfig().slot(), name);
        assertArrayEquals(entry.getValue(), cache.globalConfig().data(), name);
      }
      assertUnlocked(cache);
    }
  }

  /// Lets `reaction` run once, on the thread and under the lock of the `accept` that calls the listener.
  private static GlobalConfigListener reacting(final Runnable reaction) {
    final var pending = new AtomicReference<>(reaction);
    final Runnable once = () -> {
      final var next = pending.getAndSet(null);
      if (next != null) {
        next.run();
      }
    };
    return new GlobalConfigListener() {
      @Override
      public void onAssetMetaAdded(final long slot,
                                   final AssetMetaContext[] previous,
                                   final AssetMetaContext[] latest) {
        once.run();
      }

      @Override
      public void onDecimalsChange(final long slot, final AssetMetaContext previous, final AssetMetaContext latest) {
        once.run();
      }
    };
  }

  /// A listener that looks a mint up can find that its decimals contradict the config in use. The
  /// update it was being told of does not bring the cache back, whether or not the listener handles
  /// the failed lookup.
  @Test
  void anUpdateDoesNotReviveACacheThatItsListenerInvalidated(@TempDir final Path tempDir) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    final var nineDecimals = MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, 9, 0);
    final var update = withAdded(meta(newKey(91), 5, newKey(93), OracleSource.PythLazer));
    for (final boolean handled : new boolean[]{false, true}) {
      final var fetched = new ArrayList<List<PublicKey>>();
      final var cache = createCache(tempDir, NULL_MINT_CACHE, recordingFetcher(fetched), Duration.ofSeconds(30));
      fetched.clear();
      final long slot = cache.globalConfigUpdate().slot();
      cache.subscribe(reacting(() -> {
            if (handled) {
              assertThrows(IllegalStateException.class, () -> cache.topPriorityForMintChecked(nineDecimals));
            } else {
              cache.topPriorityForMintChecked(nineDecimals);
            }
          }
      ));
      cache.accept(accountInfo(slot + 1, GlamAccounts.MAIN_NET.configProgram(), update));

      assertLogged("GlobalConfig decimals for Asset does not match Mint");
      assertNull(cache.globalConfig());
      assertNull(cache.assetMetaMap);
      assertArrayEquals(globalConfigData, FileUtils.readAccountData(globalConfigFile).data(), "the file keeps the older config");
      assertEquals(List.of(), fetched);
      assertUnlocked(cache);
      LOG_RECORDS.records.clear();
    }
  }

  /// What a listener delivers while an update is being checked is decided first. The update then
  /// neither replaces nor invalidates a config that was seen at its own slot or later.
  @Test
  void anUpdateGivesWayToOneThatItsListenerDelivered(@TempDir final Path tempDir) {
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var added = withAdded(meta(newKey(91), 5, newKey(93), OracleSource.PythLazer));
    final var otherAdded = withAdded(meta(newKey(92), 5, newKey(94), OracleSource.PythLazer));
    for (final var update : List.of(added, withFirstAssetDecimalsBumped())) {
      final boolean valid = update == added;
      for (final var delivered : List.of(globalConfigData, otherAdded)) {
        for (final int offset : new int[]{-1, 0, 1}) {
          final var cache = createCache(tempDir);
          final long slot = cache.globalConfigUpdate().slot() + 10;
          cache.subscribe(reacting(() -> cache.accept(accountInfo(slot + offset, configProgram, delivered))));
          cache.accept(accountInfo(slot, configProgram, update));

          final var fixture = "valid " + valid + ", new config delivered " + (delivered == otherAdded) + ", offset " + offset;
          if (offset < 0 && delivered == globalConfigData) {
            // the config in use, seen again before this update's slot, holds nothing back
            assertArrayEquals(valid ? update : null, valid ? cache.globalConfig().data() : null, fixture);
            assertEquals(valid, cache.globalConfig() != null, fixture);
          } else {
            assertNotNull(cache.globalConfig(), fixture);
            assertArrayEquals(delivered, cache.globalConfig().data(), fixture);
            cache.accept(accountInfo(slot + offset, configProgram, added));
            assertArrayEquals(delivered, cache.globalConfig().data(), fixture + ": its slot is remembered");
          }
          assertUnlocked(cache);
        }
      }
    }
  }

  @Test
  void aFailingListenerDoesNotStopARotation(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var config = GlobalConfig.read(globalConfigData, 0);
    final var retired = config.assetMetas().clone();
    retired[0] = withPriority(retired[0], -1);
    final var rotated = config.assetMetas().clone();
    rotated[0] = meta(retired[0].asset(), retired[0].decimals(), newKey(96), retired[0].oracleSource());
    final var calls = List.of(new ArrayList<ListenerCall>(), new ArrayList<ListenerCall>());
    assertNotNull(GlobalConfigCacheImpl.createMapChecked(
        1L, contexts(config, retired), cache.assetMetaMap, contexts(config, rotated), NULL_MINT_CACHE,
        calls.stream().map(GlobalConfigCacheTests::throwingListener).collect(Collectors.toSet())
    ));
    calls.forEach(each -> assertEquals(List.of("onOracleEntryRotation"), names(each)));
  }

  @Test
  void aFailingListenerDoesNotHideWhyALookupFailed(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var calls = List.of(new ArrayList<ListenerCall>(), new ArrayList<ListenerCall>());
    calls.forEach(each -> cache.subscribe(throwingListener(each)));
    final var failure = assertThrows(
        IllegalStateException.class,
        () -> cache.topPriorityForMintChecked(MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, 9, 0))
    );
    assertTrue(failure.getMessage().contains("does not match Mint"), failure::getMessage);
    calls.forEach(each -> assertEquals(List.of("onInvalidDecimals"), names(each)));
    assertNull(cache.globalConfig());
    assertUnlocked(cache);
  }

  private static AssetMetaContext[] contexts(final GlobalConfig config, final AssetMeta[] metas) {
    return AssetMetaContext.mapAssetMetas(new GlobalConfig(
        config._address(), config.discriminator(), config.admin(), config.feeAuthority(),
        config.referrer(), config.baseFeeBps(), config.flowFeeBps(), metas
    ));
  }

  private static AssetMeta withPriority(final AssetMeta meta, final int priority) {
    return new AssetMeta(meta.asset(), meta.decimals(), meta.oracle(), meta.oracleSource(),
        meta.maxAgeSeconds(), priority, meta.padding()
    );
  }

  /// The rejection paths are covered above; these are the transitions that must
  /// be *accepted* and reported, where a dropped notification leaves listeners
  /// unaware that an oracle moved.
  @Test
  void anOracleConfigurationChangeIsAcceptedAndReported(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var metas = config.assetMetas();

    // same asset and oracle, different maxAgeSeconds
    final var ageChanged = Arrays.copyOf(metas, metas.length);
    final var first = metas[0];
    ageChanged[0] = new AssetMeta(first.asset(), first.decimals(), first.oracle(), first.oracleSource(),
        first.maxAgeSeconds() + 5, first.priority(), first.padding()
    );

    var called = new AtomicReference<String>();
    var result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        contexts(config, ageChanged), NULL_MINT_CACHE, Set.of(new TestGlobalConfigListener(called))
    );
    assertNotNull(result, "a changed max age is a valid config");
    assertEquals("onOracleConfigurationChange", called.get());
    assertLogged("Oracle Configuration Change");

    // and the same via priority alone
    final var priorityChanged = Arrays.copyOf(metas, metas.length);
    priorityChanged[0] = withPriority(first, first.priority() + 3);
    called = new AtomicReference<>();
    result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        contexts(config, priorityChanged), NULL_MINT_CACHE, Set.of(new TestGlobalConfigListener(called))
    );
    assertNotNull(result);
    assertEquals("onOracleConfigurationChange", called.get());
  }

  @Test
  void anUnchangedConfigIsAcceptedWithoutNotifying(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);

    final var called = new AtomicReference<String>();
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        contexts(config, config.assetMetas()), NULL_MINT_CACHE, Set.of(new TestGlobalConfigListener(called))
    );
    // identical lengths are not a removal, and nothing moved
    assertNotNull(result);
    assertNull(called.get(), () -> "unexpected notification: " + called.get());
    assertEquals(previous.assetMetaContexts().length, result.values().stream().mapToInt(v -> v.length).sum());
  }

  @Test
  void aRotatedOracleEntryIsReported(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var metas = config.assetMetas();

    // a negative priority marks an entry as replaceable: swapping its oracle is
    // a rotation rather than an unexpected change
    final var previousMetas = Arrays.copyOf(metas, metas.length);
    previousMetas[0] = withPriority(metas[0], -1);
    final var rotated = Arrays.copyOf(metas, metas.length);
    rotated[0] = new AssetMeta(metas[0].asset(), metas[0].decimals(), PublicKey.NONE, metas[0].oracleSource(),
        metas[0].maxAgeSeconds(), metas[0].priority(), metas[0].padding()
    );

    final var called = new AtomicReference<String>();
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, contexts(config, previousMetas), cache.assetMetaMap,
        contexts(config, rotated), NULL_MINT_CACHE, Set.of(new TestGlobalConfigListener(called))
    );
    assertNotNull(result);
    assertEquals("onOracleEntryRotation", called.get());
    assertLogged("GlobalConfig Oracle Entry Rotation");
  }

  @Test
  void addedOraclesAreReported(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var metas = config.assetMetas();

    // one fewer entry previously means this config added one
    final var fewer = Arrays.copyOf(metas, metas.length - 1);

    final var called = new AtomicReference<String>();
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, contexts(config, fewer), cache.assetMetaMap,
        contexts(config, metas), NULL_MINT_CACHE, Set.of(new TestGlobalConfigListener(called))
    );
    assertNotNull(result, "adding an oracle is valid");
    assertEquals("onAssetMetaAdded", called.get());
    // the added entry is named in the log, not merely counted: the listener
    // fires from outside this loop, so only the log proves it ran
    assertLogged("New GlobalConfig Oracle Entry");
  }


  @Test
  void anEntryChangedWithoutRotationRightsIsLogged(@TempDir final Path tempDir) {
    // covers the two ERROR logs on the rejection branches driven by existing
    // listener tests: the same-index oracle-source change and the unexpected
    // (non-negative-priority) oracle swap
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var metas = config.assetMetas();
    final var first = metas[0];

    final var swapped = Arrays.copyOf(metas, metas.length);
    swapped[0] = new AssetMeta(first.asset(), first.decimals(), PublicKey.NONE,
        first.oracleSource(), first.maxAgeSeconds(), first.priority(), first.padding()
    );
    final var called = new AtomicReference<String>();
    final var capturedContexts = new AtomicReference<AssetMetaContext[]>();
    final var listener = new GlobalConfigListener() {
      @Override
      public void onUnexpectedOracleChange(final long slot,
                                           final AssetMetaContext previous,
                                           final AssetMetaContext latest, final AssetMetaContext[] assetMetaContexts) {
        called.set("onUnexpectedOracleChange");
        capturedContexts.set(assetMetaContexts);
      }
    };
    assertNotNull(previous);
    final var latestContexts = contexts(config, swapped);
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        latestContexts, NULL_MINT_CACHE, Set.of(listener)
    );
    // deliberately flag-and-continue: the swap is logged and notified but the
    // config is still accepted (see the TODO on this branch in createMapChecked)
    assertNotNull(result, "an unexpected oracle swap is currently allowed");
    assertEquals("onUnexpectedOracleChange", called.get());
    // the event hands the LATEST (post-swap) contexts, not the previous array also in scope
    // at the fire site — a listener resyncing from this argument must see what was applied
    assertSame(latestContexts, capturedContexts.get());
    assertLogged("Unexpected GlobalConfig Oracle Change");
  }

  @Test
  void aDeprecatedOracleSourceIsRejected(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var metas = Arrays.copyOf(config.assetMetas(), config.assetMetas().length);
    final var first = metas[0];
    // Pyth (push) is retired; only the pull/lazer family is valid
    metas[0] = new AssetMeta(first.asset(), first.decimals(), first.oracle(),
        OracleSource.Pyth, first.maxAgeSeconds(), first.priority(), first.padding()
    );

    final var called = new AtomicReference<String>();
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, contexts(config, metas), cache.assetMetaMap,
        contexts(config, metas), NULL_MINT_CACHE, Set.of(new TestGlobalConfigListener(called))
    );
    assertNull(result);
    assertEquals("onInvalidOracleSource", called.get());
    assertLogged("GlobalConfig Invalid OracleSource");
  }

  @Test
  void aMintCacheDecimalsMismatchRejectsTheConfig(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var usdc = PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");

    final var wrongDecimals = new MintCache() {
      @Override
      public MintContext get(final PublicKey mintPubkey) {
        return mintPubkey.equals(usdc)
            ? MintContext.createContext(SolanaAccounts.MAIN_NET, usdc, 9, 0)
            : null;
      }

      @Override
      public MintContext setGet(final MintContext mintContext) {
        return mintContext;
      }

      @Override
      public MintContext delete(final PublicKey mintPubkey) {
        return null;
      }

      @Override
      public void close() {
      }
    };
    final var called = new AtomicReference<String>();
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        contexts(config, config.assetMetas()), wrongDecimals, Set.of(new TestGlobalConfigListener(called))
    );
    assertNull(result, "the on-chain mint is the authority on decimals");
    assertEquals("onDecimalsDoNotMatchMint", called.get());
    assertLogged("GlobalConfig Asset Decimals Does Not Match Mint");
  }

  @Test
  void aCrossConfigDecimalsChangeIsRejected(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var metas = Arrays.copyOf(config.assetMetas(), config.assetMetas().length);
    final var first = metas[0];
    // the oracle changes too, so the per-index comparison flags-and-continues
    // and the cross-config decimals sweep is what must reject the config
    metas[0] = new AssetMeta(first.asset(), first.decimals() + 1, PublicKey.NONE,
        first.oracleSource(), first.maxAgeSeconds(), first.priority(), first.padding()
    );

    final var called = new AtomicReference<String>();
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        contexts(config, metas), NULL_MINT_CACHE, Set.of(new TestGlobalConfigListener(called))
    );
    assertNull(result, "an asset cannot change decimals between configs");
    assertEquals("onInconsistentDecimals", called.get());
    assertLogged("Inconsistent Asset Decimals Across GlobalConfig's");
  }

  @Test
  void anOracleReusedWithADifferentSourceIsRejected(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var metas = Arrays.copyOf(config.assetMetas(), config.assetMetas().length);
    final var first = metas[0];
    int j = -1;
    for (int i = 1; i < metas.length; ++i) {
      if (metas[i].oracleSource() != first.oracleSource()) {
        j = i;
        break;
      }
    }
    assertTrue(j > 0, "fixture holds multiple oracle sources");
    final var reused = metas[j];
    metas[j] = new AssetMeta(reused.asset(), reused.decimals(), first.oracle(),
        reused.oracleSource(), reused.maxAgeSeconds(), reused.priority(), reused.padding()
    );

    final var called = new AtomicReference<String>();
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        contexts(config, metas), NULL_MINT_CACHE, Set.of(new TestGlobalConfigListener(called))
    );
    assertNull(result, "one oracle account cannot serve two sources");
    assertEquals("onInconsistentOracleSourceAcrossConfigs", called.get());
    assertLogged("Inconsistent OracleSource Across Configs");
  }

  @Test
  void aMatchingMintCacheAcceptsTheConfig(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var usdc = PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");

    final var agreeing = new MintCache() {
      @Override
      public MintContext get(final PublicKey mintPubkey) {
        return mintPubkey.equals(usdc)
            ? MintContext.createContext(SolanaAccounts.MAIN_NET, usdc, 6, 0)
            : null;
      }

      @Override
      public MintContext setGet(final MintContext mintContext) {
        return mintContext;
      }

      @Override
      public MintContext delete(final PublicKey mintPubkey) {
        return null;
      }

      @Override
      public void close() {
      }
    };
    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        contexts(config, config.assetMetas()), agreeing, Set.of()
    );
    assertNotNull(result, "an agreeing mint cache is not a rejection");
    assertNotNull(result.get(usdc));
  }

  @Test
  void multipleOraclesForOneAssetServeTopPriorityFirst(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var previous = cache.globalConfigUpdate();
    final var config = GlobalConfig.read(previous.data(), 0);
    final var metas = config.assetMetas();
    final var first = metas[0];

    // demote the existing entry in place and append a BETTER priority under a
    // new oracle: only the final per-asset sort can serve the appended entry first
    final var extended = Arrays.copyOf(metas, metas.length + 1);
    extended[0] = withPriority(first, first.priority() + 5);
    extended[metas.length] = new AssetMeta(first.asset(), first.decimals(), PublicKey.NONE,
        first.oracleSource(), first.maxAgeSeconds(), first.priority(), first.padding()
    );

    final var result = GlobalConfigCacheImpl.createMapChecked(
        1L, previous.assetMetaContexts(), cache.assetMetaMap,
        contexts(config, extended), NULL_MINT_CACHE, Set.of()
    );
    assertNotNull(result);
    final var entries = result.get(first.asset());
    assertEquals(2, entries.length);
    assertEquals(PublicKey.NONE, entries[0].oracle(), "the appended better priority entry is served first");
    assertEquals(first.priority(), entries[0].priority());
    assertEquals(first.priority() + 5, entries[1].priority());
    assertEquals(first.oracle(), entries[1].oracle());
  }

  private record TestGlobalConfigListener(AtomicReference<String> called) implements GlobalConfigListener {

    @Override
    public void onInvalidDecimals(final PublicKey mint,
                                  final int mintDecimals,
                                  final AssetMetaContext assetMeta,
                                  final GlobalConfigUpdate globalConfigUpdate) {
      called.set("onInvalidDecimals");
    }

    @Override
    public void onAssetMetaRemoved(final long slot,
                                   final AssetMetaContext[] previous,
                                   final AssetMetaContext[] latest) {
      called.set("onAssetMetaRemoved");
    }

    @Override
    public void onAssetMetaAdded(final long slot,
                                 final AssetMetaContext[] previous,
                                 final AssetMetaContext[] latest) {
      called.set("onAssetMetaAdded");
    }

    @Override
    public void onDecimalsChange(final long slot,
                                 final AssetMetaContext previous,
                                 final AssetMetaContext latest) {
      called.set("onDecimalsChange");
    }

    @Override
    public void onInconsistentOracleSource(final long slot,
                                           final AssetMetaContext previous,
                                           final AssetMetaContext latest) {
      called.set("onInconsistentOracleSource");
    }

    @Override
    public void onOracleConfigurationChange(final long slot,
                                            final AssetMetaContext previous,
                                            final AssetMetaContext latest, final AssetMetaContext[] assetMetaContexts) {
      called.set("onOracleConfigurationChange");
    }

    @Override
    public void onOracleEntryRotation(final long slot,
                                      final AssetMetaContext previous,
                                      final AssetMetaContext latest, final AssetMetaContext[] assetMetaContexts) {
      called.set("onOracleEntryRotation");
    }

    @Override
    public void onUnexpectedOracleChange(final long slot,
                                         final AssetMetaContext previous,
                                         final AssetMetaContext latest, final AssetMetaContext[] assetMetaContexts) {
      called.set("onUnexpectedOracleChange");
    }

    @Override
    public void onInconsistentDecimals(final long slot,
                                       final AssetMetaContext previous,
                                       final AssetMetaContext latest) {
      called.set("onInconsistentDecimals");
    }

    @Override
    public void onDecimalsDoNotMatchMint(final long slot,
                                         final MintContext mintContext,
                                         final AssetMetaContext assetMeta) {
      called.set("onDecimalsDoNotMatchMint");
    }

    @Override
    public void onInvalidOracleSource(final long slot,
                                      final AssetMetaContext assetMeta) {
      called.set("onInvalidOracleSource");
    }

    @Override
    public void onInconsistentOracleSourceAcrossConfigs(final long slot,
                                                        final OracleSource previousOracleSource,
                                                        final AssetMetaContext assetMeta) {
      called.set("onInconsistentOracleSourceAcrossConfigs");
    }

    @Override
    public void onInconsistentOracleSourceWithinConfig(final long slot,
                                                       final AssetMetaContext a,
                                                       final AssetMetaContext b) {
      called.set("onInconsistentOracleSourceWithinConfig");
    }

    @Override
    public void onDuplicateOracleForAsset(final long slot,
                                          final AssetMetaContext a,
                                          final AssetMetaContext b) {
      called.set("onDuplicateOracleForAsset");
    }

    @Override
    public void onInconsistentDecimalsWithinConfig(final long slot,
                                                   final AssetMetaContext a,
                                                   final AssetMetaContext b) {
      called.set("onInconsistentDecimalsWithinConfig");
    }
  }

  private static systems.glam.services.rpc.AccountFetcher scriptedFetcher(
      final java.util.concurrent.atomic.AtomicInteger consumerQueues,
      final List<List<PublicKey>> batchQueued,
      final java.util.function.Supplier<systems.glam.services.rpc.AccountResult> resultSupplier) {
    return (systems.glam.services.rpc.AccountFetcher) java.lang.reflect.Proxy.newProxyInstance(
        systems.glam.services.rpc.AccountFetcher.class.getClassLoader(),
        new Class<?>[]{systems.glam.services.rpc.AccountFetcher.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "priorityQueue" -> {
            if (method.getReturnType() == java.util.concurrent.CompletableFuture.class) {
              yield java.util.concurrent.CompletableFuture.completedFuture(resultSupplier.get());
            }
            consumerQueues.incrementAndGet();
            yield null;
          }
          case "priorityQueueBatchable" -> {
            @SuppressWarnings("unchecked") final var keys = (List<PublicKey>) args[0];
            batchQueued.add(List.copyOf(keys));
            yield null;
          }
          default -> throw new UnsupportedOperationException(method.getName());
        }
    );
  }

  private static GlobalConfigCacheImpl createCache(final Path tempDir,
                                                   final MintCache mintCache,
                                                   final systems.glam.services.rpc.AccountFetcher fetcher,
                                                   final Duration fetchDelay) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    try {
      FileUtils.writeCompressedAccountData(tempDir, GLOBAL_CONFIG_KEY, globalConfigData);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return (GlobalConfigCacheImpl) GlobalConfigCache.initCache(
        globalConfigFile,
        GlamAccounts.MAIN_NET.configProgram(),
        GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET,
        mintCache,
        null,
        fetcher,
        fetchDelay
    ).join();
  }

  private static GlobalConfigCacheImpl createCache(final Path tempDir,
                                                   final systems.glam.services.rpc.AccountFetcher fetcher,
                                                   final Duration fetchDelay,
                                                   final systems.glam.services.LoopHeartbeat heartbeat) {
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    try {
      FileUtils.writeCompressedAccountData(tempDir, GLOBAL_CONFIG_KEY, globalConfigData);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return (GlobalConfigCacheImpl) GlobalConfigCache.initCache(
        globalConfigFile,
        GlamAccounts.MAIN_NET.configProgram(),
        GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET,
        NULL_MINT_CACHE,
        null,
        fetcher,
        fetchDelay,
        heartbeat
    ).join();
  }

  /// Counts the run loop's consumer-style refresh requests and hands each call's ordinal
  /// to `onQueue` on the queueing thread -- the loop's own -- so a test can interrupt or
  /// invalidate from inside the cycle it wants to be the last, and a removed tick then
  /// fails a count instead of hanging the loop.
  private static systems.glam.services.rpc.AccountFetcher refreshCountingFetcher(
      final java.util.concurrent.atomic.AtomicInteger consumerQueues,
      final java.util.function.IntConsumer onQueue) {
    return (systems.glam.services.rpc.AccountFetcher) java.lang.reflect.Proxy.newProxyInstance(
        systems.glam.services.rpc.AccountFetcher.class.getClassLoader(),
        new Class<?>[]{systems.glam.services.rpc.AccountFetcher.class},
        (proxy, method, args) -> {
          if (method.getName().equals("priorityQueue") && method.getReturnType() == void.class) {
            onQueue.accept(consumerQueues.incrementAndGet());
            return null;
          }
          if (method.getName().equals("priorityQueueBatchable")) {
            return null; // the mints missing at the start
          }
          throw new UnsupportedOperationException(method.getName());
        }
    );
  }

  @Test
  void theRunLoopTicksOncePerRefreshCycle(@TempDir final Path tempDir) throws InterruptedException {
    final var consumerQueues = new java.util.concurrent.atomic.AtomicInteger();
    final var heartbeat = new RecordingHeartbeat();
    // a zero delay makes every wait lapse at once; the third refresh request
    // interrupts the loop, whose wait then throws before that cycle completes
    final var fetcher = refreshCountingFetcher(consumerQueues, call -> {
          if (call == 3) {
            Thread.currentThread().interrupt();
          }
        }
    );
    final var cache = createCache(tempDir, fetcher, Duration.ZERO, heartbeat);

    // on its own thread: a loop that stops re-queuing -- a lapsed delay no longer
    // ending its wait -- never reaches the third request, and must fail the bounded
    // join rather than spin the test thread until the watchdog
    final var worker = new Thread(cache::run, "global-config-cache");
    worker.start();
    Workers.joinWithin(worker, "the third refresh request must interrupt the loop out of its wait");

    // two cycles waited out their delay; the interrupted third is an exit
    assertEquals(3, consumerQueues.get());
    assertEquals(2, heartbeat.ticks());
    assertUnlocked(cache);
  }

  @Test
  void theInvalidationExitDoesNotTick(@TempDir final Path tempDir) throws InterruptedException {
    final var consumerQueues = new java.util.concurrent.atomic.AtomicInteger();
    final var heartbeat = new RecordingHeartbeat();
    final var cacheRef = new AtomicReference<GlobalConfigCacheImpl>();
    // the second refresh request finds the cache invalidated, as a rejected
    // replacement would leave it: the loop must return, not count a cycle
    final var fetcher = refreshCountingFetcher(consumerQueues, call -> {
          if (call == 2) {
            final var cache = cacheRef.get();
            cache.globalConfigUpdate = null;
            cache.assetMetaMap = null;
          }
        }
    );
    final var cache = createCache(tempDir, fetcher, Duration.ZERO, heartbeat);
    cacheRef.set(cache);

    final var worker = new Thread(cache::run, "global-config-cache");
    worker.start();
    Workers.joinWithin(worker, "the invalidated cache must end the loop at its next wake-up");

    assertEquals(2, consumerQueues.get());
    assertEquals(1, heartbeat.ticks());
    assertNull(cache.globalConfig());
    assertUnlocked(cache);
  }

  /// Bounded by the house fixture deadline, which sits inside the mutation watchdog's
  /// budget: a condition that never comes fails here rather than racing the watchdog.
  private static void awaitTrue(final String what,
                                final java.util.function.BooleanSupplier condition) throws InterruptedException {
    final long deadline = System.nanoTime()
        + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Workers.FIXTURE_DEADLINE_MILLIS);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, what);
      //noinspection BusyWait
      Thread.sleep(1L);
    }
  }

  private static byte[] withBaseFeeBumped(final int bump) {
    final var globalConfig = GlobalConfig.read(globalConfigData, 0);
    return new GlobalConfig(
        globalConfig._address(), globalConfig.discriminator(),
        globalConfig.admin(), globalConfig.feeAuthority(), globalConfig.referrer(),
        globalConfig.baseFeeBps() + bump, globalConfig.flowFeeBps(),
        globalConfig.assetMetas()
    ).write();
  }

  private static byte[] withFirstAssetDecimalsBumped() {
    final var globalConfig = GlobalConfig.read(globalConfigData, 0);
    final var metas = globalConfig.assetMetas().clone();
    final var first = metas[0];
    metas[0] = new AssetMeta(
        first.asset(), first.decimals() + 1, first.oracle(),
        first.oracleSource(), first.maxAgeSeconds(), first.priority(), first.padding()
    );
    return new GlobalConfig(
        globalConfig._address(), globalConfig.discriminator(),
        globalConfig.admin(), globalConfig.feeAuthority(), globalConfig.referrer(),
        globalConfig.baseFeeBps(), globalConfig.flowFeeBps(),
        metas
    ).write();
  }

  @Test
  void theRunLoopRefetchesOnTheDelayAndStopsWhenInvalidated(@TempDir final Path tempDir) throws Exception {
    final var consumerQueues = new java.util.concurrent.atomic.AtomicInteger();
    final var fetcher = scriptedFetcher(consumerQueues, new ArrayList<>(), () -> null);
    final var cache = createCache(tempDir, NULL_MINT_CACHE, fetcher, Duration.ofMillis(40));

    // an invalid replacement, built up front: one that empties the cache once accepted
    final byte[] invalid = withFirstAssetDecimalsBumped();

    final var runner = new Thread(cache::run, "global-config-cache");
    runner.start();
    // the runner is stopped unconditionally: PIT runs many mutants in one minion JVM, and a
    // runner a failed assertion leaves polling keeps queuing and logging into later ones
    try {
      awaitTrue("the poll loop refetches after the delay", () -> consumerQueues.get() >= 2);

      // the invalid replacement empties the cache; the loop must notice and exit
      cache.accept(accountInfo(cache.globalConfigUpdate().slot() + 1, GlamAccounts.MAIN_NET.configProgram(), invalid));
      assertReleasedByThisThread(cache);

      Workers.joinWithin(runner, "the run loop must stop once the cache is invalidated");
      assertNull(cache.globalConfig());
      assertUnlocked(cache);
    } finally {
      releaseWriteLock(cache);
      runner.interrupt();
      runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
    }
  }

  /// The invalidation runs with the write lock held, so the loop cannot leave its wait in
  /// between: whether it was signalled shows as whether it queues for the lock.
  private static void assertWakesTheParkedLoop(final Path tempDir,
                                               final Consumer<GlobalConfigCacheImpl> invalidate) throws Exception {
    final var consumerQueues = new java.util.concurrent.atomic.AtomicInteger();
    final var fetcher = scriptedFetcher(consumerQueues, new ArrayList<>(), () -> null);
    final var cache = createCache(tempDir, NULL_MINT_CACHE, fetcher, Duration.ofSeconds(30));

    final var loop = new FutureTask<Void>(cache::run, null);
    final var runner = new Thread(loop, "global-config-cache");
    runner.start();
    try {
      awaitTrue("the loop reaches its timed park", () -> runner.getState() == Thread.State.TIMED_WAITING);
      final var writeLock = cache.lock.writeLock();
      writeLock.lock();
      try {
        assertFalse(cache.lock.hasQueuedThread(runner), "the loop must be parked for the delay, not for the lock");
        invalidate.accept(cache);
        assertNull(cache.globalConfig());
        assertTrue(cache.lock.hasQueuedThread(runner), "the invalidation must wake the parked loop");
      } finally {
        writeLock.unlock();
      }
      Workers.joinWithin(runner, "the woken loop must exit");
      assertDoesNotThrow(() -> loop.get(), "run threw");
      assertEquals(1, consumerQueues.get(), "an invalidated cache must not be refreshed");
      assertUnlocked(cache);
    } finally {
      runner.interrupt();
      runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
    }
  }

  @Test
  void aRejectedConfigWakesTheParkedLoop(@TempDir final Path tempDir) throws Exception {
    final byte[] invalid = withFirstAssetDecimalsBumped();

    assertWakesTheParkedLoop(tempDir, cache -> cache.accept(
            accountInfo(cache.globalConfigUpdate().slot() + 1, GlamAccounts.MAIN_NET.configProgram(), invalid)
        )
    );
  }

  private static void assertRejectsNineDecimalUsdc(final GlobalConfigCacheImpl cache) {
    final var usdc = PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");
    final var mismatched = MintContext.createContext(SolanaAccounts.MAIN_NET, usdc, 9, 0);
    assertThrows(IllegalStateException.class, () -> cache.topPriorityForMintChecked(mismatched));
  }

  @Test
  void aDecimalsMismatchWakesTheParkedLoop(@TempDir final Path tempDir) throws Exception {
    assertWakesTheParkedLoop(tempDir, GlobalConfigCacheTests::assertRejectsNineDecimalUsdc);
  }

  /// A condition may wake its waiter for no reason. Nothing public wakes the loop and leaves the
  /// cache valid, so the test invalidates the cache and restores it before the loop can look.
  @Test
  void aWakeUpThatIsNeitherLapseNorForceDoesNotEndTheCycle(@TempDir final Path tempDir) throws Exception {
    final var consumerQueues = new java.util.concurrent.atomic.AtomicInteger();
    final var heartbeat = new RecordingHeartbeat();
    final var fetcher = refreshCountingFetcher(consumerQueues, _ -> {
        }
    );
    final var cache = createCache(tempDir, fetcher, Duration.ofSeconds(30), heartbeat);

    final var loop = new FutureTask<Void>(cache::run, null);
    final var runner = new Thread(loop, "global-config-cache");
    runner.start();
    try {
      awaitTrue("the loop reaches its timed park", () -> runner.getState() == Thread.State.TIMED_WAITING);
      final var writeLock = cache.lock.writeLock();
      writeLock.lock();
      try {
        final var globalConfigUpdate = cache.globalConfigUpdate;
        final var assetMetaMap = cache.assetMetaMap;
        assertRejectsNineDecimalUsdc(cache);
        cache.globalConfigUpdate = globalConfigUpdate;
        cache.assetMetaMap = assetMetaMap;
        assertTrue(cache.lock.hasQueuedThread(runner), "the loop must have been woken");
      } finally {
        writeLock.unlock();
      }
      // a woken thread stays TIMED_WAITING until it gets the lock
      awaitTrue("the loop parks again", () -> !cache.lock.hasQueuedThread(runner)
          && runner.getState() == Thread.State.TIMED_WAITING
      );
      assertEquals(1, consumerQueues.get(), "the wake-up must not queue another fetch");
      assertEquals(0, heartbeat.ticks(), "the wake-up must not count as a cycle");

      runner.interrupt();
      Workers.joinWithin(runner, "the interrupt must end the parked loop");
      assertDoesNotThrow(() -> loop.get(), "run threw");
      assertUnlocked(cache);
    } finally {
      runner.interrupt();
      runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
    }
  }

  /// Every asset that is priced is looked up, from any thread: lookups that agree with the config
  /// must not wait for one another.
  @Test
  void lookupsThatAgreeDoNotExcludeEachOther(@TempDir final Path tempDir) throws Exception {
    final var cache = createCache(tempDir);
    final var sixDecimals = MintContext.createContext(SolanaAccounts.MAIN_NET, USDC, 6, 0);
    final var lookup = new FutureTask<>(() -> cache.topPriorityForMintChecked(sixDecimals));
    final var worker = new Thread(lookup, "global-config-lookup");
    final var readLock = cache.lock.readLock();
    readLock.lock();
    try {
      worker.start();
      awaitTrue("the lookup returned or waits for the lock", () -> lookup.isDone() || cache.lock.hasQueuedThread(worker));
      assertTrue(lookup.isDone(), "another reader must not hold the lookup up");
    } finally {
      readLock.unlock();
      Workers.joinWithin(worker, "the lookup must return once the lock is free");
    }
    assertEquals(USDC, lookup.get().asset());
    assertUnlocked(cache);
  }

  /// `accept` holds the lock while its listeners run: whoever asks for a refresh that is already
  /// pending must not wait for them.
  @Test
  void aRefreshThatIsAlreadyPendingIsAskedForWithoutTheLock(@TempDir final Path tempDir) throws Exception {
    final var cache = createCache(tempDir);
    cache.forceCacheRefresh();
    final var worker = new Thread(cache::forceCacheRefresh, "global-config-refresh");
    final var writeLock = cache.lock.writeLock();
    writeLock.lock();
    try {
      worker.start();
      awaitTrue("the request returned or waits for the lock", () -> !worker.isAlive() || cache.lock.hasQueuedThread(worker));
      assertFalse(cache.lock.hasQueuedThread(worker), "a pending refresh must not be waited for");
    } finally {
      writeLock.unlock();
      Workers.joinWithin(worker, "the request must return once the lock is free");
    }
    assertUnlocked(cache);
  }

  @Test
  void forceCacheRefreshPullsTheNextFetchForward(@TempDir final Path tempDir) throws Exception {
    final var consumerQueues = new java.util.concurrent.atomic.AtomicInteger();
    final var fetcher = scriptedFetcher(consumerQueues, new ArrayList<>(), () -> null);
    final var cache = createCache(tempDir, NULL_MINT_CACHE, fetcher, Duration.ofSeconds(30));

    final var runner = new Thread(cache::run, "global-config-cache");
    runner.start();
    // the runner is stopped unconditionally: PIT runs many mutants in one minion JVM, and a
    // runner a failed assertion leaves parked would outlive this test into later ones
    try {
      awaitTrue("the first fetch is queued on entry", () -> consumerQueues.get() == 1);
      // each cycle clears the force flag before it parks, so a refresh forced ahead of the
      // park is eaten by that reset: force only once the loop sits in its timed wait, the
      // one TIMED_WAITING state it enters. The sleeps below observe; they do not order
      awaitTrue("the loop reaches its timed park", () -> runner.getState() == Thread.State.TIMED_WAITING);
      Thread.sleep(100L);
      assertEquals(1, consumerQueues.get(), "the loop must park for the fetch delay");

      cache.forceCacheRefresh();
      awaitTrue("a forced refresh queues immediately", () -> consumerQueues.get() == 2);
      // after the forced fetch the loop parks again for its full delay
      awaitTrue("the loop parks again after the forced fetch", () -> runner.getState() == Thread.State.TIMED_WAITING);
      Thread.sleep(150L);
      assertEquals(2, consumerQueues.get(), "the loop must park for the fetch delay after a forced fetch");

      // the loop reads the force flag only after its wait, so a flag left set shows here: a
      // stale flag makes this second refresh return without signalling the parked loop
      cache.forceCacheRefresh();
      awaitTrue("a second refresh pulls another fetch", () -> consumerQueues.get() == 3);

      runner.interrupt();
      runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
      assertFalse(runner.isAlive(), "the interrupt must end the parked loop");
      assertUnlocked(cache);
    } finally {
      releaseWriteLock(cache);
      runner.interrupt();
      runner.join(Workers.FIXTURE_DEADLINE_MILLIS);
    }
  }

  @Test
  void aFetcherFailureIsLoggedAndEndsTheLoop(@TempDir final Path tempDir) throws InterruptedException {
    final var throwing = (systems.glam.services.rpc.AccountFetcher) java.lang.reflect.Proxy.newProxyInstance(
        systems.glam.services.rpc.AccountFetcher.class.getClassLoader(),
        new Class<?>[]{systems.glam.services.rpc.AccountFetcher.class},
        (proxy, method, args) -> {
          if (method.getName().equals("priorityQueueBatchable")) {
            return null; // the mints missing at the start
          }
          throw new IllegalStateException("fetcher down");
        }
    );
    final var cache = createCache(tempDir, NULL_MINT_CACHE, throwing, Duration.ofMillis(10));
    // on its own thread: the throwing refresh request is this loop's only exit, so a loop
    // that stops making the request polls on its delay forever, and must fail the bounded
    // join rather than hold the test thread until the watchdog
    final var worker = new Thread(cache::run, "global-config-cache");
    worker.start();
    Workers.joinWithin(worker, "the failed refresh request must end the loop");
    assertLogged("Error queuing global config fetch");
    assertUnlocked(cache);
  }

  @Test
  void awaitNewGlobalConfigTimesOutAndSeesReplacements(@TempDir final Path tempDir) throws Exception {
    final var cache = createCache(tempDir);
    final var current = cache.globalConfigUpdate();

    // on its own thread: nothing else can replace the config here, so only the wait's own
    // budget ends this call. A wait that no longer breaks on a lapsed budget spins on it,
    // and must fail the bounded join rather than hold the test thread until the watchdog;
    // the join's interrupt then throws out of the spin at its next wait
    final var timedOut = new AtomicReference<GlobalConfigUpdate>();
    final var waitedNanos = new java.util.concurrent.atomic.AtomicLong(-1L);
    final var timedWaiter = new Thread(() -> {
      final long start = System.nanoTime();
      try {
        timedOut.set(cache.awaitNewGlobalConfig(current, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(80L)));
        waitedNanos.set(System.nanoTime() - start);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }, "global-config-timed-waiter"
    );
    timedWaiter.start();
    Workers.joinWithin(timedWaiter, "an unchanged config must end the timed wait on its own budget");
    assertSame(current, timedOut.get());
    final long elapsedMillis = waitedNanos.get() / 1_000_000L;
    assertTrue(elapsedMillis >= 60L, () -> "waited only " + elapsedMillis + "ms");
    assertUnlocked(cache);

    final var seen = new AtomicReference<GlobalConfigUpdate>();
    final var waiter = new Thread(() -> {
      try {
        seen.set(cache.awaitNewGlobalConfig(current, java.util.concurrent.TimeUnit.SECONDS.toNanos(30L)));
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }, "global-config-waiter"
    );
    waiter.start();
    // the waiter is stopped unconditionally: a failed assertion must not leave it parked on
    // its 30s budget in the PIT minion that runs the next mutant
    try {
      awaitTrue("the waiter parks on the condition", () -> waiter.getState() == Thread.State.TIMED_WAITING);

      final long newSlot = current.slot() + 3;
      cache.accept(accountInfo(newSlot, GlamAccounts.MAIN_NET.configProgram(), withBaseFeeBumped(1)));
      assertReleasedByThisThread(cache);
      Workers.joinWithin(waiter, "the accepted replacement must wake the waiter");
      assertNotNull(seen.get());
      assertEquals(newSlot, seen.get().slot());
    } finally {
      releaseWriteLock(cache);
      waiter.interrupt();
      waiter.join(Workers.FIXTURE_DEADLINE_MILLIS);
    }
  }

  /// A condition may wake its waiter for no reason. Nothing public signals without a new config,
  /// so the test accepts one and takes it back before the waiter can look.
  @Test
  void aWakeUpWithoutANewConfigKeepsWaiting(@TempDir final Path tempDir) throws Exception {
    final var cache = createCache(tempDir);
    final var configProgram = GlamAccounts.MAIN_NET.configProgram();
    final var current = cache.globalConfigUpdate();

    final var wait = new FutureTask<>(
        () -> cache.awaitNewGlobalConfig(current, java.util.concurrent.TimeUnit.SECONDS.toNanos(30L))
    );
    final var waiter = new Thread(wait, "global-config-waiter");
    waiter.start();
    try {
      awaitTrue("the waiter parks on the condition", () -> waiter.getState() == Thread.State.TIMED_WAITING);
      final var writeLock = cache.lock.writeLock();
      writeLock.lock();
      try {
        cache.accept(accountInfo(current.slot() + 1, configProgram, withBaseFeeBumped(1)));
        cache.globalConfigUpdate = current;
        assertTrue(cache.lock.hasQueuedThread(waiter), "the waiter must have been woken");
      } finally {
        writeLock.unlock();
      }
      // a woken thread stays TIMED_WAITING until it gets the lock
      awaitTrue("the waiter parks again or is done", () -> !cache.lock.hasQueuedThread(waiter)
          && (waiter.getState() == Thread.State.TIMED_WAITING || !waiter.isAlive())
      );

      cache.accept(accountInfo(current.slot() + 2, configProgram, withBaseFeeBumped(2)));
      assertReleasedByThisThread(cache);
      Workers.joinWithin(waiter, "the accepted replacement must wake the waiter");
      final var seen = assertDoesNotThrow(() -> wait.get(), "awaitNewGlobalConfig threw");
      assertEquals(current.slot() + 2, seen.slot());
      assertUnlocked(cache);
    } finally {
      waiter.interrupt();
      waiter.join(Workers.FIXTURE_DEADLINE_MILLIS);
    }
  }

  private static AccountInfo<byte[]> mintAccount(final PublicKey mint, final int decimals) {
    final byte[] data = new byte[82];
    data[44] = (byte) decimals;
    data[45] = 1;
    return new AccountInfo<>(
        mint, new Context(1L, null), false, 0, SolanaAccounts.MAIN_NET.tokenProgram(),
        BigInteger.ZERO, 0, data
    );
  }

  @Test
  void batchedAccountsRouteTheConfigAndMissingMints(@TempDir final Path tempDir) {
    final var stored = new HashMap<PublicKey, MintContext>();
    final var recording = new MintCache() {
      @Override
      public MintContext get(final PublicKey mintPubkey) {
        return stored.get(mintPubkey);
      }

      @Override
      public MintContext setGet(final MintContext mintContext) {
        stored.put(mintContext.mint(), mintContext);
        return mintContext;
      }

      @Override
      public MintContext delete(final PublicKey mintPubkey) {
        return null;
      }

      @Override
      public void close() {
      }
    };
    final var cache = createCache(tempDir, recording);
    final var before = cache.globalConfigUpdate();
    final long newSlot = before.slot() + 5;

    final var usdc = PublicKey.fromBase58Encoded("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v");
    final var msol = PublicKey.fromBase58Encoded("mSoLzYCxHdYgdzU16g5QSh3i5K3z3KZK7ytfqcJm7So");
    final var accounts = new ArrayList<AccountInfo<byte[]>>();
    accounts.add(systems.glam.services.rpc.AccountFetcher.NULL_ACCOUNT_INFO);
    accounts.add(null);
    // an empty-data account is a miss, not a mint
    accounts.add(new AccountInfo<>(msol, new Context(1L, null), false, 0,
        SolanaAccounts.MAIN_NET.tokenProgram(), BigInteger.ZERO, 0, new byte[0]
    ));
    accounts.add(mintAccount(usdc, 6));
    cache.accept(
        accounts,
        Map.of(GLOBAL_CONFIG_KEY, accountInfo(newSlot, GlamAccounts.MAIN_NET.configProgram(), withBaseFeeBumped(1)))
    );
    assertEquals(newSlot, cache.globalConfigUpdate().slot());
    assertTrue(stored.containsKey(usdc), "the fetched mint must be cached");
    assertFalse(stored.containsKey(msol), "an empty account must not be parsed as a mint");
    assertUnlocked(cache);

    // a mint the config does not carry is never cached
    final byte[] strangerBytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    strangerBytes[0] = 77;
    final var stranger = PublicKey.createPubKey(strangerBytes);
    cache.accept(List.of(mintAccount(stranger, 6)), Map.of());
    assertFalse(stored.containsKey(stranger), "an unknown mint must not be cached");

    // a mint already cached is not re-parsed and re-stored
    final var cachedUsdc = stored.get(usdc);
    cache.accept(List.of(mintAccount(usdc, 6)), Map.of());
    assertSame(cachedUsdc, stored.get(usdc), "an already-cached mint must not be replaced");

    // no config account in the map, and a sentinel one: the existing config stands
    final var after = cache.globalConfigUpdate();
    cache.accept(List.of(), Map.of());
    assertSame(after, cache.globalConfigUpdate());
    cache.accept(List.of(), Map.of(GLOBAL_CONFIG_KEY, systems.glam.services.rpc.AccountFetcher.NULL_ACCOUNT_INFO));
    assertSame(after, cache.globalConfigUpdate());

    // a mint that disagrees with the config invalidates the cache loudly
    final var mismatch = assertThrows(IllegalStateException.class, () -> cache.accept(
            List.of(mintAccount(SolanaAccounts.MAIN_NET.wrappedSolTokenMint(), 2)), Map.of()
        )
    );
    assertTrue(mismatch.getMessage().contains("GlobalConfig decimals for Asset does not match Mint"), mismatch::getMessage);
    assertNull(cache.globalConfig());
    assertUnlocked(cache);
  }

  @Test
  void accountsDeliveredWithAConfigThatInvalidatesTheCacheAreIgnored(@TempDir final Path tempDir) {
    final var mintCache = new InMemoryMintCache();
    final var cache = createCache(tempDir, mintCache);
    final var rejected = accountInfo(
        cache.globalConfigUpdate().slot() + 1, GlamAccounts.MAIN_NET.configProgram(), withFirstAssetDecimalsBumped()
    );

    cache.accept(List.of(rejected, mintAccount(USDC, 6)), Map.of(GLOBAL_CONFIG_KEY, rejected));

    assertNull(cache.globalConfig());
    assertNull(mintCache.get(USDC));
    assertUnlocked(cache);
  }

  @Test
  void accountsDeliveredAfterTheCacheWasInvalidatedAreIgnored(@TempDir final Path tempDir) {
    final var mintCache = new InMemoryMintCache();
    final var cache = createCache(tempDir, mintCache);
    assertRejectsNineDecimalUsdc(cache);
    assertNull(cache.globalConfig());

    cache.accept(List.of(mintAccount(USDC, 6)), Map.of());

    assertNull(cache.globalConfig());
    assertNull(mintCache.get(USDC));
    assertUnlocked(cache);
  }

  @Test
  void theInstanceInitCacheRoutesTheFetchResult(@TempDir final Path tempDir) {
    final var consumerQueues = new java.util.concurrent.atomic.AtomicInteger();
    final long newSlot;
    final var cache = createCache(tempDir, NULL_MINT_CACHE);
    newSlot = cache.globalConfigUpdate().slot() + 9;
    final var result = new systems.glam.services.rpc.AccountResult(
        List.of(),
        Map.of(GLOBAL_CONFIG_KEY, accountInfo(newSlot, GlamAccounts.MAIN_NET.configProgram(), withBaseFeeBumped(1)))
    );
    final var fetcher = scriptedFetcher(consumerQueues, new ArrayList<>(), () -> result);
    final var refetching = createCache(tempDir, NULL_MINT_CACHE, fetcher, Duration.ofSeconds(1));
    refetching.initCache().join();
    assertEquals(newSlot, refetching.globalConfigUpdate().slot());
  }

  @Test
  void aNewAssetInTheConfigQueuesItsMintFetch(@TempDir final Path tempDir) throws Exception {
    final var batchQueued = new ArrayList<List<PublicKey>>();
    final var fetcher = scriptedFetcher(new java.util.concurrent.atomic.AtomicInteger(), batchQueued, () -> null);
    final var cache = createCache(tempDir, NULL_MINT_CACHE, fetcher, Duration.ofSeconds(30));
    batchQueued.clear(); // drop anything queued while initializing

    final byte[] newMintBytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    newMintBytes[0] = 41;
    final var newMint = PublicKey.createPubKey(newMintBytes);
    final byte[] newOracleBytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    newOracleBytes[0] = 42;
    final var newOracle = PublicKey.createPubKey(newOracleBytes);

    final var globalConfig = GlobalConfig.read(globalConfigData, 0);
    final var metas = globalConfig.assetMetas();
    final var extended = Arrays.copyOf(metas, metas.length + 1);
    extended[metas.length] = new AssetMeta(
        newMint, 5, newOracle, OracleSource.PythLazer, 30, 0, metas[0].padding()
    );
    final byte[] changed = new GlobalConfig(
        globalConfig._address(), globalConfig.discriminator(),
        globalConfig.admin(), globalConfig.feeAuthority(), globalConfig.referrer(),
        globalConfig.baseFeeBps(), globalConfig.flowFeeBps(),
        extended
    ).write();

    final var before = cache.globalConfigUpdate();
    cache.accept(accountInfo(before.slot() + 1, GlamAccounts.MAIN_NET.configProgram(), changed));
    assertEquals(before.slot() + 1, cache.globalConfigUpdate().slot());
    assertLogged("New GlobalConfig Oracle Entry");

    // only the mint the previous config did not carry is fetched
    assertEquals(1, batchQueued.size());
    assertEquals(List.of(newMint), batchQueued.getFirst());
    assertUnlocked(cache);
  }

  @Test
  void aNewAssetAlreadyInTheMintCacheIsNotRefetched(@TempDir final Path tempDir) {
    final var batchQueued = new ArrayList<List<PublicKey>>();
    final var fetcher = scriptedFetcher(new java.util.concurrent.atomic.AtomicInteger(), batchQueued, () -> null);

    final byte[] newMintBytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    newMintBytes[0] = 51;
    final var newMint = PublicKey.createPubKey(newMintBytes);
    final var knowsNewMint = new MintCache() {
      @Override
      public MintContext get(final PublicKey mintPubkey) {
        return mintPubkey.equals(newMint)
            ? MintContext.createContext(SolanaAccounts.MAIN_NET, newMint, 5, 0)
            : null;
      }

      @Override
      public MintContext setGet(final MintContext mintContext) {
        return mintContext;
      }

      @Override
      public MintContext delete(final PublicKey mintPubkey) {
        return null;
      }

      @Override
      public void close() {
      }
    };
    final var globalConfigFile = FileUtils.resolveCompressedAccountPath(tempDir, GLOBAL_CONFIG_KEY);
    try {
      FileUtils.writeCompressedAccountData(tempDir, GLOBAL_CONFIG_KEY, globalConfigData);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    final var cache = (GlobalConfigCacheImpl) GlobalConfigCache.initCache(
        globalConfigFile, GlamAccounts.MAIN_NET.configProgram(), GLOBAL_CONFIG_KEY,
        SolanaAccounts.MAIN_NET, knowsNewMint, null, fetcher, Duration.ofSeconds(30)
    ).join();
    batchQueued.clear();

    final byte[] newOracleBytes = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    newOracleBytes[0] = 52;
    final var globalConfig = GlobalConfig.read(globalConfigData, 0);
    final var metas = globalConfig.assetMetas();
    final var extended = Arrays.copyOf(metas, metas.length + 1);
    extended[metas.length] = new AssetMeta(
        newMint, 5, PublicKey.createPubKey(newOracleBytes), OracleSource.PythLazer, 30, 0, metas[0].padding()
    );
    final byte[] changed = new GlobalConfig(
        globalConfig._address(), globalConfig.discriminator(),
        globalConfig.admin(), globalConfig.feeAuthority(), globalConfig.referrer(),
        globalConfig.baseFeeBps(), globalConfig.flowFeeBps(),
        extended
    ).write();

    final var before = cache.globalConfigUpdate();
    cache.accept(accountInfo(before.slot() + 1, GlamAccounts.MAIN_NET.configProgram(), changed));
    assertEquals(before.slot() + 1, cache.globalConfigUpdate().slot());
    // the mint cache already carries it: nothing to fetch, not even an empty batch
    assertEquals(List.of(), batchQueued);
    assertUnlocked(cache);
  }

  @Test
  void aFailedConfigPersistIsLoggedNotFatal(@TempDir final Path tempDir) throws IOException {
    // the target path is an occupied directory: the write fails, the cache lives
    final var blocked = tempDir.resolve("config.dat.gz");
    Files.createDirectories(blocked.resolve("occupant"));
    GlobalConfigCacheImpl.persistGlobalConfig(blocked, new byte[]{1, 2, 3});
    assertLogged("Failed to write GlobalConfig to file");
    assertTrue(Files.isDirectory(blocked));
  }

  /// A decimals invalidation nulls `assetMetaMap` and `globalConfigUpdate` under the
  /// write lock. The unchecked queries used to NPE on the nulled map — and because
  /// callers like the Kamino monitor gates run inside listener dispatch that swallows
  /// RuntimeExceptions, the failure mode was silent alert loss. Invalidated must read
  /// as "no config": a miss, never a crash.
  @Test
  void anInvalidatedCacheAnswersQueriesAsAMissNotAnNpe(@TempDir final Path tempDir) {
    // armed only after the cache loads, so the initial config is accepted; then it
    // reports a decimals value one off the configured one for the probed mint
    final var probe = new AtomicReference<AssetMetaContext>();
    final var mismatched = new MintCache() {
      @Override
      public MintContext get(final PublicKey mintPubkey) {
        final var meta = probe.get();
        return meta != null && meta.asset().equals(mintPubkey)
            ? MintContext.createContext(SolanaAccounts.MAIN_NET, mintPubkey, meta.decimals() + 1, 0)
            : null;
      }

      @Override
      public MintContext setGet(final MintContext mintContext) {
        return null;
      }

      @Override
      public MintContext delete(final PublicKey mintPubkey) {
        return null;
      }

      @Override
      public void close() {
      }
    };
    final var cache = createCache(tempDir, mismatched);
    final var meta = cache.globalConfigUpdate().assetMetaContexts()[0];
    probe.set(meta);
    final var mint = meta.asset();
    assertTrue(cache.hasAssetMetaForMint(mint), "the fixture mint must be configured before invalidation");
    // a checked lookup whose decimals agree reads under the same read lock as the mismatch
    // below, through the MintContext overload, which never consults the armed mint cache
    final var agreeing = MintContext.createContext(SolanaAccounts.MAIN_NET, mint, meta.decimals(), 0);
    assertSame(cache.assetMetaMap.get(mint)[0], cache.topPriorityForMintChecked(agreeing));
    // both queries released their read lock: the mismatch path below takes the write lock on
    // this same thread, and a leaked read hold would park it there instead of failing here
    assertUnlocked(cache);

    assertThrows(IllegalStateException.class, () -> cache.topPriorityForMintChecked(mint));
    assertLogged("GlobalConfig decimals for Asset does not match Mint");

    assertFalse(cache.hasAssetMetaForMint(mint));
    assertNull(cache.topPriorityForMint(mint));
    assertFalse(cache.hasAssetMetaForOracle(meta.oracle()));
    // every miss path released its read lock
    assertEquals(0, cache.lock.getReadLockCount());
    assertFalse(cache.lock.isWriteLocked());
  }

  /// The reverse relevance question the Kamino monitor's escalation rule asks:
  /// "is this account a configured pricing oracle anywhere in the GlobalConfig".
  /// Scans every entry — not just each mint's top priority — because several
  /// entries can share a mint and several assets one oracle; and it must never
  /// confuse subjects, so a configured MINT key answers false.
  @Test
  void hasAssetMetaForOracleMatchesAnyEntrysOracleAndNothingElse(@TempDir final Path tempDir) {
    final var cache = createCache(tempDir);
    final var metas = cache.globalConfigUpdate().assetMetaContexts();
    assertTrue(metas.length > 0, "the fixture config must carry entries");
    for (final var meta : metas) {
      assertTrue(cache.hasAssetMetaForOracle(meta.oracle()), meta.toJson());
    }
    // the query runs under the read lock and must release it: a leaked hold would block the
    // next config write forever, which no assertion on the answer alone could see
    assertEquals(0, cache.lock.getReadLockCount());
    // a mint that is nobody's oracle must answer false — subject confusion kill
    final var oracles = Arrays.stream(metas).map(AssetMetaContext::oracle).collect(Collectors.toSet());
    final var mintOnly = Arrays.stream(metas)
        .map(AssetMetaContext::asset)
        .filter(asset -> !oracles.contains(asset))
        .findFirst()
        .orElseThrow(() -> new AssertionError("fixture has no mint that is not also an oracle"));
    assertFalse(cache.hasAssetMetaForOracle(mintOnly));

    final byte[] fresh = new byte[PublicKey.PUBLIC_KEY_LENGTH];
    fresh[0] = (byte) 0xEE;
    fresh[31] = (byte) 0xEE;
    assertFalse(cache.hasAssetMetaForOracle(PublicKey.createPubKey(fresh)));
  }
}
