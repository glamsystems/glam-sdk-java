package systems.glam.services.state;

import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.rpc.json.http.response.AccountInfo;
import software.sava.rpc.json.http.ws.SolanaRpcWebsocket;
import systems.glam.sdk.idl.programs.glam.config.gen.types.GlobalConfig;
import systems.glam.sdk.idl.programs.glam.config.gen.types.OracleSource;
import systems.glam.services.LoopHeartbeat;
import systems.glam.services.io.FileUtils;
import systems.glam.services.mints.AssetMetaContext;
import systems.glam.services.mints.MintCache;
import systems.glam.services.mints.MintContext;
import systems.glam.services.rpc.AccountConsumer;
import systems.glam.services.rpc.AccountFetcher;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.zip.GZIPOutputStream;

import static java.lang.System.Logger.Level.*;
import static java.nio.file.Files.newOutputStream;
import static java.nio.file.StandardOpenOption.*;

final class GlobalConfigCacheImpl implements GlobalConfigCache, Consumer<AccountInfo<byte[]>>, AccountConsumer {

  private static final System.Logger logger = System.getLogger(GlobalConfigCache.class.getName());

  private final Path globalConfigFilePath;
  private final PublicKey configProgram;
  private final PublicKey globalConfigKey;
  private final SolanaAccounts solanaAccounts;
  private final MintCache mintCache;
  private final AccountFetcher accountFetcher;
  private final long fetchDelayNanos;
  /// Package-private so tests can assert both views were released; a leaked
  /// lock blocks every other caller and no result assertion can see it.
  final ReentrantReadWriteLock lock;
  private final ReentrantReadWriteLock.ReadLock readLock;
  private final ReentrantReadWriteLock.WriteLock writeLock;
  private final Condition invalidGlobalConfig;
  private final Condition newGlobalConfig;
  private final Set<GlobalConfigListener> listeners;
  private final LoopHeartbeat heartbeat;

  /// The newest slot a valid config was seen at, guarded by the write lock. A config seen again
  /// moves it past the slot of [#globalConfigUpdate], so that a late delivery from in between
  /// cannot bring an older config back.
  private long latestSlot;
  /// The last update refused for an unknown oracle source, guarded by the write lock and null again
  /// once a valid config is seen. Every poll delivers it again, and must not report it again.
  private byte[] refusedData;

  volatile GlobalConfigUpdate globalConfigUpdate;
  volatile Map<PublicKey, AssetMetaContext[]> assetMetaMap;

  GlobalConfigCacheImpl(final Path globalConfigFilePath,
                        final PublicKey configProgram,
                        final PublicKey globalConfigKey,
                        final SolanaAccounts solanaAccounts,
                        final MintCache mintCache,
                        final AccountFetcher accountFetcher,
                        final Duration fetchDelay,
                        final GlobalConfigUpdate globalConfigUpdate,
                        final Map<PublicKey, AssetMetaContext[]> assetMetaMap,
                        final LoopHeartbeat heartbeat) {
    this.globalConfigFilePath = globalConfigFilePath;
    this.configProgram = configProgram;
    this.globalConfigKey = globalConfigKey;
    this.solanaAccounts = solanaAccounts;
    this.mintCache = mintCache;
    this.accountFetcher = accountFetcher;
    this.fetchDelayNanos = fetchDelay.toNanos();
    final var lock = new ReentrantReadWriteLock();
    this.lock = lock;
    this.readLock = lock.readLock();
    this.writeLock = lock.writeLock();
    this.invalidGlobalConfig = writeLock.newCondition();
    this.newGlobalConfig = writeLock.newCondition();
    this.latestSlot = globalConfigUpdate.slot();
    this.globalConfigUpdate = globalConfigUpdate;
    this.assetMetaMap = assetMetaMap;
    this.listeners = ConcurrentHashMap.newKeySet();
    this.heartbeat = heartbeat;
  }

  @Override
  public GlobalConfigUpdate globalConfig() {
    return globalConfigUpdate;
  }

  GlobalConfigUpdate globalConfigUpdate() {
    return globalConfigUpdate;
  }

