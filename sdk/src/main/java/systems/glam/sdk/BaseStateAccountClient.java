package systems.glam.sdk;

import software.sava.core.accounts.ProgramDerivedAddress;
import software.sava.core.accounts.PublicKey;
import software.sava.core.accounts.sysvar.Clock;

import java.util.List;
import java.util.Map;

import static systems.glam.sdk.idl.programs.glam.kamino.gen.ExtKaminoConstants.PROTO_KAMINO_LENDING;
import static systems.glam.sdk.idl.programs.glam.kamino.gen.ExtKaminoConstants.PROTO_KAMINO_VAULTS;
import static systems.glam.sdk.idl.programs.glam.protocol.gen.GlamProtocolConstants.PROTO_JUPITER_SWAP;

public abstract class BaseStateAccountClient implements StateAccountClient {

  protected final GlamAccountClient accountClient;
  protected final GlamAccounts glamAccounts;
  private final String name;
  protected final ProgramDerivedAddress escrowAccount;
  private final PublicKey stateOwner;
  private final List<DelegateEntry> delegateEntries;

  BaseStateAccountClient(final GlamAccountClient accountClient,
                         final byte[] name,
                         final ProgramDerivedAddress escrowAccount,
                         final PublicKey stateOwner,
                         final List<DelegateEntry> delegateEntries) {
    this.accountClient = accountClient;
    this.glamAccounts = accountClient.glamAccounts();
    this.name = GlamUtil.parseFixLengthString(name);
    this.escrowAccount = escrowAccount;
    this.stateOwner = stateOwner;
    this.delegateEntries = delegateEntries;
  }

  @Override
  public final GlamAccountClient accountClient() {
    return accountClient;
  }

  @Override
  public final String name() {
    return name;
  }

  @Override
  public final ProgramDerivedAddress escrowAccount() {
    return escrowAccount;
  }

  @Override
  public final boolean hasPermissions(final PublicKey signer,
                                      final Map<PublicKey, ProtocolPermissions> requiredPermissions,
                                      final Clock clock) {
    if (signer.equals(stateOwner)) {
      return true;
    }
    final var activeEntries = delegateEntries.stream()
        .filter(entry -> entry.delegate().equals(signer) && entry.isActive(clock.unixTimestamp()))
        .toList();
    if (activeEntries.isEmpty()) {
      return false;
    }
    for (final var entry : requiredPermissions.entrySet()) {
      final var required = entry.getValue();
      long held = 0;
      for (final var activeEntry : activeEntries) {
        held |= activeEntry.permissionMask(entry.getKey(), required.protocol());
      }
      if ((required.permissionMask() & ~held) != 0) {
        return false;
      }
    }
    return true;
  }

  protected final PublicKey baseAssetTokenProgram(final int tokenProgram) {
    final var solanaAccounts = accountClient.solanaAccounts();
    return tokenProgram == 0
        ? solanaAccounts.tokenProgram()
        : solanaAccounts.token2022Program();
  }

  protected abstract int protocolBitmask(final PublicKey integrationProgram);

  @Override
  public final boolean integrationEnabled(final PublicKey integrationProgram, final int bitFlag) {
    return (protocolBitmask(integrationProgram) & bitFlag) == bitFlag;
  }

  @Override
  public final boolean kaminoLendEnabled() {
    return integrationEnabled(glamAccounts.kaminoIntegrationProgram(), PROTO_KAMINO_LENDING);
  }

  @Override
  public final boolean kaminoVaultsEnabled() {
    return integrationEnabled(glamAccounts.kaminoIntegrationProgram(), PROTO_KAMINO_VAULTS);
  }

  @Override
  public final boolean jupiterSwapEnabled() {
    return integrationEnabled(glamAccounts.protocolProgram(), PROTO_JUPITER_SWAP);
  }
}
