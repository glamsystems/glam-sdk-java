package systems.glam.sdk;

import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.meta.AccountMeta;
import software.sava.core.tx.Instruction;
import software.sava.idl.clients.spl.SPLClient;
import software.sava.rpc.json.http.response.AccountInfo;
import systems.glam.sdk.idl.programs.glam.staging.bridge.gen.ExtBridgePDAs;
import systems.glam.sdk.idl.programs.glam.staging.bridge.gen.ExtBridgeProgram;
import systems.glam.sdk.idl.programs.glam.staging.jupiter.gen.ExtJupiterProgram;
import systems.glam.sdk.idl.programs.glam.staging.loopscale.gen.ExtLoopscaleProgram;
import systems.glam.sdk.idl.programs.glam.staging.marginfi.gen.ExtMarginfiProgram;
import systems.glam.sdk.idl.programs.glam.staging.mint.gen.GlamMintPDAs;
import systems.glam.sdk.idl.programs.glam.staging.mint.gen.GlamMintProgram;
import systems.glam.sdk.idl.programs.glam.staging.nt.gen.ExtNeutralProgram;
import systems.glam.sdk.idl.programs.glam.staging.orca.gen.ExtOrcaProgram;
import systems.glam.sdk.idl.programs.glam.staging.phoenix.gen.ExtPhoenixProgram;
import systems.glam.sdk.idl.programs.glam.staging.protocol.gen.types.IntegrationAcl;
import systems.glam.sdk.idl.programs.glam.staging.protocol.gen.types.StateAccount;
import systems.glam.sdk.idl.programs.glam.staging.registered_positions.gen.ExtRpiPDAs;
import systems.glam.sdk.idl.programs.glam.staging.registered_positions.gen.ExtRpiProgram;
import systems.glam.sdk.idl.programs.glam.staging.spl.gen.ExtSplProgram;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.stream.Collectors;

import static systems.glam.sdk.BaseStateAccountClient.addPermissions;
import static systems.glam.sdk.BaseStateAccountClient.entryPermissions;

final class GlamStagingAccountClientImpl extends GlamAccountClientImpl implements GlamStagingAccountClient {

  GlamStagingAccountClientImpl(final SPLClient splClient, final GlamVaultAccounts glamVaultAccounts) {
    super(splClient, glamVaultAccounts);
  }

  @Override
  public GlamEnv glamEnv() {
    return GlamEnv.STAGING;
  }

  @Override
  public StateAccountClient createStateAccountClient(final AccountInfo<byte[]> accountInfo) {
    if (accountInfo == null) {
      return null;
    }
    final var stateAccount = StateAccount.read(accountInfo);
    final var escrowAccount = GlamMintPDAs.glamEscrowPDA(glamAccounts.mintProgram(), stateAccount.mint());

    final var integrationAclMap = Arrays.stream(stateAccount.integrationAcls())
        .collect(Collectors.toUnmodifiableMap(
            IntegrationAcl::integrationProgram,
            Function.identity(),
            // the programs accept a protocol that any entry enables
            (a, b) -> new IntegrationAcl(a.integrationProgram(), a.protocolsBitmask() | b.protocolsBitmask(), a.protocolPolicies())
        ));

    final var delegateAcls = stateAccount.delegateAcls();
    final var delegatePermissions = HashMap.<PublicKey, Map<PublicKey, Map<Protocol, ProtocolPermissions>>>newHashMap(delegateAcls.length);
    final var lastingPermissions = HashMap.<PublicKey, Map<PublicKey, Map<Protocol, ProtocolPermissions>>>newHashMap(delegateAcls.length);
    for (final var delegateAcl : delegateAcls) {
      final var permissionsMap = entryPermissions(
          delegatePermissions, lastingPermissions, delegateAcl.pubkey(), delegateAcl.expiresAt()
      );
      for (final var permission : delegateAcl.integrationPermissions()) {
        final var integrationProgram = permission.integrationProgram();
        for (final var protocolPermission : permission.protocolPermissions()) {
          final int protocolBitFlag = protocolPermission.protocolBitflag();
          final long permissionMask = protocolPermission.permissionsBitmask();
          final var adaptedPermissions = adaptPermissions(integrationProgram, protocolBitFlag, permissionMask);
          if (adaptedPermissions != null) {
            addPermissions(permissionsMap, integrationProgram, adaptedPermissions);
          }
        }
      }
    }

    return new StagingStateAccountClientImpl(
        stateAccount,
        this,
        escrowAccount,
        integrationAclMap,
        delegatePermissions
    );
  }