  @Override
  public AssetMetaContext getByIndex(final int index) {
    readLock.lock();
    try {
      final var globalConfig = globalConfigUpdate;
      return globalConfig.get(index);
    } finally {
      readLock.unlock();
    }
  }

  @Override
  public AssetMetaContext topPriorityForMint(final PublicKey mint) {
    readLock.lock();
    try {
      final var assetMetaMap = this.assetMetaMap;
      if (assetMetaMap == null) {
        // the cache has been invalidated; treat as a miss until a valid config is re-accepted
        return null;
      }
      final var assetMetaEntries = assetMetaMap.get(mint);
      return assetMetaEntries == null ? null : assetMetaEntries[0];
    } finally {
      readLock.unlock();
    }
  }

  @Override
  public boolean hasAssetMetaForMint(final PublicKey mint) {
    readLock.lock();
    try {
      final var assetMetaMap = this.assetMetaMap;
      // null: the cache has been invalidated; a miss, never an NPE — callers gate
      // alerts on this inside listener dispatch that would swallow the throw
      return assetMetaMap != null && assetMetaMap.containsKey(mint);
    } finally {
      readLock.unlock();
    }
  }

  @Override
  public boolean hasAssetMetaForOracle(final PublicKey oracle) {
    readLock.lock();
    try {
      final var globalConfigUpdate = this.globalConfigUpdate;
      // null: invalidated — a miss, never an NPE, for the same reason as hasAssetMetaForMint
      return globalConfigUpdate != null
          && Arrays.stream(globalConfigUpdate.assetMetaContexts()).anyMatch(meta -> meta.oracle().equals(oracle));
    } finally {
      readLock.unlock();
    }
  }

  @Override
  public AssetMetaContext solAssetMeta() {
    return topPriorityForMint(solanaAccounts.wrappedSolTokenMint());
  }

  private AssetMetaContext topPriorityForMintChecked(final PublicKey mint, final int mintDecimals) {
    final AssetMetaContext assetMeta;
    readLock.lock();
    try {
      final var assetMetaMap = this.assetMetaMap;
      if (assetMetaMap == null) {
        // the cache has been invalidated; treat as a miss until a valid config is re-accepted
        return null;
      }
      final var assetMetaEntries = assetMetaMap.get(mint);
      if (assetMetaEntries == null) {
        return null;
      }
      assetMeta = assetMetaEntries[0];
      if (mintDecimals == assetMeta.decimals()) {
        return assetMeta;
      }
    } finally {
      readLock.unlock();
    }

    writeLock.lock();
    try {
      if (this.assetMetaMap == null) {
        return null;
      }
      final var globalConfigUpdate = this.globalConfigUpdate;
      this.globalConfigUpdate = null;
      this.assetMetaMap = null;
      this.invalidGlobalConfig.signalAll();
      final var msg = String.format("""
              {
               "event": "GlobalConfig decimals for Asset does not match Mint",
               "mintDecimals": %d,
               "entry": %s
              """,
          mintDecimals, assetMeta.toJson()
      );
      logger.log(ERROR, msg);
      for (final var listener : listeners) {
        listener.onInvalidDecimals(mint, mintDecimals, assetMeta, globalConfigUpdate);
      }
      throw new IllegalStateException(msg);
    } finally {
      writeLock.unlock();
    }
  }

  @Override
  public AssetMetaContext topPriorityForMintChecked(final PublicKey mint) {
    final var mintContext = mintCache.get(mint);
    if (mintContext == null) {
      return null;
    } else {
      return topPriorityForMintChecked(mint, mintContext.decimals());
    }
  }

  @Override
  public AssetMetaContext topPriorityForMintChecked(final MintContext mintContext) {
    return topPriorityForMintChecked(mintContext.mint(), mintContext.decimals());
  }

  @Override
  public CompletableFuture<Void> initCache() {
    return accountFetcher.priorityQueue(List.of(globalConfigKey))
        .thenAcceptAsync(result -> this.accept(result.accounts(), result.accountMap()));
  }

  private volatile boolean forceRefresh;

  @Override
  public void forceCacheRefresh() {
    if (forceRefresh) {
      return;
    }
    writeLock.lock();
    try {
      forceRefresh = true;
      invalidGlobalConfig.signal();
    } finally {
      writeLock.unlock();
    }
  }

