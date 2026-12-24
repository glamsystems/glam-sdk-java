package systems.glam.sdk;

import software.sava.core.accounts.ProgramDerivedAddress;
import software.sava.core.accounts.PublicKey;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

import static systems.glam.sdk.idl.programs.glam.kamino.gen.ExtKaminoConstants.PROTO_KAMINO_LENDING;
import static systems.glam.sdk.idl.programs.glam.kamino.gen.ExtKaminoConstants.PROTO_KAMINO_VAULTS;
import static systems.glam.sdk.idl.programs.glam.protocol.gen.GlamProtocolConstants.PROTO_JUPITER_SWAP;

public abstract class BaseStateAccountClient implements StateAccountClient {

  protected final GlamAccountClient accountClient;
  protected final GlamAccounts glamAccounts;
  private final String name;
  protected final ProgramDerivedAddress escrowAccount;
  private final Map<PublicKey, Map<PublicKey, Map<Protocol, ProtocolPermissions>>> delegatePermissions;

  public BaseStateAccountClient(final GlamAccountClient accountClient,
                                final byte[] name,
                                final ProgramDerivedAddress escrowAccount,
                                final Map<PublicKey, Map<PublicKey, Map<Protocol, ProtocolPermissions>>> delegatePermissions) {
    this.accountClient = accountClient;
    this.glamAccounts = accountClient.glamAccounts();
    this.name = GlamUtil.parseFixLengthString(name);
    this.escrowAccount = escrowAccount;
    this.delegatePermissions = delegatePermissions;
  }

  /// Where the permissions of a delegate's next entry go. A state account can list a delegate more
  /// than once, and the GLAM programs accept a permission that any entry grants until that entry
  /// expires. Entries that never expire therefore add up. One that can expire stays on its own: a
  /// combined mask would not say which of its permissions have expired.
  static Map<PublicKey, Map<Protocol, ProtocolPermissions>> entryPermissions(
      final Map<PublicKey, Map<PublicKey, Map<Protocol, ProtocolPermissions>>> delegatePermissions,
      final Map<PublicKey, Map<PublicKey, Map<Protocol, ProtocolPermissions>>> lastingPermissions,
      final PublicKey delegate,
      final long expiresAt) {
    final Map<PublicKey, Map<Protocol, ProtocolPermissions>> permissions = expiresAt == 0
        ? lastingPermissions.computeIfAbsent(delegate, _ -> new HashMap<>())
        : new HashMap<>();
    delegatePermissions.put(delegate, permissions);
    return permissions;
  }

  /// Adds to what the entry already grants: it can list a program or a protocol more than once.
  static void addPermissions(final Map<PublicKey, Map<Protocol, ProtocolPermissions>> delegatePermissions,
                             final PublicKey integrationProgram,
                             final ProtocolPermissions permissions) {
    delegatePermissions.computeIfAbsent(integrationProgram, _ -> new EnumMap<>(Protocol.class)).merge(
        permissions.protocol(), permissions,
        (held, added) -> added.protocol().permissions(held.permissionMask(), added.permissionMask())
    );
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
  public final boolean delegateHasPermissions(final PublicKey delegateKey,
                                              final Map<PublicKey, ProtocolPermissions> requiredPermissions) {
    final var delegatePermissions = this.delegatePermissions.get(delegateKey);
    if (delegatePermissions == null) {
      return false;
    }
    for (final var entry : requiredPermissions.entrySet()) {
      final var integrationPermissions = delegatePermissions.get(entry.getKey());
      if (integrationPermissions == null) {
        return false;
      }
      final var requiredProtocolPermissions = entry.getValue();
      final var protocolPermissions = integrationPermissions.get(requiredProtocolPermissions.protocol());
      if (protocolPermissions == null) {
        return false;
      }
      final long required = requiredProtocolPermissions.permissionMask();
      if ((required & protocolPermissions.permissionMask()) != required) {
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