  @Override
  public Instruction transferTokenChecked(final AccountMeta invokedTokenProgram,
                                          final PublicKey fromTokenAccount,
                                          final PublicKey toTokenAccount,
                                          final long scaledAmount,
                                          final int decimals,
                                          final PublicKey tokenMint) {
    return ExtSplProgram.tokenTransferChecked(
        glamAccounts.invokedSplIntegrationProgram(),
        solanaAccounts,
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        feePayer.publicKey(),
        glamAccounts.readSplIntegrationAuthority().publicKey(),
        invokedTokenProgram.publicKey(),
        invokedProtocolProgram.publicKey(),
        fromTokenAccount,
        tokenMint,
        toTokenAccount,
        scaledAmount,
        decimals
    );
  }

  @Override
  public Instruction closeTokenAccount(final AccountMeta invokedTokenProgram, final PublicKey tokenAccount) {
    return ExtSplProgram.tokenCloseAccount(
        glamAccounts.invokedSplIntegrationProgram(),
        solanaAccounts,
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        feePayer.publicKey(),
        glamAccounts.readSplIntegrationAuthority().publicKey(),
        invokedTokenProgram.publicKey(),
        invokedProtocolProgram.publicKey(),
        tokenAccount
    );
  }

  @Override
  public Instruction validateAum(final boolean cpiEmitEvents) {
    final var invoked = glamAccounts.invokedMintIntegrationProgram();
    final var mintProgram = invoked.publicKey();
    return GlamMintProgram.validateAum(
        invoked,
        glamVaultAccounts.glamStateKey(),
        feePayer.publicKey(),
        cpiEmitEvents ? glamAccounts.mintEventAuthority() : mintProgram,
        mintProgram
    );
  }

  @Override
  public Instruction fulfill(final int mintId,
                             final PublicKey baseAssetMint,
                             final PublicKey baseAssetTokenProgram,
                             final OptionalLong limit) {
    final var mint = glamVaultAccounts.mintPDA(mintId).publicKey();
    final var escrow = glamAccounts.escrowPDA(mint).publicKey();

    final var escrowMintTokenAccount = escrowMintTokenAccount(mint, escrow);

    final var vault = glamVaultAccounts.vaultPublicKey();
    final var vaultTokenAccount = vaultTokenAccount(baseAssetTokenProgram, baseAssetMint);

    final var escrowTokenAccount = splClient().findATA(escrow, baseAssetTokenProgram, baseAssetMint);

    final var requestQueueKey = glamAccounts.requestQueuePDA(mint).publicKey();

    return GlamMintProgram.fulfill(
        glamAccounts.invokedMintProgram(),
        solanaAccounts,
        glamVaultAccounts.glamStateKey(),
        vault,
        mint,
        escrow,
        requestQueueKey,
        feePayer.publicKey(),
        escrowMintTokenAccount.publicKey(),
        baseAssetMint,
        vaultTokenAccount.publicKey(),
        escrowTokenAccount.publicKey(),
        baseAssetTokenProgram,
        solanaAccounts.token2022Program(),
        invokedProtocolProgram.publicKey(),
        limit
    );
  }