  /// A cycle is one refresh queued to the account fetcher followed by its delay window,
  /// which a forced refresh may cut short. The heartbeat ticks after the wait, so an idle
  /// loop ticks once per `fetchDelay` while one parked on the write lock -- held by an
  /// `accept` whose listener never returns -- or inside the fetcher's queue lock goes
  /// quiet. The invalidation return leaves without a tick: that is an exit, not a cycle.
  @Override
  public void run() {
    try {
      for (long remainingNanos; ; ) {
        accountFetcher.priorityQueue(globalConfigKey, this);
        writeLock.lock();
        try {
          forceRefresh = false;
          for (remainingNanos = fetchDelayNanos; ; ) {
            remainingNanos = invalidGlobalConfig.awaitNanos(remainingNanos);
            if (this.assetMetaMap == null) {
              return;
            } else if (remainingNanos <= 0 || forceRefresh) {
              break;
            }
          }
        } finally {
          writeLock.unlock();
        }
        heartbeat.tick();
      }
    } catch (final InterruptedException e) {
      // exit
    } catch (final Exception e) {
      logger.log(ERROR, "Error queuing global config fetch", e);
    }
  }

  static Map<PublicKey, AssetMetaContext[]> createMapChecked(final long slot,
                                                             final AssetMetaContext[] previousAssetMetaContexts,
                                                             final Map<PublicKey, AssetMetaContext[]> previousMetaMap,
                                                             final AssetMetaContext[] assetMetaContexts,
                                                             final MintCache mintCache,
                                                             final Set<GlobalConfigListener> listeners) {
    if (previousAssetMetaContexts.length > assetMetaContexts.length) {
      final var msg = String.format("""
              {
               "event": "GlobalConfig Oracle Removed",
               "slot": %s,
               "previousLen": %d,
               "newLen": %d,
              }
              """,
          Long.toUnsignedString(slot), previousAssetMetaContexts.length, assetMetaContexts.length
      );
      logger.log(ERROR, msg);
      for (final var listener : listeners) {
        listener.onAssetMetaRemoved(slot, previousAssetMetaContexts, assetMetaContexts);
      }
      // return null; TODO: Currently allowed in production env, return null once updated.
    }

    final var previousOracleSourceMap = HashMap.<PublicKey, OracleSource>newHashMap(previousAssetMetaContexts.length);
    for (final var previous : previousAssetMetaContexts) {
      previousOracleSourceMap.put(previous.oracle(), previous.oracleSource());
    }
    for (int i = 0, to = Math.min(previousAssetMetaContexts.length, assetMetaContexts.length); i < to; ++i) {
      final var previous = previousAssetMetaContexts[i];
      final var current = assetMetaContexts[i];
      if (previous.asset().equals(current.asset()) && previous.oracle().equals(current.oracle())) {
        if (previous.decimals() != current.decimals()) {
          final var msg = String.format("""
                  {
                   "event": "Inconsistent Asset Decimals Across GlobalConfig's",
                   "slot": %s,
                   "index": %d,
                   "previous": %s,
                   "new": %s
                  }
                  """,
              Long.toUnsignedString(slot),
              i,
              previous.toJson(), current.toJson()
          );
          logger.log(ERROR, msg);
          for (final var listener : listeners) {
            listener.onDecimalsChange(slot, previous, current);
          }
          return null;
        } else if (previous.oracleSource() != current.oracleSource()) {
          final var msg = String.format("""
                  {
                   "event": "Inconsistent Asset OracleSource Across GlobalConfig's",
                   "slot": %s,
                   "index": %d,
                   "previous": %s,
                   "new": %s
                  }
                  """,
              Long.toUnsignedString(slot),
              i,
              previous.toJson(), current.toJson()
          );
          logger.log(ERROR, msg);
          for (final var listener : listeners) {
            listener.onInconsistentOracleSource(slot, previous, current);
          }
          return null;
        }
        // Consistent OracleSource types are checked below.
        if (previous.priority() != current.priority() || previous.maxAgeSeconds() != current.maxAgeSeconds()) {
          logger.log(INFO, String.format("""
                      {
                       "event": "Oracle Configuration Change",
                       "slot": %s,
                       "index": %d,
                       "previous": %s,
                       "new": %s
                      """,
                  Long.toUnsignedString(slot), i,
                  previous.toJson(), current.toJson()
              )
          );
          for (final var listener : listeners) {
            listener.onOracleConfigurationChange(slot, previous, current, assetMetaContexts);
          }
        }
      } else if (previous.priority() < 0) {
        final var msg = String.format("""
                {
                 "event": "GlobalConfig Oracle Entry Rotation",
                 "slot": %s,
                 "index": %d,
                 "previous": %s,
                 "new": %s
                }""",
            Long.toUnsignedString(slot), i, previous.toJson(), current.toJson()
        );
        logger.log(INFO, msg);
        for (final var listener : listeners) {
          listener.onOracleEntryRotation(slot, previous, current, assetMetaContexts);
        }
      } else {
        final var msg = String.format("""
                {
                 "event": "Unexpected GlobalConfig Oracle Change",
                 "slot": %s,
                 "index": %d,
                 "previous": %s,
                 "new": %s
                }
                """,
            Long.toUnsignedString(slot), i,
            previous.toJson(), current.toJson()
        );
        logger.log(ERROR, msg);
        for (final var listener : listeners) {
          listener.onUnexpectedOracleChange(slot, previous, current, assetMetaContexts);
        }
        // return null; TODO: Currently allowed in production env, return null once updated.
      }
    }

    if (assetMetaContexts.length > previousAssetMetaContexts.length) {
      for (int i = previousAssetMetaContexts.length; i < assetMetaContexts.length; ++i) {
        logger.log(INFO, String.format("""
                    {
                     "event": "New GlobalConfig Oracle Entry",
                     "slot": %s,
                     "index": %d,
                     "entry": %s
                    }
                    """,
                Long.toUnsignedString(slot), i, assetMetaContexts[i].toJson()
            )
        );
      }
      for (final var listener : listeners) {
        listener.onAssetMetaAdded(slot, previousAssetMetaContexts, assetMetaContexts);
      }
    }

    final var assetMetaMap = createMapChecked(slot, assetMetaContexts, previousOracleSourceMap, mintCache, listeners);
    if (assetMetaMap == null) {
      return null;
    }

    for (final var entry : assetMetaMap.entrySet()) {
      final var mint = entry.getKey();
      final var assetMetas = entry.getValue();
      final var previousMetas = previousMetaMap.get(mint);
      if (previousMetas != null) {
        final int expectedDecimals = assetMetas[0].decimals();
        final int previousDecimals = previousMetas[0].decimals();
        if (expectedDecimals != previousDecimals) {
          final var msg = String.format("""
                  {
                   "event": "Inconsistent Asset Decimals Across GlobalConfig's",
                   "slot": %s,
                   "previous": %s,
                   "new": %s
                  }
                  """,
              Long.toUnsignedString(slot),
              previousMetas[0].toJson(), assetMetas[0].toJson()
          );
          logger.log(ERROR, msg);
          for (final var listener : listeners) {
            listener.onInconsistentDecimals(slot, previousMetas[0], assetMetas[0]);
          }
          return null;
        }
      }
    }
    return assetMetaMap;
  }

