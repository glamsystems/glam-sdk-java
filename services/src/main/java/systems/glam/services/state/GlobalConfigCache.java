package systems.glam.services.state;

import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.rpc.json.http.ws.SolanaRpcWebsocket;
import software.sava.services.solana.remote.call.RpcCaller;
import systems.glam.sdk.idl.programs.glam.config.gen.types.GlobalConfig;
import systems.glam.services.LoopHeartbeat;
import systems.glam.services.io.FileUtils;
import systems.glam.services.mints.AssetMetaContext;
import systems.glam.services.mints.MintCache;
import systems.glam.services.mints.MintContext;
import systems.glam.services.rpc.AccountFetcher;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static systems.glam.services.state.GlobalConfigCacheImpl.*;

public interface GlobalConfigCache extends Runnable {

  static CompletableFuture<GlobalConfigCache> initCache(final Path globalConfigFilePath,
                                                        final PublicKey configProgram,
                                                        final PublicKey globalConfigKey,
                                                        final SolanaAccounts solanaAccounts,
                                                        final MintCache mintCache,
                                                        final RpcCaller rpcCaller,
                                                        final AccountFetcher accountFetcher,
                                                        final Duration fetchDelay) {
    return initCache(
        globalConfigFilePath,
        configProgram, globalConfigKey,
        solanaAccounts,
        mintCache,
        rpcCaller,
        accountFetcher,
        fetchDelay,
        LoopHeartbeat.NONE
    );
  }

  /// `heartbeat` ticks once per cycle of [#run]: a refresh queued to the account fetcher and
  /// its `fetchDelay` waited out (or cut short by [#forceCacheRefresh]) -- once per delay
  /// while idle, never while the loop is parked on the write lock behind a listener that
  /// does not return. The invalidation exit does not tick; it is an exit.
  static CompletableFuture<GlobalConfigCache> initCache(final Path globalConfigFilePath,
                                                        final PublicKey configProgram,
                                                        final PublicKey globalConfigKey,
                                                        final SolanaAccounts solanaAccounts,
                                                        final MintCache mintCache,
                                                        final RpcCaller rpcCaller,
                                                        final AccountFetcher accountFetcher,
                                                        final Duration fetchDelay,
                                                        final LoopHeartbeat heartbeat) {
    if (Files.exists(globalConfigFilePath)) {
      final byte[] data = FileUtils.readAccountData(globalConfigFilePath).data();
      if (data.length > 0) {
        final var globalConfig = GlobalConfig.read(globalConfigKey, data);
        final var assetMetaContexts = AssetMetaContext.mapAssetMetas(globalConfig);
        final var assetMetaMap = createMap(assetMetaContexts);
        final var globalConfigUpdate = new GlobalConfigUpdate(0, assetMetaContexts, data);
        final var cache = new GlobalConfigCacheImpl(
            globalConfigFilePath,
            configProgram, globalConfigKey,
            solanaAccounts,
            mintCache,
            accountFetcher,
            fetchDelay,
            globalConfigUpdate, assetMetaMap,
            heartbeat
        );
        queueMissingMints(assetMetaContexts, mintCache, accountFetcher, cache);
        return CompletableFuture.completedFuture(cache);
      }
    } else {
      try {
        Files.createDirectories(globalConfigFilePath.getParent());
      } catch (final IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    return rpcCaller.courteousCall(
        rpcClient -> rpcClient.getAccountInfo(globalConfigKey),
        "rpcClient::getGlobalConfigAccount"
    ).thenApply(accountInfo -> {
      final long slot = accountInfo.context().slot();
      final byte[] data = accountInfo.data();
      if (checkAccount(configProgram, accountInfo.owner(), slot, accountInfo.pubKey(), data)) {
        final var globalConfig = GlobalConfig.read(accountInfo.pubKey(), data);
        final var assetMetaContexts = AssetMetaContext.mapAssetMetas(globalConfig);
        final var assetMetaMap = createMapChecked(slot, assetMetaContexts, mintCache);
        final var globalConfigUpdate = new GlobalConfigUpdate(
            slot, assetMetaContexts, data
        );
        persistGlobalConfig(globalConfigFilePath, data);
        final var cache = new GlobalConfigCacheImpl(
            globalConfigFilePath,
            configProgram, globalConfigKey,
            solanaAccounts,
            mintCache,
            accountFetcher,
            fetchDelay,
            globalConfigUpdate, assetMetaMap,
            heartbeat
        );
        queueMissingMints(assetMetaContexts, mintCache, accountFetcher, cache);
        return cache;
      } else {
        throw new IllegalStateException("Unexpected GlobalConfig Account.");
      }
    });
  }

  private static void queueMissingMints(final AssetMetaContext[] assetMetaContexts,
                                        final MintCache mintCache,
                                        final AccountFetcher accountFetcher,
                                        final GlobalConfigCacheImpl cache) {
    final var mintsNeeded = Arrays.stream(assetMetaContexts)
        .map(AssetMetaContext::asset)
        .filter(mint -> mintCache.get(mint) == null)
        .toList();
    if (!mintsNeeded.isEmpty()) {
      accountFetcher.priorityQueueBatchable(mintsNeeded, cache);
    }
  }

  private static Map<PublicKey, AssetMetaContext[]> createMap(final AssetMetaContext[] assetMetaContexts) {
    final var assetMetaMap = HashMap.<PublicKey, AssetMetaContext[]>newHashMap(assetMetaContexts.length);
    for (final var assetMetaContext : assetMetaContexts) {
      final var mint = assetMetaContext.asset();
      final var entries = assetMetaMap.get(mint);
      if (entries == null) {
        assetMetaMap.put(mint, new AssetMetaContext[]{assetMetaContext});
      } else {
        final int len = entries.length;
        final var newEntries = Arrays.copyOf(entries, len + 1);
        newEntries[len] = assetMetaContext;
        assetMetaMap.put(mint, newEntries);
      }
    }
    for (final var assetMetas : assetMetaMap.values()) {
      if (assetMetas.length > 1) {
        Arrays.sort(assetMetas);
      }
    }
    return assetMetaMap;
  }

  GlobalConfigUpdate globalConfig();

  GlobalConfigUpdate awaitNewGlobalConfig(final GlobalConfigUpdate globalConfigUpdate,
                                          final long awaitNanos) throws InterruptedException;

  AssetMetaContext getByIndex(final int index);

  AssetMetaContext topPriorityForMint(final PublicKey mint);

  boolean hasAssetMetaForMint(final PublicKey mint);

  /// True when `oracle` is any entry's configured pricing oracle — the reverse of
  /// [#hasAssetMetaForMint]. For a `KaminoReserve`-source entry the oracle is the
  /// reserve account itself, so this answers "would swapping this account's price
  /// source silently substitute the oracle GLAM prices through" — a hazard the
  /// cadence-health monitor cannot see, since it only detects prices *stopping*.
  boolean hasAssetMetaForOracle(final PublicKey oracle);

  AssetMetaContext solAssetMeta();

  AssetMetaContext topPriorityForMintChecked(final PublicKey mint);

  AssetMetaContext topPriorityForMintChecked(final MintContext mintContext);

  CompletableFuture<Void> initCache();

  void forceCacheRefresh();

  void subscribe(final SolanaRpcWebsocket websocket);

  void subscribe(final GlobalConfigListener listener);

  void unsubscribe(final GlobalConfigListener listener);
}
