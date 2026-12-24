package systems.glam.sdk;

import software.sava.core.accounts.ProgramDerivedAddress;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.sysvar.Clock;
import systems.glam.sdk.idl.programs.glam.mint.gen.GlamMintPDAs;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.IntegrationAcl;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.StateAccount;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static systems.glam.sdk.GlamAccountClientImpl.adaptPermissions;

public interface StateAccountClient {

  static StateAccountClient createClient(final StateAccount stateAccount, final PublicKey feePayer) {
    if (stateAccount == null) {
      return null;
    }
    final var accountClient = GlamAccountClient.createClient(feePayer, stateAccount._address());
    return createClient(stateAccount, accountClient);
  }

  static StateAccountClient createClient(final StateAccount stateAccount, final GlamAccountClient accountClient) {
    if (stateAccount == null) {
      return null;
    }
    final var glamAccounts = accountClient.glamAccounts();
    final var escrowAccount = GlamMintPDAs.glamEscrowPDA(glamAccounts.mintProgram(), stateAccount.mint());

    final var integrationAclMap = Arrays.stream(stateAccount.integrationAcls())
        .collect(Collectors.toUnmodifiableMap(
            IntegrationAcl::integrationProgram,
            Function.identity(),
            // the programs accept a protocol that any entry enables
            (a, b) -> new IntegrationAcl(a.integrationProgram(), a.protocolsBitmask() | b.protocolsBitmask(), a.protocolPolicies())
        ));

    final var delegateEntries = Arrays.stream(stateAccount.delegateAcls()).map(delegateAcl -> {
      final var grants = new ArrayList<DelegateEntry.Grant>();
      for (final var permission : delegateAcl.integrationPermissions()) {
        final var integrationProgram = permission.integrationProgram();
        for (final var protocolPermission : permission.protocolPermissions()) {
          final int protocolBitFlag = protocolPermission.protocolBitflag();
          final long permissionMask = protocolPermission.permissionsBitmask();
          final var adaptedPermissions = adaptPermissions(glamAccounts, integrationProgram, protocolBitFlag, permissionMask);
          if (adaptedPermissions != null) {
            grants.add(new DelegateEntry.Grant(integrationProgram, adaptedPermissions));
          }
        }
      }
      return new DelegateEntry(delegateAcl.pubkey(), delegateAcl.expiresAt(), grants);
    }).toList();

    return new StateAccountClientImpl(
        stateAccount,
        accountClient,
        escrowAccount,
        integrationAclMap,
        delegateEntries
    );
  }

  GlamAccountClient accountClient();

  String name();

  PublicKey mint();

  PublicKey baseAssetMint();

  PublicKey baseAssetTokenProgram();

  int baseAssetDecimals();

  ProgramDerivedAddress escrowAccount();

  PublicKey[] externalPositions();

  PublicKey[] assets();

  long redeemNoticePeriod();

  long redeemSettlementPeriod();

  long redeemCancellationWindow();

  boolean redeemWindowInSeconds();

  boolean softRedeem();

  /// Whether the GLAM programs would accept `signer` at `clock` for each of these permissions on its
  /// own: the state owner always, a delegate for what its unexpired entries grant. An instruction that
  /// asks for several at once needs them in one grant, and can refuse a delegate that holds them in
  /// two. An empty map asks only whether `signer` is the owner or has an unexpired entry. A delegate's
  /// permission under a program whose grants this SDK does not decode is answered false.
  boolean hasPermissions(final PublicKey signer,
                         final Map<PublicKey, ProtocolPermissions> requiredPermissions,
                         final Clock clock);

  boolean integrationEnabled(final PublicKey integrationProgram, final int bitFlag);

  boolean kaminoLendEnabled();

  boolean kaminoVaultsEnabled();

  boolean jupiterSwapEnabled();
}