  private static boolean validOracleSource(final AssetMetaContext assetMeta) {
    return switch (assetMeta.oracleSource()) {
      case NotSet, BaseAsset, QuoteAsset, Prelaunch, Pyth, Pyth1K, Pyth1M, PythStableCoin, Switchboard -> false;
      case ChainlinkRWA, ChainlinkX,
           KaminoReserve,
           LstPoolState,
           MarinadeState,
           PythPull, Pyth1KPull, Pyth1MPull, PythStableCoinPull, SwitchboardOnDemand, PythLazer, PythLazer1K,
           PythLazer1M, PythLazerStableCoin -> true;
    };
  }

  /// The first entry with a source that this version does not know.
  private static AssetMetaContext unknownOracleSource(final AssetMetaContext[] assetMetaContexts) {
    for (final var assetMeta : assetMetaContexts) {
      if (assetMeta.oracleSource() == null) {
        return assetMeta;
      }
    }
    return null;
  }

  private static void logUnknownOracleSource(final long slot, final AssetMetaContext assetMeta) {
    logger.log(ERROR, String.format("""
                {
                 "event": "GlobalConfig Unknown Oracle Source",
                 "slot": %s,
                 "entry": %s
                }
                """,
            Long.toUnsignedString(slot), assetMeta.toJson()
        )
    );
  }

