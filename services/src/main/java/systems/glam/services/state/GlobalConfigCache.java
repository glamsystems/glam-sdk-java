package systems.glam.services.state;

import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.SolanaAccounts;
import software.sava.rpc.json.http.ws.SolanaRpcWebsocket;
import software.sava.services.solana.remote.call.RpcCaller;
import systems.glam.sdk.idl.programs.glam.config.gen.types.GlobalConfig;
import systems.glam.services.LoopHeartbeat;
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
import java.util.List;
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
  ///
  /// A valid config in `globalConfigFilePath` is served without an RPC call; any other file is
  /// ignored and the config fetched. The future fails with an `IllegalStateException` when the
  /// fetched config is rejected. A mint that `mintCache` does not hold is no reason to reject a
  /// config: its decimals are checked when its account arrives.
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
      final var globalConfigUpdate = readGlobalConfigFile(globalConfigFilePath, globalConfigKey);
      if (globalConfigUpdate != null) {
        final var assetMetaContexts = globalConfigUpdate.assetMetaContexts();
        final var missingMints = missingMints(assetMetaContexts, mintCache);
        final var assetMetaMap = createMapChecked(globalConfigUpdate.slot(), assetMetaContexts, mintCache);
        if (assetMetaMap != null) {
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
          queueMissingMints(missingMints, accountFetcher, cache);
          return CompletableFuture.completedFuture(cache);
        }
        logIgnoredFile(globalConfigFilePath, "it was rejected", null);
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
        final var missingMints = missingMints(assetMetaContexts, mintCache);
        final var assetMetaMap = createMapChecked(slot, assetMetaContexts, mintCache);
        if (assetMetaMap == null) {
          throw new IllegalStateException("Rejected the GlobalConfig fetched at slot " + Long.toUnsignedString(slot) + '.');
        }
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
        queueMissingMints(missingMints, accountFetcher, cache);
        return cache;
      } else {
        throw new IllegalStateException("Unexpected GlobalConfig Account.");
      }
    });
  }

  /// Taken before the config is checked: a mint that another consumer stores after that check was
  /// not part of it, and must still be fetched to be compared with the config.
  private static List<PublicKey> missingMints(final AssetMetaContext[] assetMetaContexts, final MintCache mintCache) {
    return Arrays.stream(assetMetaContexts)
        .map(AssetMetaContext::asset)
        .filter(mint -> mintCache.get(mint) == null)
        .toList();
  }

  private static void queueMissingMints(final List<PublicKey> missingMints,
                                        final AccountFetcher accountFetcher,
                                        final GlobalConfigCacheImpl cache) {
    if (!missingMints.isEmpty()) {
      accountFetcher.priorityQueueBatchable(missingMints, cache);
    }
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