  @Override
  public Instruction priceVaultTokens(final PublicKey solUsdOracleKey,
                                      final PublicKey baseAssetUsdOracleKey,
                                      final short[][] aggIndexes,
                                      final boolean cpiEmitEvents) {
    final var invoked = glamAccounts.invokedMintIntegrationProgram();
    final var mintProgram = invoked.publicKey();
    return GlamMintProgram.priceVaultTokens(
        invoked,
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        feePayer.publicKey(),
        solUsdOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readMintIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey(),
        cpiEmitEvents ? glamAccounts.mintEventAuthority() : mintProgram,
        mintProgram,
        aggIndexes
    );
  }

  @Override
  public Instruction priceKaminoObligations(final PublicKey kaminoLendingProgramKey,
                                            final PublicKey solUSDOracleKey,
                                            final PublicKey baseAssetUsdOracleKey,
                                            final boolean cpiEmitEvents) {
    final var invoked = glamAccounts.invokedMintIntegrationProgram();
    final var mintProgram = invoked.publicKey();
    return GlamMintProgram.priceKaminoObligations(
        invoked,
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        feePayer.publicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readMintIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey(),
        cpiEmitEvents ? glamAccounts.mintEventAuthority() : mintProgram,
        mintProgram
    );
  }

  @Override
  public Instruction priceKaminoVaultShares(final PublicKey solUSDOracleKey,
                                            final PublicKey baseAssetUsdOracleKey,
                                            final int numVaults,
                                            final boolean cpiEmitEvents) {
    final var invoked = glamAccounts.invokedMintIntegrationProgram();
    final var mintProgram = invoked.publicKey();
    return GlamMintProgram.priceKaminoVaultShares(
        invoked,
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        feePayer.publicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readMintIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey(),
        cpiEmitEvents ? glamAccounts.mintEventAuthority() : mintProgram,
        mintProgram,
        numVaults
    );
  }

  @Override
  public Instruction priceSingleAssetVault(final PublicKey baseAssetTokenAccount, final boolean cpiEmitEvents) {
    final var invoked = glamAccounts.invokedMintIntegrationProgram();
    final var mintProgram = invoked.publicKey();
    return GlamMintProgram.priceSingleAssetVault(
        invoked,
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        feePayer.publicKey(),
        baseAssetTokenAccount,
        glamAccounts.readMintIntegrationAuthority().publicKey(),
        invokedProtocolProgram.publicKey(),
        cpiEmitEvents ? glamAccounts.mintEventAuthority() : mintProgram,
        mintProgram
    );
  }

  @Override
  public Instruction priceRegisteredPositions(final PublicKey observationStateKey) {
    return ExtRpiProgram.priceRegisteredPositions(
        glamAccounts.invokedExternalPositionProgram(),
        glamVaultAccounts.glamStateKey(),
        observationStateKey,
        glamAccounts.readExternalPositionAuthority().publicKey(),
        invokedProtocolProgram.publicKey()
    );
  }

  @Override
  public Instruction priceRegisteredPositions() {
    final var observationPDA = ExtRpiPDAs.observationStatePDA(
        glamAccounts.externalPositionProgram(),
        glamVaultAccounts.glamStateKey()
    );
    return priceRegisteredPositions(observationPDA.publicKey());
  }

  @Override
  public Instruction priceLoopscaleLoans(final PublicKey solUSDOracleKey,
                                         final PublicKey baseAssetUsdOracleKey) {
    return ExtLoopscaleProgram.priceLoopscaleLoans(
        glamAccounts.invokedLoopscaleIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readLoopscaleIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey()
    );
  }

  @Override
  public Instruction priceLoopscaleStrategies(final PublicKey solUSDOracleKey,
                                              final PublicKey baseAssetUsdOracleKey) {
    return ExtLoopscaleProgram.priceLoopscaleStrategies(
        glamAccounts.invokedLoopscaleIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readLoopscaleIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey()
    );
  }