  static Map<PublicKey, AssetMetaContext[]> createMapChecked(final long slot,
                                                             final AssetMetaContext[] assetMetaContexts,
                                                             final MintCache mintCache) {
    final var unknownSource = unknownOracleSource(assetMetaContexts);
    if (unknownSource != null) {
      logUnknownOracleSource(slot, unknownSource);
      return null;
    }
    return createMapChecked(slot, assetMetaContexts, Map.of(), mintCache, Set.of());
  }

  static Map<PublicKey, AssetMetaContext[]> createMapChecked(final long slot,
                                                             final AssetMetaContext[] assetMetaContexts,
                                                             final Map<PublicKey, OracleSource> previousOracleSourceMap,
                                                             final MintCache mintCache,
                                                             final Set<GlobalConfigListener> listeners) {
    final var distinctOracleSource = HashMap.<PublicKey, AssetMetaContext>newHashMap(assetMetaContexts.length);
    final var assetMetaMap = HashMap.<PublicKey, AssetMetaContext[]>newHashMap(assetMetaContexts.length);
    for (int i = 0; i < assetMetaContexts.length; ++i) {
      final var assetMeta = assetMetaContexts[i];
      final var mintContext = mintCache.get(assetMeta.asset());
      if (mintContext != null && mintContext.decimals() != assetMeta.decimals()) {
        final var msg = String.format("""
                {
                 "event": "GlobalConfig Asset Decimals Does Not Match Mint",
                 "slot": %s,
                 "mintDecimals": %d,
                 "index": %d,
                 "entry": %s
                """,
            Long.toUnsignedString(slot), mintContext.decimals(), i, assetMeta.toJson()
        );
        logger.log(ERROR, msg);
        for (final var listener : listeners) {
          listener.onDecimalsDoNotMatchMint(slot, mintContext, assetMeta);
        }
        return null;
      }

      if (!validOracleSource(assetMeta)) {
        final var msg = String.format("""
                {
                 "event": "GlobalConfig Invalid OracleSource",
                 "slot": %s,
                 "index": %d,
                 "entry": %s
                """,
            Long.toUnsignedString(slot), i, assetMeta.toJson()
        );
        logger.log(ERROR, msg);
        for (final var listener : listeners) {
          listener.onInvalidOracleSource(slot, assetMeta);
        }
        return null;
      }
      final var mint = assetMeta.asset();
      final var oracle = assetMeta.oracle();
      final var oracleSource = assetMeta.oracleSource();

      final var previousOracleSource = previousOracleSourceMap.get(oracle);
      if (previousOracleSource != null && !previousOracleSource.equals(oracleSource)) {
        final var msg = String.format("""
                {
                 "event": "Inconsistent OracleSource Across Configs",
                 "slot": %s,
                 "previousSource": "%s",
                 "index": %d,
                 "b": %s
                }
                """,
            Long.toUnsignedString(slot),
            previousOracleSource,
            i, assetMeta.toJson()
        );
        logger.log(ERROR, msg);
        for (final var listener : listeners) {
          listener.onInconsistentOracleSourceAcrossConfigs(slot, previousOracleSource, assetMeta);
        }
        return null;
      }

      final var otherMeta = distinctOracleSource.put(oracle, assetMeta);
      if (otherMeta != null && !otherMeta.oracleSource().equals(oracleSource)) {
        final var msg = String.format("""
                {
                 "event": "Inconsistent OracleSource Within GlobalConfig",
                 "slot": %s,
                 "a": %s,
                 "b": %s
                }
                """,
            Long.toUnsignedString(slot),
            otherMeta.toJson(), assetMeta.toJson()
        );
        logger.log(ERROR, msg);
        for (final var listener : listeners) {
          listener.onInconsistentOracleSourceWithinConfig(slot, otherMeta, assetMeta);
        }
        return null;
      }

      final var entries = assetMetaMap.get(mint);
      if (entries == null) {
        assetMetaMap.put(mint, new AssetMetaContext[]{assetMeta});
      } else {
        for (final var entry : entries) {
          if (entry.oracle().equals(oracle)) {
            final var msg = String.format("""
                    {
                     "event": "Duplicate Oracle For Asset",
                     "slot": %s,
                     "a": %s,
                     "b": %s
                    }""",
                Long.toUnsignedString(slot),
                entry.toJson(), assetMeta.toJson()
            );
            logger.log(ERROR, msg);
            for (final var listener : listeners) {
              listener.onDuplicateOracleForAsset(slot, entry, assetMeta);
            }
            return null;
          }
        }

        final int len = entries.length;
        final var newEntries = Arrays.copyOf(entries, len + 1);
        newEntries[len] = assetMeta;
        assetMetaMap.put(mint, newEntries);
      }
    }

    for (final var assetMetas : assetMetaMap.values()) {
      Arrays.sort(assetMetas);
      final var refMeta = assetMetas[0];
      final int expectedDecimals = refMeta.decimals();
      for (int i = 1; i < assetMetas.length; ++i) {
        final var assetMeta = assetMetas[i];
        if (assetMeta.decimals() != expectedDecimals) {
          final var msg = String.format("""
                  {
                   "event": "Inconsistent Asset Decimals Within Config",
                   "slot": %s,
                   "a": %s,
                   "b": %s
                  }
                  """,
              Long.toUnsignedString(slot),
              refMeta.toJson(), assetMeta.toJson()
          );
          logger.log(ERROR, msg);
          for (final var listener : listeners) {
            listener.onInconsistentDecimalsWithinConfig(slot, refMeta, assetMeta);
          }
          return null;
        }
      }
    }

    return assetMetaMap;
  }

