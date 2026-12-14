package systems.glam.services.state;

import org.junit.jupiter.api.Test;
import software.sava.core.encoding.ByteUtil;
import systems.glam.sdk.GlamEnv;
import systems.glam.sdk.idl.programs.glam.protocol.gen.types.StateAccount;
import systems.glam.services.tests.ResourceUtil;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static systems.glam.services.state.MinGlamStateAccountMalformedTests.NEGATIVE_POLICY_DATA_LENGTH;
import static systems.glam.services.state.MinGlamStateAccountMalformedTests.WRAPPING_PROTOCOL_PERMISSIONS_COUNT;
import static systems.glam.services.state.MinGlamStateAccountMalformedTests.corrupted;
import static systems.glam.services.state.MinGlamStateAccountMalformedTests.externalPositionsCountOffset;
import static systems.glam.services.state.MinGlamStateAccountMalformedTests.integrationPermissionsCountOffset;
import static systems.glam.services.state.MinGlamStateAccountMalformedTests.policyCountOffset;
import static systems.glam.services.state.MinGlamStateAccountMalformedTests.policyDataLengthOffset;
import static systems.glam.services.state.MinGlamStateAccountMalformedTests.protocolPermissionsCountOffset;

/// Each seed of the `minGlamStateAccount` fuzz target holds the shape it is named for. A count
/// seed is the very bytes its regression test in `MinGlamStateAccountMalformedTests` refuses.
final class MinGlamStateAccountSeedTests {

  private static final long SLOT = 337_845_331L;

  private static byte[] seed(final String name) throws IOException {
    return ResourceUtil.readResource("fuzz/minGlamStateAccount/" + name);
  }

  @Test
  void theMainnetSeedIsTheSnapshotTheUnitTestsRead() throws IOException {
    assertArrayEquals(MinGlamStateAccountTests.fixtureData(), seed("mainnet-state-account"));
  }

  @Test
  void theTruncatedSeedIsTheSnapshotsHeadRefusedAtALengthPrefix() throws IOException {
    final byte[] fixture = MinGlamStateAccountTests.fixtureData();
    final byte[] seed = seed("truncated");
    assertTrue(seed.length < fixture.length, "the seed is no shorter than the snapshot");
    assertArrayEquals(Arrays.copyOf(fixture, seed.length), seed);

    final var refused = assertThrows(
        IndexOutOfBoundsException.class,
        () -> MinGlamStateAccount.createRecord(GlamEnv.PRODUCTION, seed, SLOT)
    );
    assertTrue(String.valueOf(refused.getMessage()).startsWith("Length prefix "), refused.getMessage());
  }

  @Test
  void theAbsentBaseAssetSeedIsRefusedAtParseForItsOwnBaseAsset() throws IOException {
    final byte[] seed = seed("absent-base-asset");
    final var stateAccount = StateAccount.read(seed, 0);
    final var baseAsset = stateAccount.baseAssetMint();
    assertFalse(Arrays.asList(stateAccount.assets()).contains(baseAsset), baseAsset + " is among the seed's assets");

    final var refused = assertThrows(
        IllegalStateException.class,
        () -> MinGlamStateAccount.createRecord(GlamEnv.PRODUCTION, seed, SLOT)
    );
    assertTrue(
        String.valueOf(refused.getMessage()).startsWith("Base asset " + baseAsset + " is not among the state account's "),
        refused.getMessage()
    );
  }

  /// -1 rather than a large count: replayed under a mutant that drops the bound, a large count
  /// would allocate gigabytes inside the replay test.
  @Test
  void theNegativeExternalPositionsCountSeedIsTheSnapshotWithThatCountAtMinusOne() throws IOException {
    final byte[] fixture = MinGlamStateAccountTests.fixtureData();
    assertArrayEquals(
        corrupted(externalPositionsCountOffset(fixture), -1),
        seed("negative-external-positions-count")
    );
  }

  /// The policy count beside the length stays the snapshot's one, so a mutant that drops the
  /// bound replays one stalled step, never a spin.
  @Test
  void theZeroStridePolicyDataLengthSeedIsTheSnapshotWithALengthThatCancelsItsStride() throws IOException {
    final byte[] fixture = MinGlamStateAccountTests.fixtureData();
    final byte[] seed = seed("zero-stride-policy-data-length");
    assertEquals(1, ByteUtil.getInt32LE(seed, policyCountOffset(fixture)));
    assertArrayEquals(corrupted(policyDataLengthOffset(fixture), NEGATIVE_POLICY_DATA_LENGTH), seed);
  }

  /// The integration-permissions count beside the wrapping count stays the snapshot's one, so a
  /// mutant that drops the bound replays one stalled step, never a spin.
  @Test
  void theWrappingProtocolPermissionsCountSeedIsTheSnapshotWithThatCount() throws IOException {
    final byte[] fixture = MinGlamStateAccountTests.fixtureData();
    final byte[] seed = seed("wrapping-protocol-permissions-count");
    assertEquals(1, ByteUtil.getInt32LE(seed, integrationPermissionsCountOffset(fixture)));
    assertArrayEquals(corrupted(protocolPermissionsCountOffset(fixture), WRAPPING_PROTOCOL_PERMISSIONS_COUNT), seed);
  }
}