  @Override
  public Instruction priceLoopscaleVaultPositions(final PublicKey solUSDOracleKey,
                                                  final PublicKey baseAssetUsdOracleKey,
                                                  final int numVaults) {
    return ExtLoopscaleProgram.priceLoopscaleVaultPositions(
        glamAccounts.invokedLoopscaleIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readLoopscaleIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey(),
        numVaults
    );
  }

  @Override
  public Instruction priceOrcaWhirlpoolPositions(final PublicKey solUSDOracleKey,
                                                 final PublicKey baseAssetUsdOracleKey,
                                                 final int numPositions) {
    return ExtOrcaProgram.priceOrcaWhirlpoolPositions(
        glamAccounts.invokedOrcaIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readOrcaIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey(),
        numPositions
    );
  }

  @Override
  public Instruction priceStakeAccounts(final PublicKey solUSDOracleKey,
                                        final PublicKey baseAssetUsdOracleKey,
                                        final boolean cpiEmitEvents) {
    final var invoked = glamAccounts.invokedMintIntegrationProgram();
    final var mintProgram = invoked.publicKey();
    return GlamMintProgram.priceStakeAccounts(
        invoked,
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        feePayer.publicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readMintIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey(),
        cpiEmitEvents ? glamAccounts.mintEventAuthority() : mintProgram,
        mintProgram
    );
  }

  @Override
  public Instruction priceMarginfiAccounts(final PublicKey solUSDOracleKey,
                                           final PublicKey baseAssetUsdOracleKey) {
    return ExtMarginfiProgram.priceMarginfiAccounts(
        glamAccounts.invokedMarginFiIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readMarginFiIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey()
    );
  }

  @Override
  public Instruction pricePhoenixTraders(final PublicKey solUSDOracleKey,
                                         final PublicKey baseAssetUsdOracleKey) {
    return ExtPhoenixProgram.pricePhoenixTraders(
        glamAccounts.invokedPhoenixIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readPhoenixIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey()
    );
  }

  @Override
  public Instruction priceNeutralBundleDepositors(final PublicKey solUSDOracleKey,
                                                  final PublicKey baseAssetUsdOracleKey) {
    return ExtNeutralProgram.priceNeutralBundleDepositors(
        glamAccounts.invokedNeutralTradeIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readNeutralTradeIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey()
    );
  }

  @Override
  public Instruction priceJupiterEarnPositions(final PublicKey solUSDOracleKey,
                                               final PublicKey baseAssetUsdOracleKey) {
    return ExtJupiterProgram.priceJupiterEarnPositions(
        glamAccounts.invokedJupiterIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readJupiterIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey()
    );
  }

  @Override
  public Instruction priceJupiterBorrowPositions(final PublicKey solUSDOracleKey,
                                                 final PublicKey baseAssetUsdOracleKey) {
    return ExtJupiterProgram.priceJupiterBorrowPositions(
        glamAccounts.invokedJupiterIntegrationProgram(),
        glamVaultAccounts.glamStateKey(),
        glamVaultAccounts.vaultPublicKey(),
        solUSDOracleKey,
        baseAssetUsdOracleKey,
        glamAccounts.readJupiterIntegrationAuthority().publicKey(),
        globalConfigKey,
        invokedProtocolProgram.publicKey()
    );
  }

  @Override
  public Instruction priceBridgeManagedTransfers(final PublicKey solUSDOracleKey,
                                                 final PublicKey baseAssetUsdOracleKey) {
    final var invoked = glamAccounts.invokedBridgeIntegrationProgram();
    final var glamStateKey = glamVaultAccounts.glamStateKey();
    return ExtBridgeProgram.priceManagedTransfers(
        invoked,
        glamStateKey,
        ExtBridgePDAs.bridgeRegistryPDA(invoked.publicKey(), glamStateKey).publicKey(),
        glamAccounts.readBridgeIntegrationAuthority().publicKey(),
        invokedProtocolProgram.publicKey(),
        globalConfigKey,
        solUSDOracleKey,
        baseAssetUsdOracleKey
    );
  }
}
