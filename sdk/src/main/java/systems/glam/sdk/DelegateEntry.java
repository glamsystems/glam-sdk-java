package systems.glam.sdk;

import software.sava.core.accounts.PublicKey;

import java.util.List;

/// One entry of a state account's delegate list. A delegate can have several, each with its own
/// expiry, so they are kept apart.
record DelegateEntry(PublicKey delegate, long expiresAt, List<Grant> grants) {

  record Grant(PublicKey integrationProgram, ProtocolPermissions permissions) {
  }

  boolean isActive(final long unixTimestamp) {
    return expiresAt == 0 || expiresAt > unixTimestamp;
  }

  long permissionMask(final PublicKey integrationProgram, final Protocol protocol) {
    long mask = 0;
    for (final var grant : grants) {
      final var permissions = grant.permissions();
      if (permissions.protocol() == protocol && grant.integrationProgram().equals(integrationProgram)) {
        mask |= permissions.permissionMask();
      }
    }
    return mask;
  }
}
