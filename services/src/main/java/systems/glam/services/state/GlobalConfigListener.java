package systems.glam.services.state;

import software.sava.core.accounts.PublicKey;
import systems.glam.sdk.idl.programs.glam.config.gen.types.OracleSource;
import systems.glam.services.mints.AssetMetaContext;
import systems.glam.services.mints.MintContext;

public interface GlobalConfigListener {

  default void onInvalidDecimals(final PublicKey mint,
                                 final int mintDecimals,
                                 final AssetMetaContext assetMeta,
                                 final GlobalConfigUpdate globalConfigUpdate) {
  }

  default void onAssetMetaRemoved(final long slot,
                                  final AssetMetaContext[] previous,
                                  final AssetMetaContext[] latest) {
  }

  default void onAssetMetaAdded(final long slot,
                                final AssetMetaContext[] previous,
                                final AssetMetaContext[] latest) {
  }

  default void onDecimalsChange(final long slot,
                                final AssetMetaContext previous,
                                final AssetMetaContext latest) {
  }

  default void onInconsistentOracleSource(final long slot,
                                          final AssetMetaContext previous,
                                          final AssetMetaContext latest) {
  }

  default void onOracleConfigurationChange(final long slot,
                                           final AssetMetaContext previous,
                                           final AssetMetaContext latest, final AssetMetaContext[] assetMetaContexts) {
  }

  default void onOracleEntryRotation(final long slot,
                                     final AssetMetaContext previous,
                                     final AssetMetaContext latest, final AssetMetaContext[] assetMetaContexts) {
  }

  default void onUnexpectedOracleChange(final long slot,
                                        final AssetMetaContext previous,
                                        final AssetMetaContext latest, final AssetMetaContext[] assetMetaContexts) {
  }

  default void onInconsistentDecimals(final long slot,
                                      final AssetMetaContext previous,
                                      final AssetMetaContext latest) {
  }

  default void onDecimalsDoNotMatchMint(final long slot,
                                        final MintContext mintContext,
                                        final AssetMetaContext assetMeta) {
  }

  default void onInvalidOracleSource(final long slot,
                                     final AssetMetaContext assetMeta) {
  }

  /// An update names an oracle source that this version does not know, so `assetMeta.oracleSource()`
  /// is null. It is refused before any other method is called for it, and unlike a config that is
  /// rejected it leaves the cache with the config it has. The same update delivered again is
  /// reported again only if a different config came in between.
  default void onUnknownOracleSource(final long slot, final AssetMetaContext assetMeta) {
  }

  default void onInconsistentOracleSourceAcrossConfigs(final long slot,
                                                       final OracleSource previousOracleSource,
                                                       final AssetMetaContext assetMeta) {
  }

  default void onInconsistentOracleSourceWithinConfig(final long slot,
                                                      final AssetMetaContext a,
                                                      final AssetMetaContext b) {
  }

  default void onDuplicateOracleForAsset(final long slot,
                                         final AssetMetaContext a,
                                         final AssetMetaContext b) {
  }

  default void onInconsistentDecimalsWithinConfig(final long slot,
                                                  final AssetMetaContext a,
                                                  final AssetMetaContext b) {
  }
}