  static boolean checkAccount(final PublicKey expectedOwner, final PublicKey owner,
                              final long slot, final PublicKey account, final byte[] data) {
    if (GlobalConfig.DISCRIMINATOR.equals(data, 0) && owner.equals(expectedOwner)) {
      return true;
    } else {
      final var msg = String.format("""
              {
               "event": "Unexpected GlobalConfig Account",
               "slot": %s,
               "program": "%s",
               "account": "%s",
               "data": "%s"
              }""",
          Long.toUnsignedString(slot),
          owner.toBase58(),
          account.toBase58(),
          Base64.getEncoder().encodeToString(data)
      );
      logger.log(WARNING, msg);
      return false;
    }
  }

  @Override
  public void subscribe(final SolanaRpcWebsocket websocket) {
    websocket.accountSubscribe(globalConfigKey, this);
  }

  @Override
  public void subscribe(final GlobalConfigListener listener) {
    listeners.add(listener);
  }

  @Override
  public void unsubscribe(final GlobalConfigListener listener) {
    listeners.remove(listener);
  }

  @Override
  public void accept(final List<AccountInfo<byte[]>> accounts, final Map<PublicKey, AccountInfo<byte[]>> accountMap) {
    final var globalConfigAccountInfo = accountMap.get(globalConfigKey);
    if (!AccountFetcher.isNull(globalConfigAccountInfo)) {
      accept(globalConfigAccountInfo);
    }
    final var assetMap = this.assetMetaMap;
    if (assetMap == null) {
      return;
    }
    for (final var accountInfo : accounts) {
      if (AccountFetcher.isNull(accountInfo)) {
        continue;
      }
      final var key = accountInfo.pubKey();
      if (assetMap.containsKey(key)) {
        final var mintContext = mintCache.get(key);
        topPriorityForMintChecked(mintContext == null
            ? mintCache.setGet(MintContext.createContext(solanaAccounts, accountInfo))
            : mintContext
        );
      }
    }
  }

  @Override
  public void mutableKeysExceededMaxSize() {

  }

  @Override
  public void accept(final AccountInfo<byte[]> accountInfo) {
    final long slot = accountInfo.context().slot();
    final byte[] data = accountInfo.data();
    writeLock.lock();
    try {
      final var previousConfigUpdate = this.globalConfigUpdate;
      if (previousConfigUpdate == null || Long.compareUnsigned(slot, latestSlot) <= 0) {
        return;
      }
      if (checkAccount(configProgram, accountInfo.owner(), slot, accountInfo.pubKey(), data)) {
        if (Arrays.equals(data, previousConfigUpdate.data())) {
          latestSlot = slot;
          refusedData = null;
          return;
        } else if (Arrays.equals(data, refusedData)) {
          return;
        }

        final var globalConfig = GlobalConfig.read(accountInfo);
        final var assetMetaContexts = AssetMetaContext.mapAssetMetas(globalConfig);

        final var unknownSource = unknownOracleSource(assetMetaContexts);
        if (unknownSource != null) {
          // latestSlot stays: a config from before this slot is still newer than the current one
          this.refusedData = data;
          logUnknownOracleSource(slot, unknownSource);
          for (final var listener : listeners) {
            try {
              listener.onUnknownOracleSource(slot, unknownSource);
            } catch (final RuntimeException ex) {
              // not repeated for the next delivery, so the others must still hear of it
              logger.log(ERROR, "GlobalConfig listener failed handling an unknown oracle source.", ex);
            }
          }
          return;
        }

        final var previousAssetMetaMap = this.assetMetaMap;
        // taken before the check, as at the start
        final var missingMints = Arrays.stream(assetMetaContexts)
            .map(AssetMetaContext::asset)
            .distinct()
            .filter(mint -> !previousAssetMetaMap.containsKey(mint) && mintCache.get(mint) == null)
            .toList();
        final var assetMetaMap = createMapChecked(
            slot,
            previousConfigUpdate.assetMetaContexts(), previousAssetMetaMap,
            assetMetaContexts,
            this.mintCache,
            this.listeners
        );
        if (assetMetaMap == null) {
          this.globalConfigUpdate = null;
          this.assetMetaMap = null;
          this.invalidGlobalConfig.signalAll();
        } else {
          this.latestSlot = slot;
          this.refusedData = null;
          this.assetMetaMap = assetMetaMap;
          this.globalConfigUpdate = new GlobalConfigUpdate(slot, assetMetaContexts, data);
          persistGlobalConfig(globalConfigFilePath, data);

          if (!missingMints.isEmpty()) {
            this.accountFetcher.priorityQueueBatchable(missingMints, this);
          }

          this.newGlobalConfig.signalAll();
        }
      }
    } finally {
      writeLock.unlock();
    }
  }

  @Override
  public GlobalConfigUpdate awaitNewGlobalConfig(final GlobalConfigUpdate globalConfigUpdate,
                                                 final long awaitNanos) throws InterruptedException {
    writeLock.lock();
    try {
      for (long remainingNanos = awaitNanos; globalConfigUpdate == this.globalConfigUpdate; ) {
        remainingNanos = newGlobalConfig.awaitNanos(remainingNanos);
        if (remainingNanos <= 0) {
          break;
        }
      }
      return this.globalConfigUpdate;
    } finally {
      writeLock.unlock();
    }
  }

  static GlobalConfigUpdate readGlobalConfigFile(final Path filePath, final PublicKey globalConfigKey) {
    try {
      final byte[] data = FileUtils.readAccountData(filePath).data();
      final var globalConfig = GlobalConfig.readChecked(globalConfigKey, data);
      if (globalConfig == null) {
        logIgnoredFile(filePath, "it holds no data", null);
        return null;
      }
      return new GlobalConfigUpdate(0, AssetMetaContext.mapAssetMetas(globalConfig), data);
    } catch (final RuntimeException e) {
      logIgnoredFile(filePath, "it does not hold a config", e);
      return null;
    }
  }

  static void logIgnoredFile(final Path filePath, final String reason, final RuntimeException cause) {
    logger.log(WARNING, String.format("Fetching the GlobalConfig, ignoring %s: %s", filePath, reason), cause);
  }

  static void persistGlobalConfig(final Path filePath, final byte[] data) {
    try (final var out = new GZIPOutputStream(newOutputStream(filePath, CREATE, TRUNCATE_EXISTING, WRITE))) {
      out.write(data);
    } catch (final IOException e) {
      logger.log(WARNING, "Failed to write GlobalConfig to file", e);
    }
  }
}
